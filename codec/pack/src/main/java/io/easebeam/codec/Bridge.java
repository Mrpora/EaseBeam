package io.easebeam.codec;

/**
 * EaseBeam 外置解码包入口（M11）。
 *
 * 本 APK 只包含 LGPL 构建的 FFmpeg 动态库（libavformat/libavcodec/libavutil/libswresample）
 * 与本文方转码桥 libeasebeam_codec.so：输入本机回环 socket 的 Matroska 分片，输出本机回环
 * socket 的 Matroska 流（视频 ES 原样直通 + 所选音轨软解后编码 AAC）。
 *
 * 主应用通过独立 classloader 加载本类；本 APK 与主应用无代码/签名耦合，用户可自行卸载或
 * 用自行编译的 FFmpeg 重新打包替换本解码包（LGPL 动态链接可替换要求）。
 */
public final class Bridge {
    static {
        System.loadLibrary("avutil");
        System.loadLibrary("swresample");
        System.loadLibrary("avcodec");
        System.loadLibrary("avformat");
        System.loadLibrary("easebeam_codec");
        try {
            DiagLog.record("bridge_loaded version=" + version());
        } catch (Throwable ignored) {
            DiagLog.record("bridge_loaded");
        }
    }

    private Bridge() {}

    /** 版本标识（含 FFmpeg 版本与许可证配置）。 */
    public static native String version();

    /**
     * 阻塞执行一次转码会话，直到输入流结束/出错/被 stop()。
     * @return 0 成功；负值错误码。
     */
    public static native int transcode(int inPort, int outPort);

    /**
     * 带本机回环鉴权 token 的阻塞转码会话（B-05）。
     * 输入/输出 socket 建连后立即发送 ASCII token + '\n'，主应用验签通过后再收发数据。
     * @return 0 成功；负值错误码。
     */
    public static native int transcodeWithToken(int inPort, int outPort, String token);

    /**
     * 通用容器 / 纯音频转封装桥（支持 AVI / ASF / WMV / WMA / APE / WavPack / TTA / FLV 等
     * ExoPlayer 无法原生解复用的格式；自动探测输入格式并输出流式 Matroska）。
     * 视频存在时原样直通，音频解码后重编码为 48k 立体声 AAC；纯音频文件输出仅含音轨的 MKV。
     * @return 0 成功；负值错误码。
     */
    public static native int remuxToMkv(int inPort, int outPort, String token);

    /** 请求停止当前 transcode 会话（线程安全）。 */
    public static native void stop();

    /**
     * 打开纯音频软解会话（输出固定为交错立体声 PCM 16-bit LE，供 ExoPlayer 自定义音频渲染器使用）。
     * @param codecName 编解码短名（ac3 / eac3 / dts / truehd / mlp / opus / flac / mp1 / mp2 / alac / vorbis / aac / wmav1 / wmav2 / wmapro / wmalossless / ape / wavpack / tta / amrnb / amrwb / pcm_* / adpcm_*）。
     * @return 非 0 原生句柄；0 表示失败或不支持。
     */
    public static native long audioOpen(String codecName, int sampleRate, int channels, byte[] extradata);

    /**
     * 解码单包压缩音频，返回交错立体声 PCM 16-bit LE 字节数组（暂无输出帧返回空数组，严重错误返回 null）。
     */
    public static native byte[] audioDecode(long handle, byte[] data, int offset, int length);

    /** 刷新解码器内部缓冲（seek/断流恢复时调用）。 */
    public static native void audioFlush(long handle);

    /** 输出采样率（Hz）。 */
    public static native int audioGetSampleRate(long handle);

    /** 输出声道数（固定 2，立体声）。 */
    public static native int audioGetChannels(long handle);

    /** 释放纯音频软解会话。 */
    public static native void audioClose(long handle);
}
