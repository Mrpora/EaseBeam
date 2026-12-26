package io.easebeam.app.compat

import android.media.MediaPlayer
import android.os.Parcel
import android.util.Log
import android.view.Surface

/**
 * HiPlayer（海思 libplayer / HiMediaPlayer）隐藏 invoke 通道封装。
 *
 * 系统 MediaPlayer 在本机实为 HiMediaPlayer，提供 `invoke(Parcel request, Parcel reply)`
 * 扩展命令（见 HiTvPlayer 反编译类 HiMediaPlayerInvoke 与 libhiplayer_adapter.so）：
 *  - 5008 SET_AV_SYNC_MODE / 5009 GET_AV_SYNC_MODE（0 DISABLE, 1 AUTO, 2 PCR, 3 VID, 4 AUD, 5 SCR）
 *  - 5322 SET_AVSYNC_START_REGION(plusMs, negMs)（要求 plus>=0, neg<=0；默认 30/-20ms）
 *  - 5328 SET_SUB_SURFACE(surface)、5144 SET_SUB_MODE(mode)（内嵌字幕渲染到独立 Surface；
 *    字幕轨选择/关闭走重建会话，见 MkvIndex.sliceHeader，不使用 5101/5135 热切换）
 *
 * 请求格式：writeInterfaceToken("android.media.IMediaPlayer") + writeInt(cmd) + 参数；
 * 回包第一个 int 为状态（0=成功），其后为返回值。
 */
internal object HiPlayerInvoke {
    private const val TAG = "HiPlayerInvoke"

    const val CMD_SET_AV_SYNC_MODE = 5008
    const val CMD_GET_AV_SYNC_MODE = 5009
    const val CMD_SET_AVSYNC_START_REGION = 5322
    const val CMD_SET_SUB_SURFACE = 5328
    const val CMD_SET_SUB_MODE = 5144

    /** AV_SYNC_MODE：音轨时钟为主（视频追音频，BT 延迟补偿靠视频时间戳后移 + 区域放宽）。 */
    const val AV_SYNC_MODE_AUD = 4

    /** 区域额外余量：容忍解码/调度抖动，避免逐帧纠正造成忽慢忽快。 */
    private const val SYNC_REGION_MARGIN_MS = 250

    private val invokeMethod by lazy {
        runCatching {
            val m = MediaPlayer::class.java.getDeclaredMethod(
                "invoke",
                Parcel::class.java,
                Parcel::class.java,
            )
            m.isAccessible = true
            m
        }.onFailure { Log.w(TAG, "MediaPlayer.invoke 不可用: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }

    fun invoke(
        mp: MediaPlayer,
        cmd: Int,
        vararg args: Int,
        surface: Surface? = null,
    ): IntArray? {
        val m = invokeMethod ?: return null
        val req = Parcel.obtain()
        val rep = Parcel.obtain()
        try {
            req.writeInterfaceToken("android.media.IMediaPlayer")
            req.writeInt(cmd)
            for (a in args) req.writeInt(a)
            if (surface != null) surface.writeToParcel(req, 1)
            m.invoke(mp, req, rep)
            rep.setDataPosition(0)
            if (rep.dataAvail() < 4) return null
            val status = rep.readInt()
            val n = rep.dataAvail() / 4
            val out = IntArray(1 + n)
            out[0] = status
            for (i in 0 until n) out[1 + i] = rep.readInt()
            return out
        } catch (t: Throwable) {
            Log.w(TAG, "invoke $cmd 失败: ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            req.recycle()
            rep.recycle()
        }
    }

    /**
     * 配置音画同步：AUD 模式 + 起始同步区域覆盖视频时间戳后移量。
     * 视频轨 PTS 人为后移 [videoDelayMs]（蓝牙补偿）后，默认 ±30/-20ms 区域每帧都判越界，
     * HiPlayer 持续纠正→忽慢忽快/丢帧；把 plus 扩到 delay+margin、neg 放到 -margin 后，
     * 偏移落在区域内，画面按正常节奏输出且仍与延迟后的音频对齐。
     */
    fun applyAvSync(mp: MediaPlayer, videoDelayMs: Int) {
        val plus = videoDelayMs.coerceAtLeast(0) + SYNC_REGION_MARGIN_MS
        val neg = -SYNC_REGION_MARGIN_MS
        val mode = invoke(mp, CMD_SET_AV_SYNC_MODE, AV_SYNC_MODE_AUD)
        val region = invoke(mp, CMD_SET_AVSYNC_START_REGION, plus, neg)
        Log.i(TAG, "applyAvSync delay=$videoDelayMs mode($AV_SYNC_MODE_AUD)=${mode?.toList()} region($plus,$neg)=${region?.toList()}")
    }

    /**
     * SET_SUB_SURFACE 的 Parcel 序列与系统 HiVideoPlayer（HisiVideoView.setSubtitleSurfaceInvoke）
     * 一致：writeToParcel 后 rewind 并用本地 Surface.readFromParcel 过一遍，invoke 后再读一遍，
     * 保证子画面 Surface 的 FD 引用在 Parcel 生命周期内被正确接管。
     */
    fun setSubtitleSurface(mp: MediaPlayer, surface: Surface): Boolean {
        val m = invokeMethod ?: return false
        val req = Parcel.obtain()
        val rep = Parcel.obtain()
        try {
            req.writeInterfaceToken("android.media.IMediaPlayer")
            req.writeInt(CMD_SET_SUB_SURFACE)
            val pos = req.dataPosition()
            surface.writeToParcel(req, 1)
            req.setDataPosition(pos)
            surface.readFromParcel(req)
            m.invoke(mp, req, rep)
            req.setDataPosition(pos)
            surface.readFromParcel(req)
            rep.setDataPosition(0)
            if (rep.dataAvail() < 4) return false
            val status = rep.readInt()
            Log.i(TAG, "setSubtitleSurface status=$status")
            return status == 0
        } catch (t: Throwable) {
            Log.w(TAG, "setSubtitleSurface 失败: ${t.javaClass.simpleName}: ${t.message}")
            return false
        } finally {
            req.recycle()
            rep.recycle()
        }
    }

    /** mode=1：字幕渲染到 SET_SUB_SURFACE 指定的独立 Surface（系统 HiVideoPlayer 同款）。 */
    fun setSubtitleMode(mp: MediaPlayer, mode: Int): Boolean {
        val r = invoke(mp, CMD_SET_SUB_MODE, mode)
        Log.i(TAG, "setSubtitleMode($mode)=${r?.toList()}")
        return r?.firstOrNull() == 0 && r != null
    }
}
