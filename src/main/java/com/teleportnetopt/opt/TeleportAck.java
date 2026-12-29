package com.teleportnetopt.opt;

import com.teleportnetopt.TeleportNetOpt;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.diag.TeleportMonitor;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 位置确认的**纯观测**（1.2.0 起）。
 *
 * <h2>为什么从"干预"退回"观测"</h2>
 *
 * <p>1.1.x 的设想是：高延迟时客户端回的确认包永远晚一代，服务端匹配不上，
 * 于是每 1 秒把玩家拽回目标点 —— 只要在超时那一刻把待确认目标点改成客户端上报的位置，
 * 循环就结束了。
 *
 * <p>对 1.20.1 的 {@code ServerGamePacketListenerImpl} 做字节码核对后发现这个前提不成立：
 * <ol>
 *   <li>客户端收到 {@code ClientboundPlayerPositionPacket} 后，回的第一个包就是
 *       {@code ServerboundAcceptTeleportationPacket}；</li>
 *   <li>TCP 是有序的，所以这个确认包**必然先于**该 tick 的移动包到达服务端；</li>
 *   <li>于是服务端处理移动包时 {@code awaitingPositionFromClient} 已经是 {@code null}，
 *       改写分支一次都不会命中 —— 计数长期为 0 是必然结果，不是注入失败。</li>
 * </ol>
 *
 * <p>而玩家真正遇到的"闪回"，来自另一条路径：{@code moved wrongly} 判定失败后
 * 原版调用 {@code teleport(firstGoodX/Y/Z)} 把人拉回。那条路径与待确认目标点无关，
 * 改它的坐标也没有任何作用。所以继续保留"干预"只是多了一处可能出错的地方，
 * 收益为零。
 *
 * <h2>1.2.1：字段身份必须可验证</h2>
 *
 * <p>1.2.0 的定位方式是"扫到第一个 {@code Vec3} 字段就用"，这在 1.20.1 恰好正确
 * （该类只有一个 {@code Vec3} 字段），但它是一个**巧合**而不是保证：换个版本、
 * 或者别的模组往类里加了字段，就会静默指到错的对象上，然后统计出一堆无意义的数据，
 * 甚至（在将来恢复干预时）改错字段。
 *
 * <p>现在按可信度分三级：
 * <ol>
 *   <li><b>SRG 名</b> {@code f_9766_} —— 生产环境（混淆名）下的权威映射；</li>
 *   <li><b>Mojang 名</b> {@code awaitingPositionFromClient} —— 开发环境 / 官方映射下的名字；</li>
 *   <li>两者都失败时才退化到"恰好只有一个非静态 {@code Vec3} 字段"，
 *       且必须**恰好一个**，并打印降低可信度的警告。</li>
 * </ol>
 * 三条都不成立就彻底关闭观测，明确警告，绝不猜测。
 *
 * <p><b>1.2.2 更正：</b>1.2.1 的交付说明把 SRG 名写成了 {@code f_9740_}，那是错的。
 * 依据是目标环境的实际数据：
 * <ul>
 *   <li>{@code srg_to_official_1.20.1.tsrg}（ForgeGradle 1.20.1 实际使用的映射）：
 *       {@code f_9740_ receivedMovePacketCount}、{@code f_9766_ awaitingPositionFromClient}；</li>
 *   <li>{@code joined-1.20.1-...-srg.jar} 的字节码：{@code private int f_9740_}、
 *       {@code private Vec3 f_9766_}，且该类只有这一个 {@code Vec3} 字段。</li>
 * </ul>
 * 代码里的常量一直是对的，错的是文档。现在启动日志会把这两条证据一起打出来
 * （字段名/类型/候选数/易混淆字段的实际类型），下次不必再靠翻文档判断。
 *
 * <h2>只做三件事</h2>
 * <ul>
 *   <li>记录位置包下发次数 —— 证明注入点确实在工作，而不是静默失效；</li>
 *   <li>在传送窗口内统计移动包到达时"待确认目标点是否仍非空"，以及距离分布；</li>
 *   <li>统计"如果按旧逻辑改写，会有多少次命中"。</li>
 * </ul>
 *
 * <p><b>绝不调用 {@code AWAIT.set(...)}</b>：原版移动校验、超时重发、位置回滚全部保持原样。
 *
 * <p>开关只有一个层次：{@code detection.ackObserve} 决定要不要观测。
 * {@code detection.ackObserveRadius} 只决定统计时"多远以内算若改写会命中"，
 * 填 0 表示不分档（只统计观测数/待确认数），不会关掉观测。
 * 旧的 {@code detection.ackSoftenRadius} 自 1.2.2 起完全废弃，不再读取。
 */
public final class TeleportAck {

    /** 1.20.1 生产环境（SRG）下的字段名。 */
    private static final String SRG_AWAIT = "f_9766_";
    /** 1.20.1 官方映射（开发环境）下的字段名。 */
    private static final String MOJMAP_AWAIT = "awaitingPositionFromClient";

    private static final Field AWAIT;
    /** 字段身份的可读描述，供 /tnp status 显示。 */
    private static final String IDENTITY;

    /** 位置包下发次数（注入自检）。 */
    private static final AtomicLong SENT = new AtomicLong();
    /** 传送窗口内观察到的移动包数。 */
    private static final AtomicLong OBSERVED = new AtomicLong();
    /** 移动包到达时待确认目标点仍非空的次数（"真·等待中"）。 */
    private static final AtomicLong PENDING = new AtomicLong();
    /** 若按旧逻辑改写，会命中（客户端位置已在半径内）的次数。 */
    private static final AtomicLong WOULD_SOFTEN = new AtomicLong();
    /** 待确认态下客户端位置仍在半径外的次数（真·丢包，原版重发是对的）。 */
    private static final AtomicLong LEFT_ALONE = new AtomicLong();
    /** 观测过程本身出错（反射异常等），正常应为 0。 */
    private static final AtomicLong ERRORS = new AtomicLong();
    /** 行为级验证是否已打印（第一次读到非空目标点时打一次）。 */
    private static final AtomicBoolean CONFIRMED_BEHAVIOR = new AtomicBoolean();

    static {
        Field f = null;
        String id = "关闭（字段未定位）";
        String source = null;
        try {
            Field srg = tryNamed(SRG_AWAIT);
            if (srg != null) {
                f = srg;
                source = "SRG";
                id = "SRG " + SRG_AWAIT;
            } else {
                Field moj = tryNamed(MOJMAP_AWAIT);
                if (moj != null) {
                    f = moj;
                    source = "Mojang";
                    id = "Mojang " + MOJMAP_AWAIT;
                }
            }
            // 1.2.3：不再回退到"恰好唯一的 Vec3 字段"。那种兜底看起来稳，实际是把
            // 身份判断降级成猜测 —— 换一个 MC 版本、类里多一个 Vec3 字段就会读错位置，
            // 而观测本身是纯诊断，宁可关掉也不能读错东西。
            if (f == null) {
                TeleportNetOpt.LOGGER.warn("[TNP] 位置确认字段定位失败：{} 与 {} 均不存在或类型不符"
                        + "（要求 Vec3 且非静态）。为避免误读，位置确认观测**已关闭**。",
                        SRG_AWAIT, MOJMAP_AWAIT);
            } else {
                logIdentityEvidence(f, source);
            }
        } catch (Throwable t) {
            TeleportNetOpt.LOGGER.warn("[TNP] 位置确认字段定位异常，观测已关闭：{}", t.toString());
            f = null;
            id = "关闭（定位异常）";
        }
        AWAIT = f;
        IDENTITY = id;
    }

    /**
     * 把"为什么认定这个字段"的证据一次性打进启动日志。
     *
     * <p>只陈述**被采纳的那个字段**，不再打印任何候选/对照字段名。
     * 1.2.2 的日志里有一行 {@code f_9740_ 不存在}，本意是"排除易混字段"，
     * 但读日志的人只会看到"模组在找 f_9740_"，反而制造了新的误解 ——
     * 诊断输出必须只描述事实，不能把排除过程写成待选项。
     */
    private static void logIdentityEvidence(Field chosen, String source) {
        int vec3 = vec3Candidates().size();
        TeleportNetOpt.LOGGER.info("[TNP] 位置确认字段已确认：{}（来源 {}），类型 {}，静态 {}，"
                        + "同类非静态 Vec3 字段数 {}",
                chosen.getName(), source, chosen.getType().getSimpleName(),
                Modifier.isStatic(chosen.getModifiers()), vec3);
        if (vec3 != 1) {
            // 唯一性不成立说明这类里还有别的 Vec3 字段，虽然名字对上了，
            // 但值得留一条警告给人看
            TeleportNetOpt.LOGGER.warn("[TNP] 位置确认字段唯一性异常：同类中有 {} 个非静态 Vec3 字段"
                    + "（期望 1 个）。仍按名称采用 {}，如有异常请关闭 detection.ackObserve。",
                    vec3, chosen.getName());
        }
    }

    private TeleportAck() {
    }

    /**
     * 按名字取字段，并做类型/静态性校验 —— 名字撞上但类型不对时**不能采信**，
     * 否则等于换了个方式瞎猜。
     */
    private static Field tryNamed(String name) {
        try {
            Field f = ServerGamePacketListenerImpl.class.getDeclaredField(name);
            if (f.getType() != Vec3.class || Modifier.isStatic(f.getModifiers())) {
                TeleportNetOpt.LOGGER.warn("[TNP] 字段 {} 存在但类型/修饰符不符（{}，static={}），不采信",
                        name, f.getType().getSimpleName(), Modifier.isStatic(f.getModifiers()));
                return null;
            }
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException nsfe) {
            // 正常的"这个名字在当前映射下不存在"，不吵
            return null;
        } catch (Throwable t) {
            TeleportNetOpt.LOGGER.debug("[TNP] 字段 {} 访问失败：{}", name, t.toString());
            return null;
        }
    }

    private static List<Field> vec3Candidates() {
        List<Field> out = new ArrayList<>(2);
        for (Field f : ServerGamePacketListenerImpl.class.getDeclaredFields()) {
            if (f.getType() == Vec3.class && !Modifier.isStatic(f.getModifiers())) {
                out.add(f);
            }
        }
        return out;
    }

    public static boolean available() {
        return AWAIT != null;
    }

    /** 字段身份的可读描述，例如 {@code SRG f_9766_} 或 {@code 未验证（唯一 Vec3 字段 ...）}。 */
    public static String identity() {
        return IDENTITY;
    }

    /** 记录一次位置包下发。由发包拦截在 HEAD 调用，只用于自检计数。 */
    public static void markSent(ServerPlayer player) {
        if (AWAIT == null) {
            return;
        }
        SENT.incrementAndGet();
    }

    public static long markedCount() {
        return SENT.get();
    }

    public static long observedCount() {
        return OBSERVED.get();
    }

    public static long pendingCount() {
        return PENDING.get();
    }

    /** 旧指标名保留给 /tnp status 与旧脚本，语义为"若改写会命中"。 */
    public static long softenedCount() {
        return WOULD_SOFTEN.get();
    }

    public static long leftAloneCount() {
        return LEFT_ALONE.get();
    }

    public static long errorCount() {
        return ERRORS.get();
    }

    /**
     * 在 {@code handleMovePlayer} 之前调用。只读字段、只计数，**不写字段、不发包、不摆位置**。
     *
     * <p>只在传送窗口内观测：一是不让每个移动包都吃一次反射，二是观测的意义本来就在
     * "传送后这一小段时间"。窗口外的位置纠正由原版自己处理，与本模组无关。
     */
    public static void observe(ServerGamePacketListenerImpl listener, ServerboundMovePlayerPacket packet) {
        if (AWAIT == null) {
            return;
        }
        Settings.Snapshot cfg = Settings.get();
        // 1.2.2：观测开关只看 ackObserve。半径是纯统计口径，没有任何权限关闭观测。
        if (!cfg.enabled || !cfg.ackObserve) {
            return;
        }
        ServerPlayer player = listener.player;
        if (player == null || player.hasDisconnected()) {
            return;
        }
        // 只在传送窗口内观测 —— 这是唯一可能有意义的区间，也把反射开销限制在极小的范围
        if (!TeleportMonitor.hasSession(player.getUUID())) {
            return;
        }
        OBSERVED.incrementAndGet();

        try {
            Vec3 target = (Vec3) AWAIT.get(listener);
            if (target == null) {
                // 已经确认闭合：这正是 TCP 有序下的常态，说明确认早于移动包到达
                return;
            }
            PENDING.incrementAndGet();

            // 行为级验证：只有真正的 awaitingPositionFromClient 才会在传送后短暂非空。
            // 第一次读到它，就等于用运行时事实交叉验证了字段身份。
            if (CONFIRMED_BEHAVIOR.compareAndSet(false, true)) {
                TeleportNetOpt.LOGGER.info("[TNP] 位置确认字段行为验证通过：{} 传送待确认态下读到目标点 "
                                + "({}, {}, {})，与身份判定「{}」一致。",
                        player.getGameProfile().getName(),
                        String.format(java.util.Locale.ROOT, "%.2f", target.x),
                        String.format(java.util.Locale.ROOT, "%.2f", target.y),
                        String.format(java.util.Locale.ROOT, "%.2f", target.z),
                        IDENTITY);
            }

            // 距离分档是**纯统计**。半径填 0 就跳过这一步：观测照样继续，
            // 只是不再把"有多远"分成两档 —— 诊断距离没有资格决定要不要观测。
            if (cfg.ackObserveRadius <= 0) {
                return;
            }
            double x = packet.getX(player.getX());
            double y = packet.getY(player.getY());
            double z = packet.getZ(player.getZ());
            double dx = x - target.x;
            double dy = y - target.y;
            double dz = z - target.z;
            double dist2 = dx * dx + dy * dy + dz * dz;
            double radius = cfg.ackObserveRadius;

            if (dist2 <= radius * radius) {
                if (WOULD_SOFTEN.getAndIncrement() == 0) {
                    TeleportNetOpt.LOGGER.info("[TNP] 位置确认观测：{} 在待确认态下上报的位置距目标点 {} 格"
                                    + "（分档线 {} 格）。若按旧逻辑此处会改写目标点 —— 1.2.2 只记录，不干预。",
                            player.getGameProfile().getName(),
                            String.format(java.util.Locale.ROOT, "%.1f", Math.sqrt(dist2)), radius);
                }
            } else {
                LEFT_ALONE.incrementAndGet();
            }
        } catch (Throwable t) {
            if (ERRORS.getAndIncrement() == 0) {
                // 只报一次，避免每个移动包刷屏
                TeleportNetOpt.LOGGER.warn("[TNP] 位置确认观测异常（不影响移动，原版逻辑照旧）：{}", t.toString());
            }
        }
    }
}
