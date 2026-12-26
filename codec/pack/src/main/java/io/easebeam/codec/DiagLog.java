package io.easebeam.codec;

import android.os.Build;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * EaseBeam 外置解码包诊断日志辅助类（无 UI、零外联、API 21 兼容）。
 *
 * 解码包以独立 APK（io.easebeam.codec）运行在主应用进程空间内，原生层日志可通过
 * `adb logcat -s EaseBeamCodec` 查看；主应用导出诊断日志时亦通过反射调用
 * {@link #snapshot()} 读取本类缓冲与能力快照（无硬依赖、不影响 LGPL 动态替换）。
 */
public final class DiagLog {
    private static final int MAX_ENTRIES = 200;
    private static final int MAX_ENTRY_LEN = 320;
    private static final String MASK = "***";
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|smb|webdavs?|ftps?|sftp|nfs|rtsp|rtmp)://[^\\s\"'<>)]+");
    private static final Pattern KV_PATTERN = Pattern.compile(
            "(?i)\\b(token|auth|secret|password|passwd|pass|pwd|key|sig|signature|cookie|authorization|mac|bssid|ssid)(\\s*[:=]\\s*)([^\\s&,;}\\]]+)");
    private static final Pattern MAC_PATTERN = Pattern.compile(
            "\\b[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}\\b|\\b[0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5}\\b");

    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> RING = new ArrayDeque<String>();

    private DiagLog() {}

    /** 记录一条脱敏后的运行事件（有界环形缓冲，最多 200 条）。 */
    public static void record(String event) {
        if (event == null || event.isEmpty()) return;
        String clean = redact(event);
        if (clean.length() > MAX_ENTRY_LEN) {
            clean = clean.substring(0, MAX_ENTRY_LEN);
        }
        String line = utcNow() + " " + clean;
        synchronized (LOCK) {
            RING.addLast(line);
            while (RING.size() > MAX_ENTRIES) {
                RING.removeFirst();
            }
        }
    }

    /** 脱敏 URL 与常见敏感键值。 */
    public static String redact(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = URL_PATTERN.matcher(raw).replaceAll("[redacted-url]");
        s = KV_PATTERN.matcher(s).replaceAll("$1$2" + MASK);
        return MAC_PATTERN.matcher(s).replaceAll(MASK);
    }

    /** 清空环形缓冲。 */
    public static void clear() {
        synchronized (LOCK) {
            RING.clear();
        }
    }

    /** 返回解码包版本、ABI、能力摘要与近期脱敏事件快照（纯文本）。 */
    public static String snapshot() {
        String bridgeVer;
        try {
            bridgeVer = Bridge.version();
        } catch (Throwable t) {
            bridgeVer = "unavailable (" + t.getClass().getSimpleName() + ")";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Package: io.easebeam.codec\n");
        sb.append("BridgeVersion: ").append(bridgeVer).append('\n');
        sb.append("ABIs: ").append(joinAbis()).append('\n');
        sb.append("AndroidSDK: ").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("AudioDecoders: ac3, eac3, dts, truehd, mlp, opus, flac, mp1, mp2, alac, vorbis, aac, wmav1, wmav2, wmapro, wmalossless, ape, wavpack, tta, amrnb, amrwb, adpcm_ima_wav, adpcm_ms, pcm_s16be, pcm_s24be, pcm_s32be, pcm_u8, pcm_mulaw, pcm_alaw, pcm_dvd, pcm_bluray\n");
        sb.append("Demuxers: matroska, mov, mpegts, mpegps, avi, flv, ogg, flac, wav, mp3, asf, ape, wv, tta, amr\n");
        sb.append("Note: native EaseBeamCodec logs are captured by host app log export or `adb logcat -s EaseBeamCodec`.\n");

        synchronized (LOCK) {
            sb.append("Events(").append(RING.size()).append("):\n");
            if (RING.isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (String e : RING) {
                    sb.append("  ").append(e).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String joinAbis() {
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis == null || abis.length == 0) return "unknown";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < abis.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(abis[i]);
        }
        return sb.toString();
    }

    private static String utcNow() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }
}
