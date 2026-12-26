package io.easebeam.app.ui.player

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.media3.ui.PlayerView
import io.easebeam.app.ExoPlayerPort

/**
 * 换源冻结层纯策略状态机（A3a.6a，spec §8 两层最小兜底的层②判定面）。
 *
 * 资格判定（[decide]）：全部满足才 [VideoFreezePolicy.Decision.Capture]（抓帧冻结、
 * proceed 推迟到完成），任一不满足 [VideoFreezePolicy.Decision.Skip]（fail-open，
 * proceed 由调用方同步立即执行，不阻塞换台）：
 * - COMPAT_ACTIVE：兼容解码后端接管中（Exo surface 无有效画面，抓帧无意义）；
 * - API_TOO_LOW：PixelCopy 需 API 24+（API21–23 只靠层① `keepContentOnPlayerReset`）；
 * - NO_RENDERED_FRAME：上一源尚未渲染任何帧（冷启动/纯音频）——抓帧只会得到黑底，
 *   且 VOD 冷启动保持零额外延迟；
 * - NOT_SURFACE_VIEW / SURFACE_NOT_ATTACHED / ZERO_SIZE：无有效 SurfaceView 画面；
 * - OVER_PIXEL_BUDGET：surface 尺寸超 1920×1080 预算（防 4K ≈33MB 分配，跳过不缩放）；
 * - OVERLAY_ACTIVE：冻结层已显示或抓帧在途——快速连续换台保留首帧不重抓。
 *
 * 尝试令牌（stale-token discard，与 brief「token 防竞态」对齐）：每次抓帧
 * [beginAttempt] 取单调递增令牌；新尝试/清理（[endActiveAttempt]）使旧令牌过期，
 * 过期令牌的迟到回调由 [VideoFreezeOverlay] 丢弃并回收位图。
 *
 * watchdog：[watchdogExpired]（注入 [clock] 便于单测）；默认 125ms 落在 spec
 * 「100–150ms」区间内。超时即 fail-open proceed（恰一次），抓帧本身仍在途——
 * 迟到回调路径负责位图回收（在途 PixelCopy 可能仍写该 bitmap，超时点立即 recycle
 * 有使用已回收位图的崩溃风险）。
 */
class VideoFreezePolicy(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    val watchdogTimeoutMs: Long = DEFAULT_WATCHDOG_MS,
) {

    /** Skip 原因（仅日志/测试断言用；对用户无感知——fail-open 静默直通）。 */
    enum class SkipReason {
        COMPAT_ACTIVE,
        API_TOO_LOW,
        NO_RENDERED_FRAME,
        NOT_SURFACE_VIEW,
        SURFACE_NOT_ATTACHED,
        ZERO_SIZE,
        OVER_PIXEL_BUDGET,
        OVERLAY_ACTIVE,
    }

    /** 判定结果。 */
    sealed class Decision {
        /** 抓帧冻结：proceed 推迟到抓帧完成/失败/超时恰一次回调。 */
        object Capture : Decision()

        /** fail-open：立即 proceed（[reason] 记日志）。 */
        data class Skip(val reason: SkipReason) : Decision()
    }

    /**
     * 资格入参快照（主线程采集一次、[decide] 纯函数判定）。
     *
     * @param apiLevel 运行 API（PixelCopy 门槛）
     * @param frameAvailable port 侧判定：上一源已渲染至少一帧且非 compat 接管
     * @param compatActive 兼容解码后端接管中
     * @param surfaceView `PlayerView.videoSurfaceView`（null / TextureView 均不适用）
     * @param surfaceAttached surface 已挂窗（isAttachedToWindow）
     * @param surfaceWidth/Height surface 实测尺寸（0 = 未 layout）
     * @param overlayActive 冻结层显示中或抓帧在途（保留首帧不重抓）
     * @param budgetWidth/Height 像素预算上限（1920×1080，超限跳过）
     */
    data class Eligibility(
        val apiLevel: Int,
        val frameAvailable: Boolean,
        val compatActive: Boolean,
        val surfaceView: View?,
        val surfaceAttached: Boolean,
        val surfaceWidth: Int,
        val surfaceHeight: Int,
        val overlayActive: Boolean,
        val budgetWidth: Int = MAX_BUDGET_WIDTH,
        val budgetHeight: Int = MAX_BUDGET_HEIGHT,
    )

    fun decide(e: Eligibility): Decision = when {
        e.compatActive -> Decision.Skip(SkipReason.COMPAT_ACTIVE)
        e.apiLevel < PIXEL_COPY_MIN_API -> Decision.Skip(SkipReason.API_TOO_LOW)
        !e.frameAvailable -> Decision.Skip(SkipReason.NO_RENDERED_FRAME)
        e.surfaceView == null || e.surfaceView !is SurfaceView -> Decision.Skip(SkipReason.NOT_SURFACE_VIEW)
        !e.surfaceAttached -> Decision.Skip(SkipReason.SURFACE_NOT_ATTACHED)
        e.surfaceWidth <= 0 || e.surfaceHeight <= 0 -> Decision.Skip(SkipReason.ZERO_SIZE)
        e.surfaceWidth > e.budgetWidth || e.surfaceHeight > e.budgetHeight ->
            Decision.Skip(SkipReason.OVER_PIXEL_BUDGET)
        e.overlayActive -> Decision.Skip(SkipReason.OVERLAY_ACTIVE)
        else -> Decision.Capture
    }

    // ---- 尝试令牌（主线程内使用；单调递增，0 = 无在途尝试）----

    /** 开始新抓帧尝试：使旧令牌过期并返回新令牌。 */
    fun beginAttempt(): Long {
        nextToken += 1
        activeToken = nextToken
        return activeToken
    }

    /** 令牌是否仍有效（未被新尝试/清理作废）。 */
    fun isAttemptActive(token: Long): Boolean =
        token != TOKEN_NONE && token == activeToken

    /** 作废当前尝试（stop/release/onLeaveFrame 或本次尝试收尾）。 */
    fun endActiveAttempt() {
        activeToken = TOKEN_NONE
    }

    /** 当前时钟（watchdog 起点采集）。 */
    fun nowMs(): Long = clock()

    /** watchdog 是否已超时（[startedAtMs] 为 [nowMs] 采集的起点）。 */
    fun watchdogExpired(startedAtMs: Long): Boolean =
        clock() - startedAtMs >= watchdogTimeoutMs

    private var nextToken: Long = TOKEN_NONE
    private var activeToken: Long = TOKEN_NONE

    companion object {
        /** PixelCopy(SurfaceView) 最低 API（spec §8：API<24 只靠层①）。 */
        const val PIXEL_COPY_MIN_API = 24

        /** 像素预算上限：1920×1080 ARGB_8888 ≈8MB；超限跳过（防 4K ≈33MB 分配）。 */
        const val MAX_BUDGET_WIDTH = 1920
        const val MAX_BUDGET_HEIGHT = 1080

        /** 无在途尝试的令牌哨兵值。 */
        const val TOKEN_NONE = 0L

        /** watchdog 缺省（spec 100–150ms 区间内取 125ms）。 */
        const val DEFAULT_WATCHDOG_MS = 125L
    }
}

/**
 * 换源冻结层（A3a.6a，spec §8 层②）：`PlayerView.getOverlayFrameLayout()` 内的
 * [ImageView]（MATCH_PARENT / FIT_CENTER / 不可点击不可聚焦 / 无障碍 NO），在
 * `ExoPlayerPort.play()` 换源（setMediaSource）前经 [captureThenSwitch] 以 PixelCopy
 * （API 24+）抓 `getVideoSurfaceView()` 当前帧显示，把换源期间 surface 被清空的
 * 黑闪盖住；仅在 `onRenderedFirstFrame`（经 port `onLeaveFrame`）撤除。
 *
 * 行为纪律（brief Step 3）：
 * - **fail-open 不阻塞换台**：资格不满足/失败/异常/OOM/超时一律立即 proceed（恰一次）；
 *   资格不满足时 proceed 同步执行（冷启动/VOD 无 eligible 帧 → 零额外延迟）；
 * - **proceed 恰一次**：每个尝试的 proceed 恰好执行 1 次（成功/失败/超时）或 0 次
 *   （被 stop/release/新 play 作废）；换源落地由 port 侧代次复查兜底（spec A-LIVE-1）；
 * - **token 防竞态**：每次抓帧一个令牌；onLeaveFrame/新尝试作废旧令牌，迟到回调丢弃
 *   并回收位图；同一时刻至多一个在途尝试（OVERLAY_ACTIVE 资格项保证）；
 * - **单 bitmap 懒分配**：首次 eligible 抓帧才分配 ARGB_8888 位图（surface 尺寸已受
 *   预算约束），hide/迟到丢弃时 recycle，下次尝试重新分配；
 * - **主线程**：全部视图操作在主线程执行（port 主线程体内调用）；PixelCopy 回调经
 *   主线程 [Handler]（构造注入）投递。
 *
 * 回收时机披露：hide（onLeaveFrame）时若无在途抓帧立即回收；有在途抓帧时延迟到其迟到
 * 回调路径回收（避免在途 PixelCopy 写已回收位图崩溃）；watchdog 超时后位图交由下一次
 * 尝试/清理路径接管——迟到回调仅在无更新尝试在途时回收（复审 I-1：防共享位图
 * use-after-recycle）；若回调永久丢失（系统缺陷），位图留存至下一次 onLeaveFrame
 * （上界 = 单个预算位图 ≈8MB，可接受）。
 */
class VideoFreezeOverlay(
    private val playerView: PlayerView,
    private val policy: VideoFreezePolicy = VideoFreezePolicy(),
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val captureDelegate: CaptureDelegate = PixelCopyCaptureDelegate,
    private val bitmapFactory: (width: Int, height: Int) -> Bitmap = { w, h ->
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    },
) : ExoPlayerPort.FreezeHost {

    /**
     * 抓帧委托（可注入替代便于单测）：返回 false = 同步发起失败（fail-open）；
     * 受理后必须在 [callbackHandler]（主线程）回调 [onResult] 恰一次（true = 成功）。
     */
    fun interface CaptureDelegate {
        fun capture(
            source: SurfaceView,
            dst: Bitmap,
            callbackHandler: Handler,
            onResult: (ok: Boolean) -> Unit,
        ): Boolean
    }

    /** 真实 PixelCopy 委托：`PixelCopy.request(SurfaceView, Bitmap, listener, handler)`。 */
    @RequiresApi(Build.VERSION_CODES.N)
    object PixelCopyCaptureDelegate : CaptureDelegate {
        override fun capture(
            source: SurfaceView,
            dst: Bitmap,
            callbackHandler: Handler,
            onResult: (ok: Boolean) -> Unit,
        ): Boolean = try {
            PixelCopy.request(source, dst, { result -> onResult(result == PixelCopy.SUCCESS) }, callbackHandler)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "PixelCopy request failed: ${t.javaClass.simpleName}")
            false
        }
    }

    private var imageView: ImageView? = null
    private var bitmap: Bitmap? = null

    /** 冻结层显示中（ImageView VISIBLE 且已挂位图）。 */
    private var shown = false

    /** 在途抓帧令牌（TOKEN_NONE = 无在途）。 */
    private var pendingToken: Long = VideoFreezePolicy.TOKEN_NONE

    /** 已提交给 PixelCopy 但尚未收到回调的数量（独立于 pendingToken：watchdog 超时后仍可能写入位图）。 */
    private var inFlightCopies = 0

    /** 当前在途尝试的 watchdog 任务（完成后 removeCallbacks 防泄漏）。 */
    private var watchdog: Runnable? = null

    // 单测观测面（白盒断言；生产零读点）
    internal var recycleCount: Int = 0
        private set

    internal fun isShownForTest(): Boolean = shown

    internal fun bitmapForTest(): Bitmap? = bitmap

    // ---------------------------------------------------- ExoPlayerPort.FreezeHost

    override fun captureThenSwitch(frameAvailable: Boolean, compatActive: Boolean, proceed: () -> Unit) {
        val surface = playerView.videoSurfaceView
        val decision = policy.decide(
            VideoFreezePolicy.Eligibility(
                apiLevel = Build.VERSION.SDK_INT,
                frameAvailable = frameAvailable,
                compatActive = compatActive,
                surfaceView = surface,
                surfaceAttached = surface?.isAttachedToWindow == true,
                surfaceWidth = surface?.width ?: 0,
                surfaceHeight = surface?.height ?: 0,
                overlayActive = shown || pendingToken != VideoFreezePolicy.TOKEN_NONE || inFlightCopies > 0,
            ),
        )
        if (decision is VideoFreezePolicy.Decision.Skip) {
            Log.i(TAG, "freeze skip: ${decision.reason} → proceed immediately")
            proceed() // fail-open 同步直通（零额外延迟）
            return
        }
        startCapture(proceed)
    }

    override fun onLeaveFrame() {
        // 撤冻结层（新源首帧已渲染 / stop / error / ended / audio-only Ready / compat
        // 接管 / release）。先作废在途尝试令牌（迟到回调丢弃），再 GONE；位图回收延迟
        // 到迟到回调路径（在途 PixelCopy 可能仍写该 bitmap）。
        val hadInFlight = pendingToken != VideoFreezePolicy.TOKEN_NONE || inFlightCopies > 0
        finishAttempt()
        shown = false
        imageView?.visibility = View.GONE
        imageView?.setImageDrawable(null)
        if (!hadInFlight) recycleBitmap()
    }

    // ---------------------------------------------------- 内部

    private fun startCapture(proceed: () -> Unit) {
        val token = policy.beginAttempt()
        pendingToken = token
        val surface = playerView.videoSurfaceView as SurfaceView
        val bmp = try {
            // 单 bitmap 懒分配：首次 eligible 才分配（回收后下次重新分配）
            bitmap ?: bitmapFactory(surface.width, surface.height).also { bitmap = it }
        } catch (t: Throwable) {
            Log.w(TAG, "freeze bitmap alloc failed: ${t.javaClass.simpleName}")
            finishAttempt()
            proceed() // OOM 等：fail-open 不阻塞换台
            return
        }
        val startedAtMs = policy.nowMs()
        val accepted = try {
            captureDelegate.capture(surface, bmp, mainHandler) { ok -> onCaptureResult(token, ok, proceed) }
        } catch (t: Throwable) {
            Log.w(TAG, "freeze capture threw: ${t.javaClass.simpleName}")
            false
        }
        if (!accepted) {
            Log.i(TAG, "freeze capture rejected synchronously → proceed")
            finishAttempt()
            proceed()
            return
        }
        inFlightCopies++
        val w = Runnable { onWatchdog(token, proceed) }
        watchdog = w
        mainHandler.postDelayed(w, policy.watchdogTimeoutMs)
    }

    private fun onCaptureResult(token: Long, ok: Boolean, proceed: () -> Unit) {
        if (inFlightCopies > 0) inFlightCopies--
        if (!policy.isAttemptActive(token)) {
            Log.i(TAG, "freeze capture callback stale → discard")
            if (pendingToken == token) pendingToken = VideoFreezePolicy.TOKEN_NONE
            if (!shown && pendingToken == VideoFreezePolicy.TOKEN_NONE && inFlightCopies == 0) recycleBitmap()
            return
        }
        finishAttempt()
        if (ok) {
            showOverlay()
        } else {
            Log.i(TAG, "freeze capture failed → fail-open proceed")
        }
        proceed()
    }

    private fun onWatchdog(token: Long, proceed: () -> Unit) {
        watchdog = null
        if (!policy.isAttemptActive(token)) return // 已完成/已作废：无动作（proceed 恰一次纪律）
        finishAttempt()
        Log.i(TAG, "freeze capture watchdog timeout → fail-open proceed")
        proceed()
    }

    /** 收尾当前尝试：令牌作废、pending 清零、watchdog 反注册（幂等）。 */
    private fun finishAttempt() {
        policy.endActiveAttempt()
        pendingToken = VideoFreezePolicy.TOKEN_NONE
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
    }

    private fun showOverlay() {
        val bmp = bitmap ?: return
        val iv = ensureImageView() ?: return
        iv.setImageBitmap(bmp)
        iv.visibility = View.VISIBLE
        shown = true
        Log.i(TAG, "freeze overlay shown (${bmp.width}x${bmp.height})")
    }

    /** 懒创建冻结层 ImageView（挂 `getOverlayFrameLayout()`，视图属性见类 KDoc）。 */
    private fun ensureImageView(): ImageView? {
        imageView?.let { return it }
        val overlayFrame = playerView.overlayFrameLayout ?: return null
        val iv = ImageView(playerView.context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlayFrame.addView(iv)
        imageView = iv
        return iv
    }

    /** 回收共享位图（仅未显示且无在途 PixelCopy 时安全；先摘除 ImageView 引用再延迟 recycle）。 */
    private fun recycleBitmap() {
        if (shown || inFlightCopies > 0) return
        val bmp = bitmap ?: return
        bitmap = null
        imageView?.setImageDrawable(null)
        recycleCount++
        mainHandler.post { runCatching { bmp.recycle() } }
    }

    private companion object {
        const val TAG = "VideoFreezeOverlay"
    }
}
