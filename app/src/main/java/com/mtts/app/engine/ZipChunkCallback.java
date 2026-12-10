package com.mtts.app.engine;

import kotlin.jvm.functions.Function1;

/**
 * sherpa-onnx JNI 的生成回调桥接。
 *
 * <p>⚠️ 这个类必须用 <b>Java</b> 写，不能用 Kotlin。
 *
 * <p>sherpa 的 JNI 用
 * {@code GetMethodID(cls, "invoke", "([F)Ljava/lang/Integer;")}
 * 查找回调方法（已从 libsherpa-onnx-jni.so 的字符串表核实存在该签名）。
 * JNI 要求方法的<b>返回类型是装箱的 Integer</b>，参数是 float[]。
 *
 * <p>而 Kotlin 编译器为 {@code (FloatArray) -> Int} 只生成：
 * <ul>
 *   <li>{@code invoke([F)I} —— 原始 int 返回，签名不匹配</li>
 *   <li>{@code invoke(Ljava/lang/Object;)Ljava/lang/Object;} —— 桥接，签名也不匹配</li>
 * </ul>
 * Kotlin 2.x 的 lambda 更是走 invokedynamic，经 D8 脱糖成
 * {@code Xxx$$ExternalSyntheticLambdaN}，同样没有装箱签名。
 * JNI 查不到方法后，会在随后的 {@code NewFloatArray} 时检测到 pending
 * exception 并 SIGABRT —— 表现为进程直接闪退。
 *
 * <p>Java 实现泛型接口 {@code Function1<float[], Integer>} 时，javac 会同时
 * 生成类型化的 {@code Integer invoke(float[])} 与擦除桥接
 * {@code Object invoke(Object)}，前者正是 JNI 需要的
 * {@code ([F)Ljava/lang/Integer;}。
 */
public final class ZipChunkCallback implements Function1<float[], Integer> {

    /** 把一块生成好的采样交给 Kotlin 侧处理（重采样、发送等）。 */
    public interface Sink {
        void onChunk(float[] samples);
    }

    private final Sink sink;

    public ZipChunkCallback(Sink sink) {
        this.sink = sink;
    }

    /** 真正的业务方法：javac 生成的签名是 ([F)Ljava/lang/Integer; */
    @Override
    public Integer invoke(float[] samples) {
        try {
            sink.onChunk(samples);
        } catch (Throwable ignored) {
            // 上层关闭/取消时不应让 native 线程抛异常
        }
        return Integer.valueOf(1); // 1 = 继续生成，0 = 停止
    }
}
