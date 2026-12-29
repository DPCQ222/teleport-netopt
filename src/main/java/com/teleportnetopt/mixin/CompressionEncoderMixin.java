package com.teleportnetopt.mixin;

import com.teleportnetopt.net.NetStats;
import com.teleportnetopt.net.NetTuning;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.FriendlyByteBuf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.zip.Deflater;

/**
 * 压缩热路径：调级别 + 复用输入缓冲。
 *
 * <p>原版 {@code encode} 每处理一个包就 {@code new byte[packetSize]}。一个 120KB 的区块包
 * 就是一次 120KB 分配，视距 8 传送时 200 个包 = 24MB 临时垃圾。这些大数组在 G1 里
 * 直接落进 humongous 区，很容易把一次 young GC 催成 concurrent cycle —— 而 GC 停顿
 * 恰好发生在"服务器最忙、玩家最需要顺滑"的那两秒。改成复用后这份分配归零。
 *
 * <p><b>为什么一个 {@code @Shadow} 都不用</b>：这套工具链（MixinGradle 0.7 +
 * ForgeGradle 6 + official mappings）不会为 {@code @Shadow} 字段生成 refmap 条目 ——
 * 方法映射有、字段映射没有。开发环境跑得好好的，进正式服（SRG 命名，字段叫
 * {@code f_129445_}）就会因为找不到 {@code deflater} 直接崩在启动阶段。所以这里改成
 * 两条不依赖字段映射的路子：{@link Redirect} 掉 {@code new Deflater()} 拿到实例引用，
 * {@link Inject} 在构造末尾用参数拿阈值，全部存进 {@code @Unique} 字段。
 *
 * <p>{@code require = 0} 是刻意的：如果别的模组（Krypton 系）用 {@code @Overwrite}
 * 接管了这个方法，我们的注入会被 Mixin 拒绝。那时宁可不生效，也不能让服务器起不来。
 */
@Mixin(CompressionEncoder.class)
public abstract class CompressionEncoderMixin {

    /** 构造时创建的那个 Deflater。用 redirect 拿到引用，避免 shadow 字段。 */
    @Unique
    private Deflater tnp$deflater;

    /** 生效阈值。默认 -1 表示没拿到，此时不接管 encode。 */
    @Unique
    private int tnp$threshold = -1;

    /** 分块输出缓冲，与原版 {@code encodeBuf} 同为 8KB，只是换成自有字段。 */
    @Unique
    private byte[] tnp$outBuf = new byte[8192];

    /**
     * 把 {@code new Deflater()} 换成带级别的实例。
     *
     * <p>{@code nowrap} 必须保持 false（单参构造就是带 zlib 头的那种）。协议里的压缩流
     * 带 zlib 头，客户端解压时会校验它 —— 这里要是图快换成 raw deflate，
     * 客户端第一步就 {@code incorrect header check}。
     */
    @Redirect(
            method = "<init>",
            at = @At(value = "NEW", target = "java/util/zip/Deflater"),
            require = 0
    )
    private Deflater tnp$createDeflater() {
        int level = NetTuning.compressionLevel();
        Deflater d = level >= 1 && level <= 9 ? new Deflater(level) : new Deflater();
        this.tnp$deflater = d;
        return d;
    }

    /**
     * 记下阈值。
     *
     * <p>只允许往上调：客户端解码时会校验 {@code size >= threshold}，
     * 压缩一个低于协商阈值的包会直接抛 {@code Badly compressed packet}。
     * 反过来"少压缩"（把本该压的包透传）是协议允许的，所以调高安全。
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void tnp$captureThreshold(int threshold, CallbackInfo ci) {
        this.tnp$threshold = Math.max(threshold, NetTuning.compressionThreshold());
    }

    /**
     * 接管压缩，唯一的改动是"复用输入缓冲"，其余逐行照抄原版，包括
     * {@code writeVarInt} 写的是未压缩长度、分块输出的循环结构。
     *
     * <p>这段逻辑错一个字节就是协议损坏，所以不做任何"顺手优化"。
     *
     * <p>method 必须写完整描述符：这个类有两个同名的 {@code encode}
     * （一个收 {@code ByteBuf}，一个是编译器生成的 {@code Object} 桥接方法）。
     * 只写方法名时注解处理器无法唯一确定目标，refmap 会留下解析不了的条目。
     */
    @Inject(
            method = "encode(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;Lio/netty/buffer/ByteBuf;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void tnp$reuseInputBuffer(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out,
                                      CallbackInfo ci) throws Exception {
        if (this.tnp$deflater == null || !NetTuning.compressionTakeover()) {
            return;
        }

        int size = msg.readableBytes();
        FriendlyByteBuf buf = new FriendlyByteBuf(out);

        if (size < this.tnp$threshold) {
            // 与原版透传分支一致：长度前缀写 0，数据原样跟上
            buf.writeVarInt(0);
            buf.writeBytes(msg);
            NetStats.recordPassthrough();
            ci.cancel();
            return;
        }

        int outStart = out.writerIndex();
        byte[] input = NetTuning.inputBuffer(size);
        msg.readBytes(input, 0, size);
        buf.writeVarInt(size);

        byte[] outBuf = this.tnp$outBuf;
        long started = System.nanoTime();
        this.tnp$deflater.setInput(input, 0, size);
        this.tnp$deflater.finish();
        try {
            while (!this.tnp$deflater.finished()) {
                int produced = this.tnp$deflater.deflate(outBuf);
                buf.writeBytes(outBuf, 0, produced);
            }
        } finally {
            // 异常时也必须 reset，否则这个 Deflater 会把上一包的状态带进下一包，
            // 表现为"某个玩家之后的包全是乱码"，排查起来极其费时
            this.tnp$deflater.reset();
        }
        NetStats.recordCompressed(size, out.writerIndex() - outStart, System.nanoTime() - started);
        ci.cancel();
    }
}
