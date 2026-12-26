package io.easebeam.airplay.audio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 封面 art 解码+像素预算（plan M6 Task E-3 步骤 4——W4 挂账清偿之一）：
 * DMAP `asar` 之外的 coverart 字节**后台单线程 executor 解码**（调用面=
 * AirPlaySession 的 `airplay-art-decode` 线程——**禁主线程**，挂账义务红线），目标
 * 视图尺寸×2 像素预算上限，超限按 2 的幂降采样（BitmapFactory inSampleSize 语义）。
 *
 * ## 纯函数/Android 面切分（JVM 单测口径）
 * - [sampleSizeFor]：纯函数——预算→inSampleSize（2 的幂，≥1）；超尺寸降采样断言=
 *   CoverArtDecoderTest 钉面（plan 自测「executor 解码单测（超尺寸降采样断言）」）。
 * - [decodeToPayload]：Android 面（BitmapFactory）——JVM mockable jar 下 decode 恒 null
 *   →返回 null（兜底分支可单测）；真解码路径真机面（A9 披露）。
 *
 * ## 交付形态（字节级预算收口——口径披露）
 * 预算收口的产物**重编码 JPEG(q90) 字节**（[decodeToPayload]），经 CastUiBus.post
 * 主线程 Handler 交付 UI——UI 侧（W4 现状/E-4 终接线）对预算内字节做轻量二次解码。
 * 理由：[io.easebeam.app.ui.cast.CastUiState.AudioOnly].art 契约为 ByteArray（W4 定版，
 * 本 task 零触碰），Bitmap 无法入载荷；预算字节令 UI 面解码内存/耗时恒有界（原 DMAP
 * art 可达数 MB）。坏字节/解码失败→null（UI 光斑残影兜底——姊妹 spec §4.2 音频行）。
 *
 * 预算口径：目标视图=接收页封面槽 220dp（res m3_lumen_layer_small）×2 上限=440dp；
 * 像素值取密度上界 2x（320dpi）→[DEFAULT_BUDGET_PX]=880px（session 无 Context 面，
 * 常量披露——低密度设备预算内字节稍大，仅解码耗时差，无正确性问题）。
 */
object CoverArtCodec {

    /** 预算上限（px）=220dp 封面槽×2×密度上界 2x=880px（口径见类 KDoc）。 */
    const val DEFAULT_BUDGET_PX = 880

    private const val TAG = "cover-art"

    /**
     * 预算→inSampleSize（纯函数）：最小 2 的幂使 `max(srcW,srcH)/inSample ≤ budgetPx`
     * （整数除法语义）；原图已在预算内→1（不放大的语义——BitmapFactory inSampleSize 契约）。
     * [budgetPx] ≤0 非法（require——预算语义面，调用方传错即暴露）。
     */
    fun sampleSizeFor(srcW: Int, srcH: Int, budgetPx: Int): Int {
        require(budgetPx > 0) { "pixel budget must be positive: $budgetPx" }
        val maxSide = maxOf(srcW, srcH)
        var sample = 1
        while (maxSide / sample > budgetPx) {
            sample *= 2
        }
        return sample
    }

    /**
     * 预算内解码→JPEG(q90) 字节（Android 面；预算字节=UI 交付形态，见类 KDoc）。
     * 步骤：bounds 探尺寸→[sampleSizeFor] 降采样解码→（幂次粒度残超终裁：inSampleSize
     * 后必 ≤ 预算——2 的幂除法满足 max/2^k ≤ budget 于 k=ceil(log2(max/budget))，
     * 见单测边界例）→JPEG 压缩。任一步失败/坏字节→null（光斑残影兜底）。
     */
    fun decodeToPayload(bytes: ByteArray, budgetPx: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Log.w(TAG, "cover art bounds invalid (${bounds.outWidth}x${bounds.outHeight}) — null")
            return null
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, budgetPx)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: run {
            Log.w(TAG, "cover art decode failed — null（光斑残影兜底）")
            return null
        }
        val payload = ByteArrayOutputStream().use { sink ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, sink)
            sink.toByteArray()
        }
        bitmap.recycle()
        if (payload.isEmpty()) {
            Log.w(TAG, "cover art compress produced empty payload — null")
            return null
        }
        Log.d(
            TAG, "cover art decoded: ${bounds.outWidth}x${bounds.outHeight} " +
                "inSample=${opts.inSampleSize} budget=$budgetPx payload=${payload.size}B",
        )
        return payload
    }
}
