package com.teleportnetopt.config;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * {@code config/teleport_netopt-common.toml} 的定义。
 *
 * <p>这里只负责"生成文件 + 提供默认值"。运行时真正读的是 {@link Settings} 里的快照 ——
 * 因为 Forge 的 {@code ConfigValue} 在文件被外部修改后不会自己刷新，
 * 而 {@code /tnp reload} 必须能立刻生效。两边的键名要保持一致。
 *
 * <p>默认值一律保守：传送窗口内每 tick 只放 10 个区块包，比原版一次性倾泻几十个慢，
 * 但慢在"多等一两秒"上，而不是"服务器卡住所有人"上。玩家脚下那几圈（{@code instantRadiusChunks}）
 * 例外，永远立即发送 —— 缺了它客户端会站不住，反而制造位置回弹。
 */
public final class TnpConfig {

    public static final ForgeConfigSpec SPEC;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("general");
        b.comment("总开关。关闭后本模组不改任何发包行为（延迟、拦截、取消全部停止），",
                        "只保留\"非主线程发包次数\"这一个只读计数 —— 它不改变行为，",
                        "但是判断有没有第三方模组在异步发包的唯一线索。",
                        "这个开关对主线程和非主线程一视同仁：关闭后任何线程的实体包都不再",
                        "被延迟、不再被取消，包括非主线程的断连保护。理由是\"关掉就等于没装\"，",
                        "一个关闭的模组不应该改变原版的发包行为；此时断连连接上的包会按原版",
                        "语义进入 Connection 的内部队列，与本模组无关。")
                .define("enabled", true);
        b.comment("是否统计 S2C 数据包。关闭后 /tnp dump 无数据，但传送优化仍然生效。",
                        "统计只在发送热路径上做三次数组自增，开销可以忽略。")
                .define("metricsEnabled", true);
        b.pop();

        b.push("chunk_budget");
        b.comment("每 tick 发送区块包的【最低】速率。真正的速率由下面的 drainTargetTicks 决定，",
                        "这里只是下限：队列很小时按这个值发，不会慢到一卡一卡。",
                        "原版是一次性把目标位置周围的区块全部推下去，视距 8 时接近 300 个包，",
                        "在 2 核机器上这一瞬间就是几百毫秒的停顿。",
                        "设为 0 表示不限制（等于关闭该功能）。")
                .defineInRange("chunkBudgetPerTick", 10, 0, 64);
        b.comment("把传送后的区块队列在这么多 tick 内排完（20 tick = 1 秒）。",
                        "这一项比固定速率重要得多。队列 650 个、固定 4/tick 时要铺 8 秒，",
                        "这 8 秒里客户端一直没有周围地形：它按空气算物理，服务端按实地判定，",
                        "于是不断 moved wrongly 把玩家拉回去 —— 也就是\"卡在原地、反复回弹\"。",
                        "设为 40（2 秒）后，速率会随队列长度自动放大，铺完时间恒定。",
                        "网络差的玩家可以调到 60~80；设为 0 则回到固定速率模式（不推荐）。")
                .defineInRange("drainTargetTicks", 40, 0, 200);
        b.comment("自适应速率的上限，防止队列爆量时一 tick 推出几百个包又把尖峰做回来。",
                        "队列 650、目标 2 秒时实际速率约 15/tick，远低于这个上限。")
                .defineInRange("maxChunkBudgetPerTick", 64, 1, 256);
        b.comment("玩家周围这么大范围内的区块永远不排队，立即发送（单位：区块，1 = 3x3）。",
                        "默认 3：以玩家所在区块为中心的 7x7 = 49 个区块直接放行。",
                        "这几圈是\"落脚地\"，缺了客户端就连站都站不住 —— 宁可让它一瞬间到，",
                        "也不能让它排队。调大更稳，代价是传送瞬间的尖峰更集中。")
                .defineInRange("instantRadiusChunks", 3, 0, 16);
        b.comment("传送后维持预算控制的 tick 数。20 tick = 1 秒。",
                        "太短会把压力重新挤回一瞬间，太长会让远处区块迟迟不出现。")
                .defineInRange("teleportWindowTicks", 40, 0, 200);
        b.comment("队列积压上限。超过这个数就直接放行，不再排队。",
                        "默认 1024：跨维度传送视距拉满时队列会到 600~700，压到 384 会让多出来的包",
                        "绕过限速直接推下去，尖峰反而回来。每包约 40KB，1024 个上限约 40MB 临时内存。")
                .defineInRange("maxQueuedChunks", 1024, 16, 8192);
        b.comment("每 tick 释放区块包时，是否按\"离玩家距离\"由近到远排序。",
                        "开启后玩家脚下的地形先出现，观感更好；关闭则按到达顺序发出。")
                .define("sortByDistance", true);
        b.pop();

        b.push("entity_track");
        b.comment("传送后多少 tick 内延迟非关键实体的生命周期包。0 表示关闭。",
                        "窗口内新实体的【生成 / 数据 / 属性 / 移除】会按原始顺序排队，",
                        "等区块铺得差不多了再按同样顺序放出。只延迟生成、不延迟数据与移除，",
                        "会让客户端收到未知实体的更新，或留下永远不消失的幽灵实体。")
                .defineInRange("entityTrackSuppressTicks", 20, 0, 200);
        b.comment("是否启用实体生命周期延迟。1.2.0 起默认关闭。",
                        "这个功能收益不稳定：最近实测窗口内只延迟到 0 个实体包，却承担了",
                        "实体状态不同步的风险。1.2.0 已补齐 add/data/remove 的顺序管理，",
                        "但仍要等\"实测有明确收益\"的证据，所以默认不开。",
                        "开启后建议用 /tnp status 观察\"延迟实体\"计数是否明显大于 0。")
                .define("suppressEntitySpawn", false);
        b.pop();

        b.push("entity_queue");
        b.comment("【强制容量限制】单玩家实体生命周期队列的条目上限。",
                        "条目 = 一条生成 / 一条数据 / 一个移除 id。一个 Bundle 记 1 条（不拆包）。",
                        "达到上限时本模组会把该玩家队列按 FIFO 整体释放，并在本窗口内降级为直发 ——",
                        "既不丢包也不重排，代价是那一刻会集中放出一批包。",
                        "默认 1024：实测一次传送进入有 ~150 个实体的区域，生成+数据条目约 450 条，",
                        "256 会在正常地形就被顶穿并降级。这不是可关闭的优化开关。")
                .defineInRange("maxQueuedPerPlayer", 1024, 16, 8192);
        b.comment("【强制容量限制】全服实体队列条目上限。超出时会释放触发者，并按队列长度",
                        "依次释放其他玩家（每次最多 8 个），直到降到 90% 以下。")
                .defineInRange("maxQueuedGlobal", 8192, 64, 65536);
        b.comment("【强制容量限制】全服实体队列的**估算**内存上限（字节），默认 64 MiB。",
                        "估算 = 包类型均值 + 每条固定开销，不含 Netty 堆外缓冲，不等于 JVM 实际占用；",
                        "用途是发现数量级异常，不是精确计量。")
                .defineInRange("maxEstimatedBytes", 67_108_864, 1_048_576, 536_870_912);
        b.comment("占用达到该百分比时打印一条告警（10 秒限流）。只影响日志。")
                .defineInRange("warnAtPercent", 70, 50, 95);
        b.comment("是否打印占用告警。关闭它不会关闭上面三个强制上限。")
                .define("warnEnabled", true);
        b.pop();

        b.push("diagnostics");
        b.comment("传送快照向前回看多少秒。上限 10。")
                .defineInRange("snapshotBeforeSeconds", 5, 0, 10);
        b.comment("传送快照向后记录多少秒。上限 10。")
                .defineInRange("snapshotAfterSeconds", 5, 0, 10);
        b.comment("是否在每次传送时自动生成快照文件。",
                        "关掉后仍可用 /tnp dump 查看内存中的最近一次记录。")
                .define("autoSnapshot", true);
        b.comment("单次快照文件体积上限（字节）。超出后只保留汇总，不再逐项展开。")
                .defineInRange("maxSnapshotBytes", 1_048_576, 65_536, 8_388_608);
        b.comment("保留最近多少个快照文件，超出的自动删除。")
                .defineInRange("keepSnapshotFiles", 50, 1, 500);
        b.comment("是否自动把快照写到后台线程。1.2.1 起本项语义已收紧：",
                        "关闭不再意味着\"主线程同步写\"，而是\"跳过自动落盘\"——",
                        "因为主线程做文件 IO 会在多人同时传送时叠加成数毫秒的停顿。",
                        "需要看某一次快照时，用 /tnp dump <玩家> --save 手动落盘（命令线程，与主循环无关）。")
                .define("snapshotAsync", true);
        b.comment("异步写队列上限。磁盘慢或传送极密集时，超出的快照会被丢弃并计数",
                        "（/tnp status 可见），而不是无限堆在内存里。",
                        "硬上界 256，填再大也不会超过。")
                .defineInRange("snapshotQueueCapacity", 128, 8, 256);
        b.pop();

        b.push("detection");
        b.comment("单 tick 位移超过多少格判定为传送。",
                        "取 32 是为了避开鞘翅俯冲、载具加速和高速弹射 —— 它们单 tick 不会超过这个值，",
                        "而真正的传送（/tp、传送门、模组传送）通常是几百上千格。")
                .defineInRange("teleportDistanceThreshold", 32.0D, 8.0D, 512.0D);
        b.comment("两次传送判定的最小间隔（毫秒），防止连续坐标抖动反复开窗。")
                .defineInRange("minTeleportIntervalMs", 500, 0, 10_000);
        b.comment("【诊断开关】是否观测位置确认流程。默认开启，**与下面的半径参数完全独立**。",
                        "开启后只在**传送窗口内**统计：移动包到达时待确认目标点是否仍非空、",
                        "客户端上报位置距目标多远、若按旧逻辑改写会命中多少次。",
                        "只读取字段、只累加计数，不修改 awaitingPositionFromClient，",
                        "不改变原版的丢弃 / 重发 / 回滚行为。",
                        "关掉它不影响任何功能，只是 /tnp status 里那组观测计数不再增长。",
                        "1.2.2 起这是唯一的观测开关；半径填 0 也不会再关闭观测。")
                .define("ackObserve", true);
        b.comment("【诊断口径】位置确认观测的距离分档线（格）。只影响统计，不影响任何行为。",
                        "移动包到达时若待确认目标点仍非空，就把\"客户端上报位置与目标点的距离\"",
                        "与该值比较：小于等于它计入\"若改写会命中\"，大于它计入\"确实在等重发\"。",
                        "0 = 不分档：只统计观测数与待确认数，两项分档计数保持 0。",
                        "推荐 32：足够覆盖\"传送后走出一间房子\"的距离。")
                .defineInRange("ackObserveRadius", 32, 0, 256);
        b.pop();

        b.push("network");
        b.comment("网络栈调优总开关。关闭后不改压缩、不加 flush 处理器，只保留传送逻辑。",
                        "这部分能力来自 Krypton 的思路，但只用纯 Java 实现，不加载任何 native 库。")
                .define("enabled", true);
        b.comment("zlib 压缩级别。原版是 6。",
                        "实测（120KB 区块包，200 次均值）：6 级 0.96ms/包，2 级 0.33ms/包，",
                        "压缩后体积 8.4% vs 10.3% —— 快 2.9 倍，只多用 22% 带宽。",
                        "传送时 200 个区块包意味着省下约 127ms 的纯 CPU 时间。",
                        "2 核机器建议 2；带宽紧张、CPU 有余可以 4；填 -1 表示保持原版不干预。",
                        "注意 0 不是\"不压缩\"，而是\"压了但不缩小\"，比透传更费，所以这里不接受 0。")
                .defineInRange("compressionLevel", 2, -1, 9);
        b.comment("低于这个字节数的包不压缩，直接透传。原版 256。",
                        "调高能省 CPU（小包压缩几乎没收益），代价是带宽略增。",
                        "实体移动包大多在 20~60 字节，它们本来就在阈值之下。")
                .defineInRange("compressionThreshold", 256, 64, 65_536);
        b.comment("是否合并 flush。原版每发一个包就 flush 一次，传送瞬间 200 个区块包就是 200 次系统调用。",
                        "合并后同一次 event loop 迭代内只落一次盘。玩家正在读数据时不合并，避免增加延迟感。")
                .define("flushConsolidate", true);
        b.comment("每多少次 flush 强制落一次盘。太小等于没合并，太大会让包攒在缓冲区里。",
                        "默认 16：200 个区块包变成 13 次系统调用。")
                .defineInRange("flushConsolidateAfter", 16, 2, 256);
        b.comment("检测到 Krypton 系模组时，是否强制由本模组接管压缩。",
                        "默认 false：两者都改同一条压缩路径，同时开启只会互相覆盖。",
                        "如果你已经确认 Krypton 在你机器上更慢并把它留在 mods 里，可以设 true 让本模组覆盖它。")
                .define("forceCompressionOverride", false);
        b.pop();

        SPEC = b.build();
    }

    private TnpConfig() {
    }
}
