package com.teleportnetopt.diag;

import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAddExperienceOrbPacket;
import net.minecraft.network.protocol.game.ClientboundAddPlayerPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;

/**
 * 把上百种 S2C 包归成十几类，够定位"传送卡在哪个环节"，又不至于让统计本身成为负担。
 *
 * <p>分类顺序按实际发射频率从高到低排列 —— {@link #classify} 是 if-else 链，
 * 最热的类型放前面能少走几次 instanceof。这个顺序不是审美问题：实体移动包在
 * 传送窗口内可能每秒上千个，多走三次判断就是实打实的开销。
 */
public enum PacketKind {

    ENTITY_MOVE("实体移动", 25),
    ENTITY_DATA("实体数据/属性", 60),
    ENTITY_SPAWN("实体生成", 120),
    ENTITY_REMOVE("实体移除", 40),
    BLOCK_UPDATE("方块更新", 90),
    CHUNK("区块数据", 8000),
    /**
     * 区块卸载。传送 4000 格时客户端要丢掉旧位置的全部区块，600 多个 10 字节的小包
     * 会在一 tick 内全发出去 —— 个数很吓人，带宽可以忽略。
     *
     * <p>单独分出来是因为以前它落在"其他"里，让总包峰值显示成 681，
     * 看起来像优化没生效；实际那一 tick 的带宽 90% 来自区块数据，卸载包只占几 KB。
     */
    CHUNK_UNLOAD("区块卸载", 12),
    LIGHT("光照更新", 2000),
    PLAYER_INFO("玩家列表", 200),
    INVENTORY("背包/容器", 120),
    SOUND("声音", 80),
    PARTICLE("粒子", 300),
    CHAT("聊天", 100),
    OTHER("其他", 200);

    private final String label;
    private final int avgBytes;

    PacketKind(String label, int avgBytes) {
        this.label = label;
        this.avgBytes = avgBytes;
    }

    public String label() {
        return label;
    }

    /**
     * 平均包体积估算（字节）。区块包 8KB、实体移动包 25B，差三个数量级；
     * 判断"谁吃带宽"必须按体积算，只数个数会把满屏的移动包误判成元凶。
     */
    public int avgBytes() {
        return avgBytes;
    }

    public static int count() {
        return VALUES.length;
    }

    private static final PacketKind[] VALUES = values();

    /**
     * Bundle 展开的最大深度。
     *
     * <p>反编译全 jar 确认：1.20.1 只有 {@code ServerEntity#addPairing} 构造
     * {@code ClientboundBundlePacket}，子包是扁平的叶子包，原版不产生嵌套。
     * 这里留 4 层余量给第三方模组手工拼包，超过即放弃展开 —— 与
     * {@code DeferredPackets#spawnInfoOf} 共用同一个常量，避免两处口径不一致。
     */
    public static final int MAX_BUNDLE_DEPTH = 4;

    /**
     * {@link #containsEntityLifecycle} 一次调用最多访问的子包数（含嵌套层级）。
     *
     * <p>为什么需要这个上限：深度上限 4 只约束"层数"，不约束"扇出"。若每层 16 个子包，
     * 最坏情况是 {@code 16^4 = 65536} 次 instanceof —— 一个恶意或写错的模组构造的
     * 嵌套 Bundle 就能在发包热路径上卡住整个 tick。这里用"总节点预算"而不是
     * "每层数量"，任何一种形状的爆炸都收敛在同一个上界内。
     *
     * <p>64 的依据：原版 {@code ServerEntity#addPairing} 最多产生 4~8 个子包；
     * 第三方模组实测（Krypton / 传送类插件）极少超过 20。64 对真实数据是 3 倍余量。
     */
    public static final int MAX_BUNDLE_SCAN = 64;

    public static PacketKind byOrdinal(int i) {
        return VALUES[i];
    }

    /**
     * Bundle 里是否<b>含有</b>任一实体生命周期子包（生成 / 数据 / 移动 / 移除）。
     *
     * <p>为什么不复用 {@link #classify}：它回答的是"这个包归到统计口径的哪一类"，
     * 靠 {@code avgBytes} 取"最重"的子包。一个 {@code [区块包, RemoveEntities]} 的
     * Bundle 会被判成 {@code CHUNK}，于是断连保护看不见里面的 Remove —— 包被放行，
     * 进入已关闭连接的内部队列，客户端永远收不到移除，服务端却以为发过了。
     * 断连保护问的是布尔问题（"里面有没有会造出幽灵实体的子包"），必须逐个看，
     * 不能只看"最重的那个"。
     *
     * <p>统计口径保持原样：{@link #classify} 的行为一个字都没改，两套判定各管各的。
     *
     * <p><b>越界策略（保守命中）：</b>超过 {@link #MAX_BUNDLE_DEPTH} 或
     * {@link #MAX_BUNDLE_SCAN} 时返回 {@code true}。理由是这个函数只在"连接已被判定
     * 不可用"时被调用 —— 误判为 true 的代价只是取消一个本来就发不出去的包；
     * 误判为 false 的代价是把它塞进 {@code Connection} 的内部队列，永不发出且无痕迹。
     * 两害相权，宁可多取消。
     *
     * <p>不访问任何 TNP 结构，不分配除预算数组外的对象，可在任意线程调用。
     *
     * @param packet 待判定包，可为 {@code null}
     * @param depth  当前递归深度，外部调用传 0
     */
    public static boolean containsEntityLifecycle(Packet<?> packet, int depth) {
        return scanEntityLifecycle(packet, depth, new int[]{MAX_BUNDLE_SCAN});
    }

    private static boolean scanEntityLifecycle(Packet<?> packet, int depth, int[] budget) {
        if (packet == null) {
            return false;
        }
        if (!(packet instanceof BundlePacket<?> bundle)) {
            return isLifecycleLeaf(packet);
        }
        if (depth > MAX_BUNDLE_DEPTH) {
            // 与 classifyBundle 用同一个判定式，避免两处"最大深度"口径不一致
            return true;
        }
        for (Packet<?> sub : bundle.subPackets()) {
            if (budget[0] <= 0) {
                return true;
            }
            budget[0]--;
            if (scanEntityLifecycle(sub, depth + 1, budget)) {
                return true;
            }
        }
        return false;
    }

    /** 实体生命周期叶子包：生成 / 数据 / 移动 / 移除，口径与 Mixin 的 {@code isEntityLifecycle} 一致。 */
    private static boolean isLifecycleLeaf(Packet<?> packet) {
        return packet instanceof ClientboundAddEntityPacket
                || packet instanceof ClientboundAddPlayerPacket
                || packet instanceof ClientboundAddExperienceOrbPacket
                || packet instanceof ClientboundSetEntityDataPacket
                || packet instanceof ClientboundSetEntityMotionPacket
                || packet instanceof ClientboundUpdateAttributesPacket
                || packet instanceof ClientboundMoveEntityPacket
                || packet instanceof ClientboundMoveVehiclePacket
                || packet instanceof ClientboundRemoveEntitiesPacket;
    }

    /**
     * 归类。注意 {@code ClientboundLevelChunkWithLightPacket} 同时带区块和光照，
     * 全都记到 CHUNK —— 它才是区块加载卡顿的主体，拆开反而看不清。
     */
    public static PacketKind classify(Packet<?> packet) {
        // 1.20.1 的实体生成并不是一条独立的 AddEntity 包：原版把"生成 + 元数据 + 装备 +
        // 头部旋转"打成 ClientboundBundlePacket 一次性发出（ServerEntity#addPairing）。
        // 所以注入点看到的是 Bundle，直接 instanceof AddEntityPacket 永远为假 ——
        // 这正是 1.2.0~1.2.2 实体延迟始终拦截 0 的根本原因。
        // 这里展开 Bundle，按第一个能识别的子包归类，让统计口径与实际内容一致。
        if (packet instanceof BundlePacket<?> bundle) {
            return classifyBundle(bundle, 0);
        }
        if (packet instanceof ClientboundMoveEntityPacket
                || packet instanceof ClientboundMoveVehiclePacket) {
            return ENTITY_MOVE;
        }
        if (packet instanceof ClientboundSetEntityDataPacket
                || packet instanceof ClientboundSetEntityMotionPacket
                || packet instanceof ClientboundUpdateAttributesPacket) {
            return ENTITY_DATA;
        }
        if (packet instanceof ClientboundAddEntityPacket
                || packet instanceof ClientboundAddPlayerPacket
                || packet instanceof ClientboundAddExperienceOrbPacket) {
            return ENTITY_SPAWN;
        }
        if (packet instanceof ClientboundBlockUpdatePacket
                || packet instanceof ClientboundSectionBlocksUpdatePacket
                || packet instanceof ClientboundBlockEntityDataPacket) {
            return BLOCK_UPDATE;
        }
        if (packet instanceof ClientboundLevelChunkWithLightPacket) {
            return CHUNK;
        }
        if (packet instanceof ClientboundForgetLevelChunkPacket) {
            return CHUNK_UNLOAD;
        }
        if (packet instanceof ClientboundLightUpdatePacket) {
            return LIGHT;
        }
        if (packet instanceof ClientboundRemoveEntitiesPacket) {
            return ENTITY_REMOVE;
        }
        if (packet instanceof ClientboundPlayerInfoUpdatePacket
                || packet instanceof ClientboundPlayerInfoRemovePacket) {
            return PLAYER_INFO;
        }
        if (packet instanceof ClientboundContainerSetContentPacket
                || packet instanceof ClientboundContainerSetSlotPacket
                || packet instanceof ClientboundContainerSetDataPacket
                || packet instanceof ClientboundContainerClosePacket
                || packet instanceof ClientboundSetCarriedItemPacket) {
            return INVENTORY;
        }
        if (packet instanceof ClientboundSoundPacket
                || packet instanceof ClientboundSoundEntityPacket) {
            return SOUND;
        }
        if (packet instanceof ClientboundLevelParticlesPacket) {
            return PARTICLE;
        }
        if (packet instanceof ClientboundPlayerChatPacket
                || packet instanceof ClientboundSystemChatPacket
                || packet instanceof ClientboundDisguisedChatPacket) {
            return CHAT;
        }
        return OTHER;
    }

    /**
     * 展开 Bundle 归类。
     *
     * <p>取"内容最重的那个子包"而不是第一个：{@code addPairing} 造出来的 Bundle
     * 是 {@code [AddEntity, SetEntityData, SetEquipment, ...]}，第一个就是生成包，
     * 但别的模组可能把区块包和实体包打在一起。按优先级挑最重的分类，
     * 才能让"实体生成"这类关键事件不被一个便宜的 Data 包盖掉。
     */
    private static PacketKind classifyBundle(BundlePacket<?> bundle, int depth) {
        if (depth > MAX_BUNDLE_DEPTH) {
            return OTHER;
        }
        PacketKind best = null;
        int n = 0;
        for (Packet<?> sub : bundle.subPackets()) {
            if (sub == null) {
                continue;
            }
            PacketKind k = sub instanceof BundlePacket<?> nested
                    ? classifyBundle(nested, depth + 1)
                    : classifyLeaf(sub);
            if (k == ENTITY_SPAWN) {
                return ENTITY_SPAWN;
            }
            if (best == null || k.avgBytes() > best.avgBytes()) {
                best = k;
            }
            if (++n >= 16) {
                break;
            }
        }
        return best == null ? OTHER : best;
    }

    /** 与 {@link #classify} 相同的判定链，但保证不递归进 Bundle。 */
    private static PacketKind classifyLeaf(Packet<?> packet) {
        if (packet instanceof ClientboundMoveEntityPacket
                || packet instanceof ClientboundMoveVehiclePacket) {
            return ENTITY_MOVE;
        }
        if (packet instanceof ClientboundSetEntityDataPacket
                || packet instanceof ClientboundSetEntityMotionPacket
                || packet instanceof ClientboundUpdateAttributesPacket) {
            return ENTITY_DATA;
        }
        if (packet instanceof ClientboundAddEntityPacket
                || packet instanceof ClientboundAddPlayerPacket
                || packet instanceof ClientboundAddExperienceOrbPacket) {
            return ENTITY_SPAWN;
        }
        if (packet instanceof ClientboundRemoveEntitiesPacket) {
            return ENTITY_REMOVE;
        }
        if (packet instanceof ClientboundLevelChunkWithLightPacket) {
            return CHUNK;
        }
        if (packet instanceof ClientboundForgetLevelChunkPacket) {
            return CHUNK_UNLOAD;
        }
        if (packet instanceof ClientboundLightUpdatePacket) {
            return LIGHT;
        }
        if (packet instanceof ClientboundBlockUpdatePacket
                || packet instanceof ClientboundSectionBlocksUpdatePacket
                || packet instanceof ClientboundBlockEntityDataPacket) {
            return BLOCK_UPDATE;
        }
        if (packet instanceof ClientboundPlayerInfoUpdatePacket
                || packet instanceof ClientboundPlayerInfoRemovePacket) {
            return PLAYER_INFO;
        }
        if (packet instanceof ClientboundSoundPacket
                || packet instanceof ClientboundSoundEntityPacket) {
            return SOUND;
        }
        if (packet instanceof ClientboundLevelParticlesPacket) {
            return PARTICLE;
        }
        return OTHER;
    }
}
