package com.teleportnetopt.compat;

import com.teleportnetopt.TeleportNetOpt;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.language.IModInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 启动自检：谁已经在管区块发送了？
 *
 * <p>本模组的区块预算本质是"接管发送节奏"。如果已经装了专门做这件事的模组，
 * 两边各管一套，结果通常是区块发得更慢（两份预算叠加），而不是更快。
 * 所以检测到就主动让出，日志里写清楚为什么，玩家不会以为模组没生效。
 *
 * <p>Krypton 系不接管区块发送，它优化的是 Netty 编解码。装它的时候本模组照常工作，
 * 属于叠加优化 —— 但要在日志里点明，免得以后出问题先怀疑到我们头上。
 */
public final class CompatCheck {

    /** 明确接管区块发送的模组。命中即让出。 */
    private static final String[] CHUNK_SENDER_IDS = {
            "chunk_sending", "chunksending", "chunksendingmod", "chunkloading"
    };
    private static final String[] CHUNK_SENDER_NAMES = {
            "chunk sending", "chunksending"
    };

    /** 网络栈优化，可叠加，但要提示。 */
    private static final String[] NETWORK_IDS = {
            "krypton", "kryptonreforged", "krypton_reforged",
            "krypton_fnp", "kryptonfnp", "kryptonreno", "krypton_reno"
    };
    private static final String[] NETWORK_NAMES = {
            "krypton"
    };

    /** 会改变区块节奏但不是"接管发送"的，仅提示。 */
    private static final String[] CHUNK_PIPELINE_IDS = {
            "c2me", "c2meforge", "c2me_forge"
    };

    private static volatile boolean chunkControlYielded;
    private static volatile boolean networkStackPresent;
    private static final List<String> detected = new ArrayList<>();
    private static final List<String> notes = new ArrayList<>();

    private CompatCheck() {
    }

    public static void run() {
        detected.clear();
        notes.clear();
        chunkControlYielded = false;
        networkStackPresent = false;

        List<IModInfo> mods;
        try {
            mods = ModList.get().getMods();
        } catch (Throwable t) {
            // 极端情况下 ModList 还没就绪，不能让兼容性检查把启动带崩
            TeleportNetOpt.LOGGER.warn("[TNP] 无法读取模组列表，兼容性自检跳过：{}", t.toString());
            return;
        }

        for (IModInfo info : mods) {
            String id = info.getModId().toLowerCase(Locale.ROOT);
            String name = String.valueOf(info.getDisplayName()).toLowerCase(Locale.ROOT);
            if (id.equals(TeleportNetOpt.MODID)) {
                continue;
            }

            if (matches(id, name, CHUNK_SENDER_IDS, CHUNK_SENDER_NAMES)) {
                detected.add(info.getModId() + " (" + info.getDisplayName() + ")");
                chunkControlYielded = true;
            } else if (matches(id, name, NETWORK_IDS, NETWORK_NAMES)) {
                detected.add(info.getModId() + " (" + info.getDisplayName() + ")");
                networkStackPresent = true;
                notes.add(info.getDisplayName() + " 是网络栈优化，同样会改写压缩/flush 路径 —— "
                        + "本模组的网络层已自动让出，避免两边互相覆盖。"
                        + "两者只需留一个：如果实测它更慢，移除它并保留本模组。");
            } else if (matches(id, name, CHUNK_PIPELINE_IDS, new String[0])) {
                detected.add(info.getModId() + " (" + info.getDisplayName() + ")");
                notes.add(info.getDisplayName() + " 会改变区块生成/加载节奏，建议先用 /tnp dump 确认传送卡顿来源再调预算");
            }
        }

        if (chunkControlYielded) {
            TeleportNetOpt.LOGGER.warn("[TNP] 检测到区块发送类模组：{}", String.join(", ", detected));
            TeleportNetOpt.LOGGER.warn("[TNP] 为避免两套预算互相拖慢，本模组的区块预算功能已自动停用；"
                    + "实体追踪抑制与快照诊断仍然可用。");
            TeleportNetOpt.LOGGER.warn("[TNP] 如需强制启用，把配置里的 chunkBudgetPerTick 保持大于 0 也无法覆盖 —— "
                    + "这是刻意的，两套节流叠加只会更慢。要接管请先移除上述模组。");
        } else if (!detected.isEmpty()) {
            TeleportNetOpt.LOGGER.info("[TNP] 兼容性自检：检测到 {}", String.join(", ", detected));
            for (String note : notes) {
                TeleportNetOpt.LOGGER.info("[TNP] {}", note);
            }
        } else {
            TeleportNetOpt.LOGGER.info("[TNP] 兼容性自检：未发现已知的区块发送类模组，区块预算功能启用");
        }
    }

    private static boolean matches(String id, String name, String[] ids, String[] names) {
        for (String candidate : ids) {
            if (id.equals(candidate)) {
                return true;
            }
        }
        for (String candidate : names) {
            if (name.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    public static boolean chunkControlYielded() {
        return chunkControlYielded;
    }

    /** 是否检测到 Krypton 系网络优化模组。命中时本模组让出压缩接管。 */
    public static boolean networkStackPresent() {
        return networkStackPresent;
    }

    public static List<String> detected() {
        return new ArrayList<>(detected);
    }

    public static List<String> notes() {
        return new ArrayList<>(notes);
    }
}
