package io.easebeam.app.ui.home

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dp
import io.easebeam.app.ui.dialogScrollMaxHeightPx
import io.easebeam.app.ui.dialogWidthPx
import io.easebeam.app.Prefs
import io.easebeam.app.R
import io.easebeam.app.codec.CodecPack
import io.easebeam.app.codec.CodecPackSession
import io.easebeam.app.diag.DiagLogExporter
import io.easebeam.app.companion.CompanionBridge
import io.easebeam.app.companion.CompanionPairingManager
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.CastBus
import io.easebeam.app.ReceiverService
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.ui.px
import io.easebeam.app.thumbs.ThumbGraph
import io.easebeam.app.network.SortMode
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import java.util.UUID

/**
 * M3 对话框族六种（M3-W2 Task 5，spec §4.6）：改名（设备名）/删除确认（历史记录）/
 * 清空确认（历史记录）/添加服务器（含 SMB 预填形态）/设置+AirPlay 诊断区——predecessor
 * 挂点（RecentRowView.onDeleteRequested/onClearRequested、ResourceRowView
 * onAddRequested/onPrefillRequested/onSetupRequested）的回接执行体。
 *
 * 视觉=spec §4.6 token 单点（[show] 脚手架）：对话框窗底 m3_surface、圆角 14
 * （m3_radius_dialog）、标题 TitleS 24 Medium、正文 BodyS2 18、按钮=文字按钮（accent 主
 * 操作/text_secondary 次操作）——无实体按钮底，TV 焦点描边（m3_focus_stroke accent，
 * [focusRing]）直接作用文字按钮（FirstRunCard 确认按钮同族几何）。
 *
 * 语义=现状平移（plan「M1/M2 语义零变更」）：
 * - [rename]/[settings]：MainActivity 三卡动作——设备名写 Prefs.deviceName（空白仅 toast
 *   不落盘，setter 同闸）+重启服务重新通告（[restartReceiverService]：stop→500ms→start，
 *   SSDP 通告/desc.xml 新装配重建）；开机自启切换立即生效（BootReceiver 每次开机读
 *   Prefs）；重新通告=byebye→alive 全量重通告+toast；
 * - [deleteConfirm]/[clearAllConfirm]：HistoryActivity.confirmDeleteOne/confirmClearAll
 *   文案与确认语义逐字承接（删除“X”？/清空全部播放记录？；删除=危险动作仍默认聚焦=
 *   现状 AlertDialog positive 默认焦点口径零变更——M2 TOFU「危险动作不默认聚焦」为
 *   SFTP 指纹不符专属安全默认，不同族不并）；
 * - [addServer]：AddServerDialog 现状字段集与校验零变更的简化平移（字段集=类型 ◀▶ 轮播
 *   六协议+主机/端口/用户名/密码，RTSP 单字段；端口落库口径与预填表=M3DialogModel 钉面）；
 *   [ServerStore] 写路径（upsert/setCredentials）UI 主线程串行（ServerStore KDoc ①席 M-1
 *   纪律——调用侧 M3HomeActivity 行区回调用同线程保持）。
 *
 * AlertDialog=android.app.AlertDialog（framework）——plan 写「androidx.appcompat.app
 * AlertDialog（M1/M2 沿用）」系笔误：M1/M2 现状实码全为 framework AlertDialog
 * （AddServerDialog/MainActivity/HistoryActivity import 核对），照现状平移（T3 笔误
 * 「核现状实码为准」同款处理，披露见 TDR）。
 *
 * ServerStore 复用（T3 ①席 I-2）：[addServer] 不自建 store——M3HomeActivity 经
 * ResourceRowView.serverStoreForDialogWrite 单点传递 T3 已建实例（构造两处封顶，
 * 禁第三处构造）。
 */
object M3Dialogs {

    /**
     * 限高滚动容器（UI-03）：测量高度按 [maxHeightPx] 截断（AT_MOST），
     * 并禁用自身焦点以防吞掉弹窗首焦点；供 M3Dialogs / AddServerDialog 共用。
     */
    internal class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        init {
            isFocusable = false
            isFocusableInTouchMode = false
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = if (maxHeightPx > 0) {
                val hMode = MeasureSpec.getMode(heightMeasureSpec)
                val hSize = MeasureSpec.getSize(heightMeasureSpec)
                val limit = if (hMode == MeasureSpec.UNSPECIFIED) maxHeightPx else minOf(hSize, maxHeightPx)
                MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }

    /**
     * 宿主 Activity 弹窗生命周期与焦点隔离回调（QA-3 BB-03/BB-04）：
     * - [onDialogShown]：弹窗显示时登记（onDestroy 统一 dismiss 防 WindowLeaked，
     *   同时递增计数阻断宿主视图树焦点的泄漏/背景焦点环）；
     * - [onDialogDismissed]：弹窗关闭时反登记（计数归零恢复焦点接收）。
     */
    internal interface ModalDialogHost {
        fun onDialogShown(dialog: AlertDialog)
        fun onDialogDismissed(dialog: AlertDialog)
    }

    /** 重启服务进行中闸（MainActivity.restartingService 进程级平移——防双触发竞态）。 */
    @Volatile
    private var restartingService = false

    /**
     * 服务重启进行中查询口（M3-W2 T6 接线平移）：M3HomeActivity.onStart 跳过
     * ReceiverService.start 的判据（MainActivity.onStart `restartingService` 闸平移——
     * 重启 stop→500ms→start 窗口内的 start 会取消框架排队的 destroy，旧实例 started 闸
     * 吞掉重启致改名不生效）。闸本体在本 object（改名/重新通告触发点），主页只读。
     */
    val isReceiverServiceRestarting: Boolean
        get() = restartingService

    /**
     * AirPlay 诊断区数据源（AP-V5，spec §4.6 设置行卡「广播状态正常/失败原因+禁用原因」）：
     * 数据源=姊妹 spec §3.1 注册自检/端口自检（W6+ 接入）——本 wave 占位态，null/空白时
     * 渲染「AirPlay：未启用」常量；W6+ 由调用侧传入实值（接口预留）。
     */
    data class SettingDiagnostics(val airplay: String)

    // ------------------------------------------------------------ 六对话框入口

    /**
     * 改名（设备名）对话框（MainActivity.showRenameDialog 平移）：输入框预填现名+光标
     * 置尾；OK 回调交调用侧（现状：空白→toast 不落盘；非空→写 Prefs+重启服务+toast）。
     * 回调参数=trim 后文本（现状同口径）。
     */
    fun rename(ctx: Activity, old: String, onOk: (String) -> Unit) {
        val input = EditText(ctx).apply {
            TextViewCompat.setTextAppearance(this, R.style.M3Text_BodyM)
            setText(old)
            setSingleLine(true)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
            setHintTextColor(ContextCompat.getColor(ctx, R.color.m3_text_disabled))
            setHint(R.string.m3_dlg_name_hint)
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = editorBackground(ctx)
            val padH = ctx.dp(EDITOR_PAD_H_DP)
            setPadding(padH, ctx.dp(EDITOR_PAD_V_DP), padH, ctx.dp(EDITOR_PAD_V_DP))
            setSelection(text.length)
            interceptDpadUpDown()
        }
        val content = column(ctx)
        content.addView(input)
        lateinit var dialog: AlertDialog
        val save = textButton(ctx, ctx.getString(R.string.m3_dlg_save), primary = true) {
            dialog.dismiss()
            onOk(input.text.toString().trim())
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_rename_title), content, save, cancel, input)
    }

    /**
     * SMB 共享文件夹选择（D-M10-4 真机修复）：列出自动扫描/探测到的可用磁盘共享，
     * 由用户选定后 [onPick] 回传共享名。
     */
    fun shareChooser(ctx: Activity, host: String, shares: List<String>, onPick: (String) -> Unit) {
        val content = column(ctx)
        content.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_share_host, host)))
        lateinit var dialog: AlertDialog
        var firstFocus: TextView? = null
        val itemParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(SHARE_ITEM_GAP_DP) }
        for (share in shares) {
            val item = textButton(ctx, share, primary = false) {
                dialog.dismiss()
                onPick(share)
            }
            content.addView(item, itemParams)
            if (firstFocus == null) firstFocus = item
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        if (firstFocus == null) firstFocus = cancel
        dialog = show(
            ctx, ctx.getString(R.string.m3_dlg_share_pick_title), content, null, cancel, firstFocus,
        )
    }

    /**
     * 可复用文本输入对话框（M12 Task 5；spec §4.3/§4.6）——manualShare 对话框同构抽离：
     * EditText 单行 + IME_DONE + DPAD 上下拦截 + 确认/取消文字按钮；[onOk] 收 trim 后文本。
     * [onDismiss] 仅在取消/BACK 关闭时触发（确认路径跳过，避免 API ≤29 异步 dismiss 抢焦）。
     * 共享列表手动输入与搜索（Task 6）共用；发现卡 shareChooser 的 hint/标题/按钮语义不变。
     */
    fun textInput(
        ctx: Activity,
        titleRes: Int,
        hintRes: Int,
        initial: String,
        confirmRes: Int,
        onDismiss: (() -> Unit)? = null,
        onOk: (String) -> Unit,
    ) {
        val input = EditText(ctx).apply {
            TextViewCompat.setTextAppearance(this, R.style.M3Text_BodyM)
            setSingleLine(true)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
            setHintTextColor(ContextCompat.getColor(ctx, R.color.m3_text_disabled))
            setHint(hintRes)
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = editorBackground(ctx)
            val padH = ctx.dp(EDITOR_PAD_H_DP)
            setPadding(padH, ctx.dp(EDITOR_PAD_V_DP), padH, ctx.dp(EDITOR_PAD_V_DP))
            if (initial.isNotEmpty()) {
                setText(initial)
                setSelection(text.length)
            }
            interceptDpadUpDown()
        }
        val content = column(ctx)
        content.addView(input)
        lateinit var dialog: AlertDialog
        // 确认/取消区分（API ≤29 上 OnDismissListener 经 Handler 异步派发，可能在 onOk 之后
        // 才执行——若取消回落也在确认时触发会把焦点从结果首行抢回按钮）：确认路径先置位，
        // 异步 dismiss 回调据此跳过；取消/BACK 才触发 [onDismiss]。
        var confirmed = false
        val ok = textButton(ctx, ctx.getString(confirmRes), primary = true) {
            confirmed = true
            dialog.dismiss()
            onOk(input.text.toString().trim())
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            ctx.getString(titleRes),
            content,
            ok,
            cancel,
            input,
            onDismiss = if (onDismiss != null) ({ if (!confirmed) onDismiss() }) else null,
        )
    }

    /**
     * 排序单选对话框（M12 Task 6；spec §4.6）：6 项（名称 A→Z / 名称 Z→A / 大小 从大到小 /
     * 大小 从小到大 / 时间 从新到旧 / 时间 从旧到新）；当前项以既有 `● 当前` 文案标记；
     * 确认=选择并关闭（[onPick] 回传枚举名；确认路径不触发 onDismiss），取消/BACK=关闭并触发
     * [onDismiss]（聚焦回落面）。
     * 结构同 [shareChooser]：单选行列表单列可聚焦 + 取消文字按钮 + [show] 脚手架。
     */
    fun sortChooser(
        ctx: Activity,
        current: String,
        onDismiss: (() -> Unit)? = null,
        onPick: (String) -> Unit,
    ) {
        val content = column(ctx)
        lateinit var dialog: AlertDialog
        val currentName = SortMode.fromName(current).name
        var firstFocus: TextView? = null
        var currentFocus: TextView? = null
        // 确认/取消区分（同 textInput：OnDismiss 异步派发，确认路径由 onPick 自行落焦）
        var confirmed = false
        val itemParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(SHARE_ITEM_GAP_DP) }
        for ((mode, labelRes) in SORT_OPTIONS) {
            val label = if (mode.name == currentName) {
                "${ctx.getString(labelRes)} ${ctx.getString(R.string.m3_player_panel_current)}"
            } else {
                ctx.getString(labelRes)
            }
            val item = textButton(ctx, label, primary = mode.name == currentName) {
                confirmed = true
                dialog.dismiss()
                onPick(mode.name)
            }
            content.addView(item, itemParams)
            if (firstFocus == null) firstFocus = item
            if (mode.name == currentName) currentFocus = item
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(
            ctx, ctx.getString(R.string.m3_browse_sort_title), content, null, cancel,
            currentFocus ?: firstFocus ?: cancel,
            onDismiss = if (onDismiss != null) ({ if (!confirmed) onDismiss() }) else null,
        )
    }

    /** 排序选项表（枚举名 → 文案键；spec §4.6 六项顺序）。 */
    private val SORT_OPTIONS: List<Pair<SortMode, Int>> = listOf(
        SortMode.NAME_ASC to R.string.m3_browse_sort_name_asc,
        SortMode.NAME_DESC to R.string.m3_browse_sort_name_desc,
        SortMode.SIZE_DESC to R.string.m3_browse_sort_size_desc,
        SortMode.SIZE_ASC to R.string.m3_browse_sort_size_asc,
        SortMode.DATE_DESC to R.string.m3_browse_sort_date_desc,
        SortMode.DATE_ASC to R.string.m3_browse_sort_date_asc,
    )

    /**
     * 删除确认（HistoryActivity.confirmDeleteOne 平移——「删除记录」/「删除“X”？」/
     * 「删除」/「取消」文案逐字承接）：[onOk]=确认后执行（M3HomeActivity 接线
     * recentRow.deleteOne）。
     */
    fun deleteConfirm(ctx: Activity, name: String, onOk: () -> Unit) {
        val content = column(ctx)
        content.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_delete_confirm, name)))
        lateinit var dialog: AlertDialog
        val delete = textButton(ctx, ctx.getString(R.string.m3_dlg_delete_ok), primary = true) {
            dialog.dismiss()
            onOk()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_delete_title), content, delete, cancel, delete)
    }

    /**
     * 清空确认（HistoryActivity.confirmClearAll 平移——「清空播放记录」/「清空全部播放
     * 记录？」/「清空」文案逐字承接）：[onOk]=确认后执行（M3HomeActivity 接线
     * recentRow.clearAll+KeyBar null 复位——T2 ①席 I-2 义务在回接面落实）。
     */
    fun clearAllConfirm(ctx: Activity, onOk: () -> Unit) {
        val content = column(ctx)
        content.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_clear_confirm)))
        lateinit var dialog: AlertDialog
        val clear = textButton(ctx, ctx.getString(R.string.m3_dlg_clear_ok), primary = true) {
            dialog.dismiss()
            onOk()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_clear_title), content, clear, cancel, clear)
    }

    /**
     * 服务器操作菜单（UI-08：收口自 M3HomeActivity.showServerMenu，统一 M3Dialogs 视觉与宿主登记）：
     * 编辑 / 删除两项 + 显式取消按钮。
     */
    fun serverMenu(
        ctx: Activity,
        cfg: LanServerConfig,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val content = column(ctx)
        lateinit var dialog: AlertDialog
        val itemParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(SHARE_ITEM_GAP_DP) }
        val edit = textButton(ctx, ctx.getString(R.string.lan_menu_edit), primary = true) {
            dialog.dismiss()
            onEdit()
        }
        val delete = textButton(ctx, ctx.getString(R.string.lan_menu_delete), primary = false) {
            dialog.dismiss()
            onDelete()
        }
        content.addView(edit, itemParams)
        content.addView(delete, itemParams)
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            cfg.displayName.ifBlank { cfg.host },
            content,
            null,
            cancel,
            edit,
        )
    }

    /**
     * 删除服务器二次确认（UI-08：收口自 M3HomeActivity.confirmDeleteServer，
     * 统一 M3Dialogs 视觉、显式「取消」按钮与宿主登记）。
     */
    fun deleteServerConfirm(ctx: Activity, name: String, onOk: () -> Unit) {
        val content = column(ctx)
        content.addView(bodyText(ctx, ctx.getString(R.string.lan_delete_confirm, name)))
        lateinit var dialog: AlertDialog
        val delete = textButton(ctx, ctx.getString(R.string.lan_menu_delete), primary = true) {
            dialog.dismiss()
            onOk()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.lan_delete_title), content, delete, cancel, cancel)
    }

    /**
     * 添加/预填服务器对话框（AddServerDialog 现状字段集与校验零变更的简化平移，字段集
     * 见类 KDoc）：[prefill]!=null → SMB 预填形态（host/port 预填——M2 Prefill IP 形态，
     * 仅差凭据/共享名）；[onOk]=保存成功回调（cfg 已落库，调用侧刷新行区）；
     * [store]=复用单实例（T3 ①席 I-2，勿第三处构造）。
     */
    fun addServer(ctx: Activity, prefill: String?, store: ServerStore, onOk: (LanServerConfig) -> Unit) {
        val protocols = M3DialogModel.Protocol.entries
        var typeIndex = 0 // 首型=SMB（M2 restorePrefill else 分支同型；预填亦 SMB）
        lateinit var dialog: AlertDialog // 保存/取消按钮闭包消费（点击只发生在 show 之后）

        val content = column(ctx)

        // 类型行（◀▶ 轮播：左右键切换；OK 无操作——M2 formRow 同构；左右键消费在
        // applyType 定义后挂接——Kotlin 局部函数先声明后引用）
        val typeValue = TextView(ctx, null, 0, R.style.M3Text_BodyM).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（设置行值）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val typeRow = content.formRow(ctx, ctx.getString(R.string.m3_dlg_field_type), typeValue).apply {
            id = View.generateViewId()
        }

        // 主机（RTSP=rtsp:// 完整地址——hint 随类型切换）/ 端口 / 用户名 / 密码（RTSP 三行隐藏）
        val hostEdit = content.formEditor(
            ctx, ctx.getString(R.string.m3_dlg_field_host), ctx.getString(R.string.m3_dlg_hint_host), numeric = false,
        ).apply { id = View.generateViewId() }
        val portEdit = content.formEditor(
            ctx, ctx.getString(R.string.m3_dlg_field_port), ctx.getString(R.string.m3_dlg_hint_port), numeric = true,
        ).apply { id = View.generateViewId() }
        val portRow = portEdit.parent as LinearLayout
        val userEdit = content.formEditor(
            ctx, ctx.getString(R.string.m3_dlg_field_username), ctx.getString(R.string.m3_dlg_hint_username), numeric = false,
        )
        val userRow = userEdit.parent as LinearLayout
        val passEdit = content.formEditor(
            ctx, ctx.getString(R.string.m3_dlg_field_password), ctx.getString(R.string.m3_dlg_hint_password), numeric = false,
        )
        passEdit.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val passRow = passEdit.parent as LinearLayout
        // 共享名/路径行（W2 出口 E2E P5a 补回——M2 字段集平移缺口：本版曾砍除致真实
        // 盒子不可用。M1 AddServerDialog :239 同构单输入框，存储按协议分流：
        // SMB/NFS→cfg.share、WebDAV/FTP/SFTP→cfg.rootPath（M1 :832 映射表）；RTSP
        // 单字段形态整行隐藏（M1 noFields 同口径）。此前 share 恒空=只能走枚举共享
        // 列表兜底，真实盒子（强制 share 名）guest 枚举被拒 0 items 实证。）
        val shareEdit = content.formEditor(
            ctx, ctx.getString(R.string.m3_dlg_field_share), ctx.getString(R.string.m3_dlg_hint_share), numeric = false,
        )
        val shareRow = shareEdit.parent as LinearLayout

        // 校验错误显红（M2 resultText RESULT_FAIL 同位——host 空白/RTSP 前缀两闸）
        val errorHint = TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_error))
            visibility = View.GONE
        }
        content.addView(errorHint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(HINT_GAP_DP) })

        fun hideError() {
            errorHint.visibility = View.GONE
        }

        /** 类型切换联动（M2 applyType 平移）：值文本/行可见性/hint/端口预填表/错误重置。 */
        fun applyType(fromUser: Boolean) {
            val proto = protocols[typeIndex]
            typeValue.text = "◀ ${proto.name} ▶"
            val single = M3DialogModel.isSingleField(proto)
            val visibility = if (single) View.GONE else View.VISIBLE
            portRow.visibility = visibility
            userRow.visibility = visibility
            passRow.visibility = visibility
            shareRow.visibility = visibility
            hostEdit.hint = ctx.getString(
                if (single) R.string.m3_dlg_hint_rtsp else R.string.m3_dlg_hint_host,
            )
            portEdit.hint = if (single) "" else M3DialogModel.defaultPort(proto).toString()
            shareEdit.hint = ctx.getString(
                if (proto == M3DialogModel.Protocol.SMB) R.string.lan_hint_share_smb else R.string.m3_dlg_hint_share,
            )
            if (fromUser) {
                // 端口预填表（M2 现状：类型切换回默认表；RTSP 无字段清空）
                portEdit.setText(if (single) "" else M3DialogModel.defaultPort(proto).toString())
            }
            hideError()
        }

        typeRow.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    typeIndex = (typeIndex + protocols.size - 1) % protocols.size
                    applyType(fromUser = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    typeIndex = (typeIndex + 1) % protocols.size
                    applyType(fromUser = true)
                    true
                }
                else -> false
            }
        }

        /** 保存（现状 buildConfig+applyCredentials 新增态平移；M3DialogModel 口径钉面）。 */
        fun saveAction() {
            val proto = protocols[typeIndex]
            val host = hostEdit.text.toString().trim()
            if (!M3DialogModel.validateHost(host, proto)) {
                errorHint.setText(
                    when {
                        proto == M3DialogModel.Protocol.RTSP -> R.string.m3_dlg_err_rtsp_url
                        host.isEmpty() -> R.string.m3_dlg_err_host_blank
                        else -> R.string.m3_dlg_err_host_invalid
                    },
                )
                errorHint.visibility = View.VISIBLE
                errorHint.post { (content.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) }
                return
            }
            val port = if (M3DialogModel.isSingleField(proto)) {
                0 // RTSP 端口含在 rtsp:// URL 内（现状同口径）
            } else {
                M3DialogModel.resolvePort(portEdit.text.toString(), proto)
            }
            val cfg = LanServerConfig(
                id = "srv-" + UUID.randomUUID(),
                protocol = LanProtocol.valueOf(proto.name),
                host = host,
                port = port,
                share = if (proto == M3DialogModel.Protocol.SMB ||
                    proto == M3DialogModel.Protocol.NFS
                ) shareEdit.text.toString().trim() else "",
                rootPath = if (proto == M3DialogModel.Protocol.WEBDAV ||
                    proto == M3DialogModel.Protocol.FTP ||
                    proto == M3DialogModel.Protocol.SFTP
                ) shareEdit.text.toString().trim().trimStart('/') else "",
                displayName = host, // 无名称行——M2 ifBlank{host} 兜底语义恒取 host
            )
            try {
                store.upsert(cfg) // rootPath 安全校验在 store 侧（前导 / 已剥离，仍拒绝 .. 等非法相对路径）
                store.setCredentials(cfg.id, userEdit.text.toString(), passEdit.text.toString())
            } catch (e: IllegalArgumentException) {
                errorHint.setText(R.string.m3_dlg_err_server_error)
                errorHint.visibility = View.VISIBLE
                errorHint.post { (content.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) }
                return
            }
            dialog.dismiss()
            onOk(cfg)
        }

        val save = textButton(ctx, ctx.getString(R.string.m3_dlg_save), primary = true) { saveAction() }.apply {
            id = View.generateViewId()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        // 显式链接首行与主机行焦点（避免外置底栏后方向键从类型行跨滚动区直跳保存钮）
        typeRow.nextFocusDownId = hostEdit.id
        hostEdit.nextFocusUpId = typeRow.id

        // SMB 预填（M2 restorePrefill prefill 分支平移：host/port 预填、名称恒 host——本表单无名称行）
        if (prefill != null) {
            hostEdit.setText(prefill)
            portEdit.setText(M3DialogModel.defaultPort(M3DialogModel.Protocol.SMB).toString())
        }
        applyType(fromUser = false)

        // UI-03：标题与底栏操作钮固定，表单主体走限高滚动容器（1080p/720p 下保存/取消恒可见）
        content.setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_add_title), scroll, save, cancel, typeRow)
    }

    /**
     * 直播源添加/编辑表单（A2.2，spec §3.1/§3.2）：程序化多字段 AlertDialog（沿 [addServer]
     * 的 EditText/DPAD 上下拦截/滚动列/焦点链模式）。
     *
     * 字段：名称（必填 ≤40）、订阅地址（必填 http/https 严格 host 非 loopback）、EPG（可选
     * http/https）、高级折叠（User-Agent / Referer，各 ≤512、无 CR/LF/控制字符）。
     *
     * 预览/保存语义（onPreview vs onOk，两步预览→确认保存）：
     * - 本地校验失败 → 中文错误显红，不调用导入回调、不保存；
     * - 校验通过 → 调 [onPreview]（A2.3 注入拉取/解析/预览，后台线程可回调 [LivePreviewResult]）；
     *   失败 → 显示中文人话原因，不保存，可再次尝试；成功 → 显示「解析到 N 个频道 · M 个分组」
     *   且不自动关闭，主按钮切为「保存」；用户再次确认（输入未改）才调用 [onOk] 保存，
     *   不重调 [onPreview]（源已构造：trim/空可选归一 null；编辑保留 id 与既有缓存记忆字段）。
     *   成功预览后修改名称/地址/UA/Referer 会使预览失效、隐藏预览行并恢复「解析预览」按钮。
     * - `x-tvg-url`/`url-tvg` 预填：仅当 EPG 输入框为空且预览建议含合法 URL 时，把第一条
     *   填进 EPG 输入框并显示「使用订阅源自带节目单地址」；用户编辑/清空 EPG 即隐藏该提示
     *   （仅预填值仍匹配时可见）。确认保存（清空则 `epgUrl=null`）；A2 不发起任何 EPG 请求。
     * - 回调可能来自后台线程：统一切主线程更新 UI；对话框已关闭/输入已变更则丢弃过期结果。
     */
    fun liveSourceForm(
        ctx: Activity,
        initial: LiveSource?,
        onPreview: (M3DialogModel.LiveFormInput, (M3DialogModel.LivePreviewResult) -> Unit) -> Unit,
        onOk: (LiveSource) -> Unit,
    ) {
        val content = column(ctx)
        val nameEdit = content.formEditor(
            ctx,
            ctx.getString(R.string.m3_live_form_field_name),
            ctx.getString(R.string.m3_live_form_hint_name),
            numeric = false,
        ).apply { id = View.generateViewId() }
        val urlEdit = content.formEditor(
            ctx,
            ctx.getString(R.string.m3_live_form_field_url),
            ctx.getString(R.string.m3_live_form_hint_url),
            numeric = false,
        ).apply { id = View.generateViewId() }
        // A4 P2-2：显式链接首行与地址行焦点，防方向键跨滚动区直跳底栏按钮
        nameEdit.nextFocusDownId = urlEdit.id
        urlEdit.nextFocusUpId = nameEdit.id
        val epgEdit = content.formEditor(
            ctx,
            ctx.getString(R.string.m3_live_form_field_epg),
            ctx.getString(R.string.m3_live_form_hint_epg),
            numeric = false,
        )
        val epgPrefillHint = TextView(ctx, null, 0, R.style.M3Text_Caption).apply {
            setText(R.string.m3_live_form_epg_prefilled)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_accent))
            visibility = View.GONE
        }
        content.addView(epgPrefillHint, contentParams(ctx, HINT_GAP_DP))

        // A4 P2-2：预览状态与校验错误固定在滚动区外、底栏按钮上方，720p@320 下不被滚动遮挡
        val pinnedStatus = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val previewingText = TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            setText(R.string.m3_live_form_previewing)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_secondary))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        pinnedStatus.addView(previewingText, contentParams(ctx, HINT_GAP_DP))
        val previewText = TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        pinnedStatus.addView(previewText, contentParams(ctx, HINT_GAP_DP))
        // 校验/导入失败显红（addServer errorHint 同款同位）
        val errorHint = TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_error))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        pinnedStatus.addView(errorHint, contentParams(ctx, HINT_GAP_DP))

        // 高级折叠：初始折叠；编辑已有 UA/Referer 的源时展开保证可达。
        val advancedContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val uaEdit = advancedContainer.formEditor(
            ctx,
            ctx.getString(R.string.m3_live_form_field_ua),
            ctx.getString(R.string.m3_live_form_hint_ua),
            numeric = false,
        )
        val refererEdit = advancedContainer.formEditor(
            ctx,
            ctx.getString(R.string.m3_live_form_field_referer),
            ctx.getString(R.string.m3_live_form_hint_referer),
            numeric = false,
        )
        var advancedExpanded = initial?.let {
            !it.userAgent.isNullOrBlank() || !it.referer.isNullOrBlank()
        } ?: false
        val advancedValue = rowValue(ctx)
        fun applyAdvancedState() {
            advancedContainer.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            advancedValue.text = ctx.getString(
                if (advancedExpanded) R.string.m3_live_form_advanced_hide
                else R.string.m3_live_form_advanced_show,
            )
        }
        val advancedRow = settingsRow(
            ctx,
            ctx.getString(R.string.m3_live_form_advanced_label),
            advancedValue,
        ) {
            advancedExpanded = !advancedExpanded
            applyAdvancedState()
        }
        applyAdvancedState()
        content.addView(advancedRow, contentParams(ctx, ROW_GAP_DP))
        content.addView(advancedContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        if (initial != null) {
            nameEdit.setText(initial.name)
            urlEdit.setText(initial.url)
            epgEdit.setText(initial.epgUrl.orEmpty())
            uaEdit.setText(initial.userAgent.orEmpty())
            refererEdit.setText(initial.referer.orEmpty())
        }

        lateinit var dialog: AlertDialog
        lateinit var primaryButton: TextView
        val newId = initial?.id ?: UUID.randomUUID().toString()
        val mainHandler = Handler(Looper.getMainLooper())
        var inFlight = false
        var previewToken = 0
        var lastPreview: M3DialogModel.LivePreviewResult? = null
        var lastPreviewKey: String? = null
        var prefilledEpg: String? = null

        fun readInput() = M3DialogModel.LiveFormInput(
            name = nameEdit.text.toString(),
            url = urlEdit.text.toString(),
            epgUrl = epgEdit.text.toString(),
            userAgent = uaEdit.text.toString(),
            referer = refererEdit.text.toString(),
        )

        /** 预览缓存键：表单五字段中除 EPG（预填/清空 EPG 后确认保存不重拉订阅源）外四项。 */
        fun previewKey(input: M3DialogModel.LiveFormInput): String = listOf(
            input.name.trim(),
            input.url.trim(),
            input.userAgent,
            input.referer,
        ).joinToString("\u0000")

        fun showError(message: String) {
            previewingText.visibility = View.GONE
            previewText.visibility = View.GONE
            errorHint.text = message
            errorHint.visibility = View.VISIBLE
        }

        fun commit(input: M3DialogModel.LiveFormInput) {
            val built = M3DialogModel.buildLiveSource(initial, input, newId)
            dialog.dismiss()
            onOk(built)
        }

        fun resetPreviewState() {
            lastPreview = null
            lastPreviewKey = null
            previewText.visibility = View.GONE
            primaryButton.setText(R.string.m3_live_form_preview_action)
        }

        fun saveAction() {
            if (inFlight) return
            val input = readInput()
            val error = M3DialogModel.validateLiveSourceForm(input)
            if (error != null) {
                showError(ctx.getString(liveFormErrorRes(error)))
                return
            }
            errorHint.visibility = View.GONE
            val key = previewKey(input)
            val cached = lastPreview
            if (cached != null && cached.ok && lastPreviewKey == key) {
                // 已展示成功预览（含 x-tvg-url 预填）→ 本次确认直接保存，不重调 onPreview。
                commit(input)
                return
            }
            lastPreview = null
            lastPreviewKey = null
            inFlight = true
            val token = ++previewToken
            previewingText.visibility = View.VISIBLE
            previewText.visibility = View.GONE
            primaryButton.setText(R.string.m3_live_form_preview_action)
            try {
                onPreview(input) { result ->
                    mainHandler.post {
                        if (token != previewToken || !dialog.isShowing) return@post
                        inFlight = false
                        previewingText.visibility = View.GONE
                        if (!result.ok) {
                            showError(
                                result.error?.takeIf { it.isNotBlank() }
                                    ?: ctx.getString(R.string.m3_live_form_err_preview_failed),
                            )
                            primaryButton.setText(R.string.m3_live_form_preview_action)
                            return@post
                        }
                        val current = readInput()
                        if (previewKey(current) != key) {
                            // 请求期间用户改了表单：丢弃已过期预览结果，等待用户再次解析。
                            primaryButton.setText(R.string.m3_live_form_preview_action)
                            return@post
                        }
                        previewText.text = ctx.getString(
                            R.string.m3_live_form_preview_summary,
                            result.channelCount,
                            result.groupCount,
                        )
                        errorHint.visibility = View.GONE
                        previewText.visibility = View.VISIBLE
                        val suggestion = LiveRowModel.prefillEpg(current.epgUrl, result.epgSuggestions)
                        if (suggestion != null) {
                            // x-tvg-url 预填：只填 EPG 输入框+提示，不发起请求；用户确认=保存。
                            prefilledEpg = suggestion
                            epgEdit.setText(suggestion)
                            epgEdit.setSelection(epgEdit.text.length)
                            epgPrefillHint.visibility = View.VISIBLE
                        }
                        lastPreview = result
                        lastPreviewKey = key
                        // 预览结果先可见；主按钮切「保存」，下一次确认才落库。
                        primaryButton.setText(R.string.m3_live_form_save)
                    }
                }
            } catch (_: Throwable) {
                inFlight = false
                previewingText.visibility = View.GONE
                resetPreviewState()
                showError(ctx.getString(R.string.m3_live_form_err_preview_failed))
            }
        }

        primaryButton = textButton(ctx, ctx.getString(R.string.m3_live_form_preview_action), primary = true) {
            saveAction()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        // 表单基础字段变化 → 既有成功预览失效（隐藏计数并恢复「解析预览」按钮）；EPG 不在
        // 预览缓存键内（预填/清空 EPG 后确认保存不重拉订阅源），仅控制预填提示可见性。
        val baseFieldWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val cachedKey = lastPreviewKey ?: return
                if (previewKey(readInput()) != cachedKey) resetPreviewState()
            }
        }
        nameEdit.addTextChangedListener(baseFieldWatcher)
        urlEdit.addTextChangedListener(baseFieldWatcher)
        uaEdit.addTextChangedListener(baseFieldWatcher)
        refererEdit.addTextChangedListener(baseFieldWatcher)
        epgEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val prefill = prefilledEpg
                epgPrefillHint.visibility =
                    if (prefill != null && s?.toString() == prefill) View.VISIBLE else View.GONE
            }
        })
        // UI-03：标题与底栏操作钮固定，表单主体走限高滚动容器（1080p/720p 下主操作/取消恒可见）
        content.setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val bodyContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addView(pinnedStatus, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val titleRes = if (initial == null) {
            R.string.m3_live_form_add_title
        } else {
            R.string.m3_live_form_edit_title
        }
        dialog = show(
            ctx,
            ctx.getString(titleRes),
            bodyContainer,
            primaryButton,
            cancel,
            nameEdit,
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
    }

    /** 直播源表单错误 → 中文文案资源（A2.2 表单校验文案，spec §3.2）。 */
    private fun liveFormErrorRes(error: M3DialogModel.LiveFormError): Int = when (error) {
        M3DialogModel.LiveFormError.NAME_REQUIRED -> R.string.m3_live_form_err_name_required
        M3DialogModel.LiveFormError.NAME_TOO_LONG -> R.string.m3_live_form_err_name_too_long
        M3DialogModel.LiveFormError.URL_REQUIRED -> R.string.m3_live_form_err_url_required
        M3DialogModel.LiveFormError.URL_INVALID -> R.string.m3_live_form_err_url_invalid
        M3DialogModel.LiveFormError.EPG_INVALID -> R.string.m3_live_form_err_epg_invalid
        M3DialogModel.LiveFormError.UA_INVALID -> R.string.m3_live_form_err_ua_invalid
        M3DialogModel.LiveFormError.UA_TOO_LONG -> R.string.m3_live_form_err_ua_too_long
        M3DialogModel.LiveFormError.REFERER_INVALID -> R.string.m3_live_form_err_referer_invalid
        M3DialogModel.LiveFormError.REFERER_TOO_LONG -> R.string.m3_live_form_err_referer_too_long
    }

    /**
     * 直播源操作菜单（spec §3.1/§3.2）：项列表/动作/顺序/文案单一来源=[LiveRowModel.menuItems]：
     * 刷新 / [刷新节目单（仅 showRefreshEpg=true 且源有 epgUrl 时显示，MVP-B 起）] / 编辑 /
     * 删除。A2 调用侧传 `showRefreshEpg=false`——菜单仅 刷新/编辑/删除，且不发起任何 EPG
     * 请求；B.1（MVP-B）起 Home 传 `showRefreshEpg=true`，「刷新节目单」由本函数按源
     * `epgUrl` gating 后接 [LiveSourceRepository] `refreshEpg`。回调由调用侧接仓库/删除确认。
     */
    fun liveSourceMenu(
        ctx: Activity,
        source: LiveSource,
        showRefreshEpg: Boolean,
        onRefresh: () -> Unit,
        onRefreshEpg: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val content = column(ctx)
        lateinit var dialog: AlertDialog
        var firstFocus: TextView? = null
        val itemParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(SHARE_ITEM_GAP_DP) }
        fun addItem(label: String, primary: Boolean, onClick: () -> Unit) {
            val item = textButton(ctx, label, primary) {
                dialog.dismiss()
                onClick()
            }
            content.addView(item, itemParams)
            if (firstFocus == null) firstFocus = item
        }
        val menuItems = LiveRowModel.menuItems(
            showRefreshEpg = showRefreshEpg && !source.epgUrl.isNullOrBlank(),
            texts = LiveRowModel.Texts.from(ctx),
        )
        for (menuItem in menuItems) {
            addItem(
                label = menuItem.label,
                primary = menuItem.action == LiveRowModel.MenuAction.REFRESH,
            ) {
                when (menuItem.action) {
                    LiveRowModel.MenuAction.REFRESH -> onRefresh()
                    LiveRowModel.MenuAction.REFRESH_EPG -> onRefreshEpg()
                    LiveRowModel.MenuAction.EDIT -> onEdit()
                    LiveRowModel.MenuAction.DELETE -> onDelete()
                }
            }
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            source.name.ifBlank { source.url },
            content,
            null,
            cancel,
            firstFocus ?: cancel,
        )
    }

    /** 直播源删除二次确认（spec §3.1/§3.2）：标题「删除直播源」/正文「删除“X”？」，确认=[onOk]。 */
    fun liveDeleteConfirm(ctx: Activity, name: String, onOk: () -> Unit) {
        val content = column(ctx)
        content.addView(bodyText(ctx, ctx.getString(R.string.m3_live_delete_confirm, name)))
        lateinit var dialog: AlertDialog
        val delete = textButton(ctx, ctx.getString(R.string.m3_live_menu_delete), primary = true) {
            dialog.dismiss()
            onOk()
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            ctx.getString(R.string.m3_live_delete_title),
            content,
            delete,
            cancel,
            delete,
        )
    }

    /**
     * 设置对话框（spec §4.6 设置行卡 OK 唤出；M1 MainActivity 三卡动作平移不再单独设页）：
     * 设备名（OK=改名子对话框）/开机自启（OK 切换立即生效）/重新通告（OK=byebye→alive
     * 全量重通告）+AirPlay 诊断区（[diagnostics] 占位态）+字体注明行（MiSans 协议条件 1)
     * 注明义务落地归宿=正文尾，义务⑤）。[onSaved]=落盘变更后回调（设备名/自启——调用侧
     * 刷新状态带）；重新通告不改持久状态不回调（M1 refreshStatus 等价面归 onSaved 覆盖）。
     */
    fun settings(ctx: Activity, diagnostics: SettingDiagnostics?, onSaved: () -> Unit) {
        val prefs = Prefs(ctx)
        val content = column(ctx)

        // 行 1 设备名：OK → 改名子对话框（MainActivity 改名卡动作平移；空白仅 toast 不落盘）
        val deviceValue = rowValue(ctx)
        fun refreshDeviceValue() {
            deviceValue.text = prefs.deviceName
        }
        refreshDeviceValue()
        val deviceRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_device_name), deviceValue) {
            rename(ctx, prefs.deviceName) { name ->
                if (name.isEmpty()) {
                    Toast.makeText(ctx, R.string.m3_dlg_name_blank, Toast.LENGTH_SHORT).show()
                } else {
                    prefs.deviceName = name
                    restartReceiverService(ctx) // 改名必须重启服务：SSDP 通告/desc.xml 新装配重建（M1 语义）
                    refreshDeviceValue()
                    Toast.makeText(ctx, R.string.m3_dlg_name_saved, Toast.LENGTH_SHORT).show()
                    onSaved()
                }
            }
        }
        content.addView(deviceRow)

        // 行 2 开机自启：OK 切换（立即生效——BootReceiver 每次开机读 Prefs；M1 语义）
        val autostartValue = rowValue(ctx)
        fun refreshAutostartValue() {
            autostartValue.setText(
                if (prefs.autoStart) R.string.m3_dlg_switch_on else R.string.m3_dlg_switch_off,
            )
        }
        refreshAutostartValue()
        val autostartRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_autostart), autostartValue) {
            prefs.autoStart = !prefs.autoStart
            refreshAutostartValue()
            onSaved()
        }.apply { id = View.generateViewId() }
        // A4 P2-2：显式链接首行与次行焦点，防方向键跨滚动区直跳底栏「完成」钮
        deviceRow.id = View.generateViewId()
        deviceRow.nextFocusDownId = autostartRow.id
        autostartRow.nextFocusUpId = deviceRow.id
        content.addView(autostartRow)

        // 行 3 重新通告：OK → 重启服务 byebye→alive 全量重通告+toast（MainActivity 现状）
        val rediscoverRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_rediscover), null) {
            restartReceiverService(ctx)
            Toast.makeText(ctx, R.string.m3_dlg_rediscover_toast, Toast.LENGTH_SHORT).show()
        }
        content.addView(rediscoverRow)

        // AirPlay 诊断区（AP-V5 占位态；数据源接口=[SettingDiagnostics]——W6+ 姊妹 spec §3.1 接入）
        content.addView(sectionCaption(ctx, ctx.getString(R.string.m3_dlg_diag_title)), contentParams(ctx, SECTION_GAP_DP))
        content.addView(
            bodyText(
                ctx,
                diagnostics?.airplay?.takeIf { it.isNotBlank() }
                    ?: ctx.getString(R.string.m3_dlg_diag_airplay_disabled),
            ),
            contentParams(ctx, 0),
        )

        // 行 4 缓存（W5 T5/spec §2.2——AirPlay 诊断区之后，settingsRow 构件拼装）：
        // value=打开对话框时异步统计 ThumbGraph.totalBytes 后填 MB（统计前「…」占位；
        // 统计在 thumb-cache-io 后台线程，主线程零 IO——回填只 setText）；OK→确认子
        // 对话框（诚实披露：清理范围仅缩略图缓存+journal 兜底披露），确认→后台 clear
        // →value 刷新「0 B」+toast「已释放 XX MB」。**诚实披露**：不触 Room 续播进度/
        // Prefs 服务器配置/filesDir——文案键 m3_dlg_cache_confirm 明示，禁「清理全部」措辞。
        val cacheValue = rowValue(ctx)
        cacheValue.text = ctx.getString(R.string.m3_dlg_set_cache_pending)
        var cacheOpInFlight = false // 确认流防双击（统计往返期间再按 OK 零动作）
        val cacheRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_cache), cacheValue) {
            if (cacheOpInFlight) return@settingsRow
            cacheOpInFlight = true
            ThumbGraph.statTotalBytesAsync(ctx) { bytes ->
                cacheClearConfirm(ctx, cacheValue, bytes)
                cacheOpInFlight = false
            }
        }
        content.addView(cacheRow)
        ThumbGraph.statTotalBytesAsync(ctx) { bytes ->
            cacheValue.text = M3DialogModel.formatCacheBytes(bytes)
        }

        // 解码包行（M11 合规外置解码包，用户自行安装独立 APK io.easebeam.codec）：
        // 展示安装与 TOFU 签名信任状态；不内嵌任何 GPL/LGPL 二进制在主线 APK 中。
        val codecValue = rowValue(ctx)
        fun refreshCodecPackValue() {
            val info = CodecPack.info(ctx)
            codecValue.text = if (info == null) {
                ctx.getString(R.string.m3_dlg_codec_pack_missing)
            } else {
                when (CodecPack.trustState(info.signingSha256, prefs.codecPackTrustedSha256)) {
                    CodecPack.TrustState.TRUSTED ->
                        ctx.getString(R.string.m3_dlg_codec_pack_installed, info.versionName, info.abi)
                    CodecPack.TrustState.TRUSTED_MISMATCH ->
                        ctx.getString(R.string.m3_dlg_codec_pack_mismatch, info.versionName)
                    CodecPack.TrustState.UNTRUSTED_FIRST_USE ->
                        ctx.getString(R.string.m3_dlg_codec_pack_untrusted, info.versionName, info.abi)
                }
            }
        }
        refreshCodecPackValue()
        val codecRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_codec_pack), codecValue) {
            refreshCodecPackValue()
            codecPackDialog(ctx) { refreshCodecPackValue() }
        }
        content.addView(codecRow)

        // 手机遥控与配对行
        val companionValue = rowValue(ctx)
        fun refreshCompanionValue() {
            val st = CompanionBridge.store
            companionValue.text = if (st == null || !st.enabled) {
                ctx.getString(R.string.m3_dlg_companion_off)
            } else {
                ctx.getString(R.string.m3_dlg_companion_on, st.list().size)
            }
        }
        refreshCompanionValue()
        val companionRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_set_companion), companionValue) {
            companionSettingsDialog(ctx) { refreshCompanionValue() }
        }
        content.addView(companionRow)

        // 开源许可行（M11 G6 合规交付物：第三方组件与许可见 THIRD_PARTY_NOTICES）
        val licenseRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_license), null) {
            licenseDialog(ctx)
        }
        content.addView(licenseRow)

        val exportLogRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_export_log), null) {
            exportLogDialog(ctx)
        }
        content.addView(exportLogRow)

        val versionName = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.1.1"
        }.getOrDefault("1.1.1")
        val aboutRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_about), rowValue(ctx).apply {
            text = "v$versionName"
        }) {
            aboutDialog(ctx, versionName)
        }
        content.addView(aboutRow)

        // 字体注明行（MiSans 协议条件 1)「You shall specifically indicate in the Software
        // that You are using MiSans fonts」——正文尾，义务⑤落地归宿；W4 出口核对+截图取证）
        content.addView(fontNotice(ctx), contentParams(ctx, NOTICE_GAP_DP))

        lateinit var dialog: AlertDialog
        val done = textButton(ctx, ctx.getString(R.string.m3_dlg_done), primary = true) {
            dialog.dismiss()
        }
        // UI-03：标题与底栏「完成」钮固定，设置行列表走限高滚动容器（720p/1080p 均不裁切底栏）
        content.setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_settings_title), scroll, done, null, deviceRow)
    }

    /** 手机遥控与配对管理子对话框。 */
    private fun companionSettingsDialog(ctx: Activity, onChanged: () -> Unit) {
        val prefs = Prefs(ctx)
        val st = CompanionBridge.store ?: CompanionBridge.init(ctx, prefs).let { CompanionBridge.store }
        val content = column(ctx)
        val ip = CastBus.lanIp
        val port = CastBus.httpPort
        val addrText = if (!ip.isNullOrEmpty() && port > 0) {
            ctx.getString(R.string.m3_dlg_companion_addr, "$ip:$port")
        } else {
            ctx.getString(R.string.m3_dlg_companion_addr_idle)
        }
        content.addView(bodyText(ctx, addrText))

        lateinit var dialog: AlertDialog
        val toggleValue = rowValue(ctx)
        fun refreshToggle() {
            val on = st?.enabled ?: true
            toggleValue.setText(if (on) R.string.m3_dlg_switch_on else R.string.m3_dlg_switch_off)
        }
        refreshToggle()
        val toggleRow = settingsRow(ctx, ctx.getString(R.string.m3_dlg_companion_toggle), toggleValue) {
            if (st != null) {
                st.enabled = !st.enabled
                CompanionBridge.refreshMdns(prefs)
                refreshToggle()
                onChanged()
            }
        }
        content.addView(toggleRow)

        val devicesContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun rebuildDevices() {
            devicesContainer.removeAllViews()
            val list = st?.list().orEmpty()
            devicesContainer.addView(
                sectionCaption(ctx, ctx.getString(R.string.m3_dlg_companion_devices, list.size)),
                contentParams(ctx, SECTION_GAP_DP),
            )
            if (list.isEmpty()) {
                devicesContainer.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_companion_empty)))
            } else {
                for (dev in list) {
                    val rm = rowValue(ctx).apply { text = ctx.getString(R.string.m3_dlg_companion_remove) }
                    devicesContainer.addView(
                        settingsRow(ctx, dev.deviceName, rm) {
                            st?.remove(dev.deviceId)
                            rebuildDevices()
                            onChanged()
                        },
                    )
                }
            }
        }
        rebuildDevices()
        content.addView(devicesContainer)

        val done = textButton(ctx, ctx.getString(R.string.m3_dlg_done), primary = true) { dialog.dismiss() }
        val clearBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_companion_clear), primary = false) {
            st?.clear()
            rebuildDevices()
            onChanged()
            Toast.makeText(ctx, R.string.m3_dlg_companion_cleared, Toast.LENGTH_SHORT).show()
        }
        content.setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_companion_title), scroll, done, clearBtn, toggleRow)
    }

    /** 手机请求配对时 TV 端弹出的 6 位 PIN 确认框。 */
    fun companionPairing(
        ctx: Activity,
        state: CompanionPairingManager.PairingUiState,
    ): AlertDialog {
        val spacedPin = state.pin.toCharArray().joinToString(" ")
        val content = column(ctx)
        content.addView(
            bodyText(
                ctx,
                ctx.getString(R.string.m3_dlg_companion_pair_body, state.deviceName, spacedPin),
            ),
        )
        lateinit var dialog: AlertDialog
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_companion_pair_cancel), primary = true) {
            CompanionBridge.pairing?.cancel(state.pairId)
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            ctx.getString(R.string.m3_dlg_companion_pair_title),
            content,
            cancel,
            null,
            cancel,
            onDismiss = { CompanionBridge.pairing?.cancel(state.pairId) },
        )
        return dialog
    }

    /**
     * 解码包状态/TOFU 签名确认子对话框（M11 + B-04）：解码包是用户自行安装的独立 APK
     * （io.easebeam.codec）。不硬编码开发者签名，用户核对 SHA-256 后显式信任/重置/卸载
     * （保留 100% LGPL 动态链接可替换性）。
     */
    private fun codecPackDialog(ctx: Activity, onChanged: () -> Unit) {
        val prefs = Prefs(ctx)
        val info = CodecPack.info(ctx)
        val content = column(ctx)
        lateinit var dialog: AlertDialog
        val close = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = true) {
            dialog.dismiss()
        }
        if (info == null) {
            content.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_codec_pack_hint_missing)))
            dialog = show(ctx, ctx.getString(R.string.m3_dlg_codec_pack_title), content, close, null, close)
            return
        }
        val installedSha = info.signingSha256
        val trustedSha = prefs.codecPackTrustedSha256
        val trustState = CodecPack.trustState(installedSha, trustedSha)
        val installedDisplay = CodecPack.formatFingerprint(installedSha)
        val trustedDisplay = CodecPack.formatFingerprint(trustedSha)
        val hintText = when (trustState) {
            CodecPack.TrustState.TRUSTED ->
                ctx.getString(R.string.m3_dlg_codec_pack_hint_installed, info.versionName, info.abi, installedDisplay)
            CodecPack.TrustState.UNTRUSTED_FIRST_USE ->
                ctx.getString(R.string.m3_dlg_codec_pack_hint_untrusted, info.versionName, info.abi, installedDisplay)
            CodecPack.TrustState.TRUSTED_MISMATCH ->
                ctx.getString(
                    R.string.m3_dlg_codec_pack_hint_mismatch,
                    info.versionName, info.abi, installedDisplay, trustedDisplay,
                )
        }
        content.addView(bodyText(ctx, hintText))

        fun openUninstall() {
            dialog.dismiss()
            val pkgUri = Uri.parse("package:${CodecPack.PACKAGE}")
            val ok = runCatching {
                ctx.startActivity(Intent("android.intent.action.UNINSTALL_PACKAGE").setData(pkgUri))
            }.isSuccess
            if (!ok) {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(pkgUri),
                    )
                }.onFailure {
                    Toast.makeText(ctx, R.string.m3_dlg_codec_pack_uninstall_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }

        val itemParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(SHARE_ITEM_GAP_DP) }

        val uninstallBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_uninstall), primary = false) {
            openUninstall()
        }
        val resetTrustBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_reset_trust), primary = false) {
            prefs.codecPackTrustedSha256 = null
            CodecPackSession.invalidateCache()
            Toast.makeText(ctx, R.string.m3_dlg_codec_pack_trust_reset_toast, Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            onChanged()
        }

        when (trustState) {
            CodecPack.TrustState.TRUSTED -> {
                content.addView(resetTrustBtn, itemParams)
                dialog = show(ctx, ctx.getString(R.string.m3_dlg_codec_pack_title), content, close, uninstallBtn, close)
            }
            CodecPack.TrustState.UNTRUSTED_FIRST_USE -> {
                content.addView(uninstallBtn, itemParams)
                val trustBtn = if (!installedSha.isNullOrBlank()) {
                    textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_trust), primary = true) {
                        prefs.codecPackTrustedSha256 = installedSha
                        CodecPackSession.invalidateCache()
                        Toast.makeText(ctx, R.string.m3_dlg_codec_pack_trusted_toast, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                        onChanged()
                    }
                } else {
                    null
                }
                val cancelBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = false) {
                    dialog.dismiss()
                }
                dialog = show(ctx, ctx.getString(R.string.m3_dlg_codec_pack_title), content, trustBtn, cancelBtn, cancelBtn)
            }
            CodecPack.TrustState.TRUSTED_MISMATCH -> {
                content.addView(resetTrustBtn, itemParams)
                content.addView(uninstallBtn, itemParams)
                val trustNewBtn = if (!installedSha.isNullOrBlank()) {
                    textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_trust_new), primary = true) {
                        prefs.codecPackTrustedSha256 = installedSha
                        CodecPackSession.invalidateCache()
                        Toast.makeText(ctx, R.string.m3_dlg_codec_pack_trusted_toast, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                        onChanged()
                    }
                } else {
                    null
                }
                val cancelBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = false) {
                    dialog.dismiss()
                }
                dialog = show(ctx, ctx.getString(R.string.m3_dlg_codec_pack_title), content, trustNewBtn, cancelBtn, cancelBtn)
            }
        }
    }

    /** 开源许可声明子对话框（M11 G6）：展示 assets/licenses/THIRD_PARTY_NOTICES.txt。 */
    private fun licenseDialog(ctx: Activity) {
        val text = runCatching {
            ctx.assets.open("licenses/THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }
        }.getOrElse { ctx.getString(R.string.m3_dlg_license_load_failed) }
        val body = bodyText(ctx, text).apply {
            setLineSpacing(0f, 1.12f)
            setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        }
        val scroll = ScrollView(ctx).apply {
            isFocusable = true
            addView(body)
        }
        // T2 spec §3.2.2 直除点修正：滚动区高=固定 520dp 上限+屏幕防溢出余量
        // （licenseScrollHeightPx；AlertDialog 不自动收缩固定高子 View，超屏会裁掉关闭按钮）
        val height = io.easebeam.app.ui.licenseScrollHeightPx(ctx.resources)
        // ScrollView 需要确定高度才能上下滚动阅读长声明
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        }
        lateinit var dialog: AlertDialog
        val close = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = true) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_license_title), container, close, null, scroll)
    }

    /** 关于对话框：展示版本、作者信息、GitHub 主页与版本更新记录（只记录新增功能，修复统称「修复了一些问题」）。 */
    private fun aboutDialog(ctx: Activity, versionName: String) {
        val content = column(ctx).apply {
            setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        }
        content.addView(bodyText(ctx, ctx.getString(R.string.m3_dlg_about_version, versionName)))
        content.addView(
            bodyText(ctx, ctx.getString(R.string.m3_dlg_about_author)),
            contentParams(ctx, NOTICE_GAP_DP),
        )
        content.addView(
            bodyText(ctx, ctx.getString(R.string.m3_dlg_about_homepage)),
            contentParams(ctx, NOTICE_GAP_DP),
        )
        content.addView(
            TextView(ctx, null, 0, R.style.M3Text_BodyM).apply {
                text = ctx.getString(R.string.m3_dlg_about_changelog_title)
                setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            },
            contentParams(ctx, NOTICE_GAP_DP * 2),
        )
        content.addView(
            bodyText(ctx, ctx.getString(R.string.m3_dlg_about_changelog_body)).apply {
                setLineSpacing(0f, 1.18f)
            },
            contentParams(ctx, NOTICE_GAP_DP),
        )
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            isFocusable = true
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        lateinit var dialog: AlertDialog
        val exportBtn = textButton(ctx, ctx.getString(R.string.m3_dlg_export_log), primary = false) {
            exportLogDialog(ctx)
        }
        val close = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = true) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_about_title), scroll, close, exportBtn, close)
    }

    /** 诊断日志导出对话框：本地脱敏文件 + 3 分钟自动关闭的局域网临时下载服务。 */
    private fun exportLogDialog(ctx: Activity) {
        val statusText = bodyText(ctx, ctx.getString(R.string.m3_dlg_export_log_working)).apply {
            setLineSpacing(0f, 1.18f)
            setPadding(0, 0, ctx.dp(SCROLL_CONTENT_PAD_END_DP), 0)
        }
        val scroll = MaxHeightScrollView(ctx, dialogScrollMaxHeightPx(ctx.resources)).apply {
            isFocusable = true
            addView(statusText, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        var activeServer: DiagLogExporter.TempLogServer? = null
        var dismissed = false
        lateinit var dialog: AlertDialog
        val close = textButton(ctx, ctx.getString(R.string.m3_dlg_codec_pack_close), primary = true) {
            dialog.dismiss()
        }
        dialog = show(
            ctx,
            ctx.getString(R.string.m3_dlg_export_log_title),
            scroll,
            close,
            null,
            close,
            onDismiss = {
                dismissed = true
                activeServer?.close()
                activeServer = null
            },
        )
        val mainHandler = Handler(Looper.getMainLooper())
        Thread({
            val outcome = runCatching { DiagLogExporter.export(ctx) }
            mainHandler.post {
                if (dismissed || ctx.isFinishing || ctx.isDestroyed || !dialog.isShowing) {
                    outcome.getOrNull()?.downloadServer?.close()
                    return@post
                }
                outcome.onSuccess { res ->
                    activeServer = res.downloadServer
                    val sizeLabel = M3DialogModel.formatCacheBytes(res.byteCount.toLong())
                    val body = buildString {
                        append(ctx.getString(R.string.m3_dlg_export_log_done, res.lineCount, sizeLabel, res.file.absolutePath))
                        val url = res.downloadUrl
                        if (url != null) {
                            append(ctx.getString(R.string.m3_dlg_export_log_download, url))
                        } else {
                            append(ctx.getString(R.string.m3_dlg_export_log_no_lan))
                        }
                        append(ctx.getString(R.string.m3_dlg_export_log_privacy))
                    }
                    statusText.text = body
                }.onFailure { err ->
                    statusText.text = ctx.getString(
                        R.string.m3_dlg_export_log_failed,
                        err.javaClass.simpleName,
                    )
                }
            }
        }, "easebeam-diag-export").start()
    }

    /**
     * 缓存清理确认子对话框（W5 T5/spec §2.2 诚实披露条款）：正文人话含实时 MB 数
     * （「仅缩略图」「重新抓取」关键词钉面——禁「清理全部缓存」类夸大措辞）+journal
     * 兜底披露小字「缓存损坏时会自动重建」（§2.1 兜底语义用户可见）；BACK/取消=零动作。
     * 确认→[ThumbGraph.clearCacheAsync] 后台线程 clear（删 cacheDir/thumbnails/ + 重建
     * 空缓存）→ 主线程回调刷新行 value「0 B」+toast「已释放 XX MB」（[onFreed] post
     * 主线程，UI 侧只 setText/Toast）。防双击：[cleared] 单次门——确认后置位，重复
     * OK 零动作（dialog.dismiss 后按钮不可达，双击竞态窗口内亦封死）。
     */
    private fun cacheClearConfirm(ctx: Activity, valueView: TextView, bytes: Long) {
        val content = column(ctx)
        content.addView(
            bodyText(ctx, ctx.getString(R.string.m3_dlg_cache_confirm, M3DialogModel.formatCacheBytes(bytes))),
        )
        content.addView(
            TextView(ctx, null, 0, R.style.M3Text_Caption).apply {
                text = ctx.getString(R.string.m3_dlg_cache_journal_note)
                setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_disabled))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(NOTICE_GAP_DP) },
        )
        var cleared = false
        lateinit var dialog: AlertDialog
        val ok = textButton(ctx, ctx.getString(R.string.m3_dlg_cache_ok), primary = true) {
            if (cleared) return@textButton
            cleared = true
            dialog.dismiss()
            ThumbGraph.clearCacheAsync(ctx) { freed ->
                valueView.text = M3DialogModel.formatCacheBytes(0L)
                Toast.makeText(ctx, ctx.getString(R.string.m3_dlg_cache_toast, M3DialogModel.formatCacheBytes(freed)), Toast.LENGTH_SHORT).show()
            }
        }
        val cancel = textButton(ctx, ctx.getString(R.string.m3_dlg_cancel), primary = false) {
            dialog.dismiss()
        }
        dialog = show(ctx, ctx.getString(R.string.m3_dlg_cache_title), content, ok, cancel, ok)
    }

    // ------------------------------------------------------------ §4.6 脚手架与部件

    /**
     * 对话框脚手架（§4.6 视觉单点）：窗底=m3_surface 圆角 14（[surfaceDrawable]）；标题
     * TitleS 24 Medium+正文列+文字按钮行（主左次右，weight 均分=M2 按钮行同构）；
     * [defaultFocus] 首焦点显式落位（M2 教训：AlertDialog 内 DPAD 导航——按钮/行必须
     * focusable+显式落首焦，ScrollView 不抢焦）。
     */
    private fun show(
        ctx: Activity,
        titleText: String,
        content: View,
        primary: TextView?,
        secondary: TextView?,
        defaultFocus: View?,
        onDismiss: (() -> Unit)? = null,
        softInputMode: Int? = null,
    ): AlertDialog {
        val isCompact = FormFactors.from(ctx.resources).heightClass == HeightClass.COMPACT
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val padH = ctx.dp(DIALOG_PAD_DP)
            val padTop = ctx.dp(if (isCompact) DIALOG_PAD_V_COMPACT_DP else DIALOG_PAD_DP)
            val padBottom = ctx.dp(if (isCompact) DIALOG_PAD_BOTTOM_COMPACT_DP else DIALOG_PAD_BOTTOM_DP)
            setPadding(padH, padTop, padH, padBottom)
        }
        root.addView(TextView(ctx, null, 0, R.style.M3Text_TitleS).apply { text = titleText })
        root.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(TITLE_GAP_DP) })
        if (primary != null || secondary != null) {
            val buttons = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            primary?.let {
                buttons.addView(it, buttonParams(ctx).apply {
                    if (secondary != null) marginEnd = ctx.dp(BUTTON_GAP_DP)
                })
            }
            secondary?.let { buttons.addView(it, buttonParams(ctx)) }
            root.addView(buttons, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(if (isCompact) BUTTON_ROW_GAP_COMPACT_DP else BUTTON_ROW_GAP_DP) })
        }
        val dialog = AlertDialog.Builder(ctx)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawable(surfaceDrawable(ctx))
        // M9-D3（提示面层次感/悬浮感）：scrim 40% 黑压暗底层内容+面板 8dp elevation
        // 投影浮起——TV 暗底高阴影会吃内容（调研反面教训），轻阴影+scrim 为主
        dialog.window?.setDimAmount(DIALOG_SCRIM_DIM)
        dialog.window?.setElevation(ctx.dp(DIALOG_ELEVATION_DP).toFloat())
        if (softInputMode != null) {
            dialog.window?.setSoftInputMode(softInputMode)
        }
        val host = ctx as? ModalDialogHost
        dialog.setOnDismissListener {
            CompanionWindowTracker.onDialogDismissed(dialog)
            host?.onDialogDismissed(dialog)
            onDismiss?.invoke()
        }
        if (ctx.isFinishing || ctx.isDestroyed) return dialog
        host?.onDialogShown(dialog)
        dialog.show()
        CompanionWindowTracker.onDialogShown(dialog)
        dialog.window?.setLayout(
            dialogWidthPx(ctx.resources),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        defaultFocus?.let { target ->
            target.requestFocus()
            root.post {
                if (dialog.isShowing && dialog.currentFocus == null) {
                    target.requestFocus()
                }
            }
        }
        return dialog
    }

    /** 文字按钮行单元参（weight 均分——M2 [测试连接][保存] 并排同构）。 */
    private fun buttonParams(ctx: Activity): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
    )

    /**
     * 文字按钮（spec §4.6：无实体按钮底——TV 焦点描边直接作用文字按钮；accent=主操作/
     * text_secondary=次操作）。isFocusable 强制（M2 教训：AlertDialog 按钮 DPAD 导航
     * ——验证按钮 focusable）。
     */
    private fun textButton(ctx: Activity, label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(ctx, null, 0, R.style.M3Text_BodyM).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(
                ContextCompat.getColor(ctx, if (primary) R.color.m3_accent else R.color.m3_text_secondary),
            )
            val padH = ctx.dp(BUTTON_PAD_H_DP)
            setPadding(padH, ctx.dp(BUTTON_PAD_V_DP), padH, ctx.dp(BUTTON_PAD_V_DP))
            isFocusable = true
            isClickable = true
            onFocusChangeListener = View.OnFocusChangeListener { v, has ->
                v.background = if (has) focusRing(ctx) else null
            }
            setOnClickListener { onClick() }
        }

    /** 文字按钮/设置行聚焦环（m3_focus_stroke accent 描边+圆角 6——FirstRunCard 同族）。 */
    private fun focusRing(ctx: Activity): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(ctx.px(R.dimen.m3_focus_stroke), ContextCompat.getColor(ctx, R.color.m3_accent))
        cornerRadius = ctx.dp(BUTTON_RING_RADIUS_DP).toFloat()
    }

    /** 对话框窗底（§4.6：m3_surface+圆角 14=m3_radius_dialog）。 */
    private fun surfaceDrawable(ctx: Activity): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(ctx, R.color.m3_surface))
        cornerRadius = ctx.px(R.dimen.m3_radius_dialog).toFloat()
    }

    /** 编辑框底（m3_surface_2 圆角 8——M2 editor_bg 形态换 M3 token）。 */
    private fun editorBackground(ctx: Activity): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(ctx, R.color.m3_surface_2))
        cornerRadius = ctx.dp(EDITOR_RADIUS_DP).toFloat()
    }

    /** 正文文本（BodyS2 18——spec §4.6 正文档；1.3 行距=M2 正文惯例）。 */
    private fun bodyText(ctx: Activity, text: String): TextView =
        TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            this.text = text
            setLineSpacing(0f, BODY_LINE_SPACING)
        }

    /** 设置行值文本（BodyS2 secondary）。 */
    private fun rowValue(ctx: Activity): TextView =
        TextView(ctx, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_secondary))
            maxLines = 1 // W4 折行回归——单行语义（设置行值）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

    /** 分区标（Caption tertiary——§4.5 分区标同档）。 */
    private fun sectionCaption(ctx: Activity, text: String): TextView =
        TextView(ctx, null, 0, R.style.M3Text_Caption).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_tertiary))
        }

    /** 字体注明行（Caption disabled——设置对话框正文尾，义务⑤落地归宿）。 */
    private fun fontNotice(ctx: Activity): TextView =
        TextView(ctx, null, 0, R.style.M3Text_Caption).apply {
            text = ctx.getString(R.string.m3_font_notice)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_disabled))
        }

    /** 正文列内追加间距参。 */
    private fun contentParams(ctx: Activity, topMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(topMarginDp) }

    /** 正文列（对话框内容纵向容器）。 */
    private fun column(ctx: Activity): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
    }

    /**
     * 设置行（label 左 value 右；OK=[onClick]；焦点=描边环直接作用行——§4.6 文字按钮
     * 同构几何；[value]=null 表示无值行（重新通告））。
     */
    private fun settingsRow(ctx: Activity, label: String, value: TextView?, onClick: () -> Unit): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(ROW_MIN_HEIGHT_DP)
            val padH = ctx.dp(ROW_PAD_H_DP)
            setPadding(padH, 0, padH, 0)
            isFocusable = true
            isClickable = true
            onFocusChangeListener = View.OnFocusChangeListener { v, has ->
                v.background = if (has) focusRing(ctx) else null
            }
            setOnClickListener { onClick() }
            addView(
                TextView(ctx, null, 0, R.style.M3Text_BodyM).apply {
                    text = label
                    setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                if (value != null) {
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = ctx.dp(ROW_VALUE_GAP_DP) }
                } else {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            if (value != null) {
                value.gravity = Gravity.END
                addView(value, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }

    /**
     * 标签+只读值行（类型 ◀▶ 轮播行；焦点=描边环；左右键消费在调用侧 key listener）。
     */
    private fun LinearLayout.formRow(ctx: Activity, label: String, value: TextView): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(ROW_MIN_HEIGHT_DP)
            val padH = ctx.dp(ROW_PAD_H_DP)
            setPadding(padH, ctx.dp(ROW_PAD_V_DP), padH, ctx.dp(ROW_PAD_V_DP))
            isFocusable = true
            isClickable = true
            onFocusChangeListener = View.OnFocusChangeListener { v, has ->
                v.background = if (has) focusRing(ctx) else null
            }
        }
        row.addView(
            TextView(ctx, null, 0, R.style.M3Text_BodyS).apply {
                text = label
                setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_secondary))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(value)
        addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(ROW_GAP_DP) })
        return row
    }

    /**
     * 标签+编辑器表单行（追加到接收列，返回编辑器；AddServerDialog.addEditor 平移）。
     * 返回值的 parent=本表单行容器（调用侧按行做可见性切换）。
     */
    private fun LinearLayout.formEditor(ctx: Activity, label: String, hint: String, numeric: Boolean): EditText {
        val labelView = TextView(ctx, null, 0, R.style.M3Text_BodyS).apply {
            text = label
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_secondary))
        }
        val editor = EditText(ctx).apply {
            TextViewCompat.setTextAppearance(this, R.style.M3Text_BodyM)
            setTextColor(ContextCompat.getColor(ctx, R.color.m3_text_primary))
            setHintTextColor(ContextCompat.getColor(ctx, R.color.m3_text_disabled))
            setHint(hint)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = editorBackground(ctx)
            val padH = ctx.dp(EDITOR_PAD_H_DP)
            setPadding(padH, ctx.dp(EDITOR_PAD_V_DP), padH, ctx.dp(EDITOR_PAD_V_DP))
            interceptDpadUpDown()
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(labelView)
            addView(editor, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(EDITOR_LABEL_GAP_DP) })
        }
        addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(ROW_GAP_DP) })
        return editor
    }

    /**
     * DPAD 上下键焦点跳转拦截（AddServerDialog TV 焦点纪律平移）：EditText 键入态下
     * TextView 的 movement method 会把 UP/DOWN 消费成光标移动，焦点卡死本字段——显式
     * 转 focusSearch；字符键不拦（返回 false 走默认输入）。
     */
    private fun EditText.interceptDpadUpDown() {
        setOnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP)
            ) {
                val dir = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) View.FOCUS_DOWN else View.FOCUS_UP
                v.focusSearch(dir)?.let { if (it !== v) it.requestFocus() }
                return@setOnKeyListener true
            }
            false
        }
    }

    /**
     * 重启接收服务（MainActivity.restartService 平移）：stop → 延迟 500ms → start。
     * 延迟原因：紧贴 stopService 的 start 可能取消框架排队的 destroy，旧实例 started 闸
     * 吞掉重启（设备名不生效/通告不刷新）；进程级 [restartingService] 闸防双触发竞态。
     */
    private fun restartReceiverService(ctx: Activity) {
        if (restartingService) return
        restartingService = true
        val app = ctx.applicationContext
        app.stopService(Intent(app, ReceiverService::class.java))
        Handler(Looper.getMainLooper()).postDelayed({
            restartingService = false
            ReceiverService.start(app)
        }, SERVICE_RESTART_DELAY_MS)
    }

    /** stop→start 重启间隔（MainActivity.SERVICE_RESTART_DELAY_MS 同值）。 */
    private const val SERVICE_RESTART_DELAY_MS = 500L

    /** 共享选择列表项间距（D-M10-4）。 */
    private const val SHARE_ITEM_GAP_DP = 6
    private const val DIALOG_PAD_DP = 24
    private const val DIALOG_PAD_V_COMPACT_DP = 16
    private const val DIALOG_PAD_BOTTOM_DP = 12
    private const val DIALOG_PAD_BOTTOM_COMPACT_DP = 10
    private const val TITLE_GAP_DP = 8
    private const val ROW_GAP_DP = 14
    private const val ROW_MIN_HEIGHT_DP = 48
    private const val ROW_VALUE_GAP_DP = 16
    private const val ROW_PAD_H_DP = 12
    private const val ROW_PAD_V_DP = 6
    private const val SCROLL_CONTENT_PAD_END_DP = 16
    private const val EDITOR_LABEL_GAP_DP = 4
    private const val EDITOR_PAD_H_DP = 12
    private const val EDITOR_PAD_V_DP = 8
    private const val EDITOR_RADIUS_DP = 8
    private const val HINT_GAP_DP = 10
    private const val BUTTON_ROW_GAP_DP = 18
    private const val BUTTON_ROW_GAP_COMPACT_DP = 14
    private const val BUTTON_GAP_DP = 12
    private const val BUTTON_PAD_H_DP = 14
    private const val BUTTON_PAD_V_DP = 4
    private const val BUTTON_RING_RADIUS_DP = 6
    private const val SECTION_GAP_DP = 12
    private const val NOTICE_GAP_DP = 10
    private const val BODY_LINE_SPACING = 1.3f
    // M9-D3：对话框 scrim 强度（0~1）与面板 elevation（dp）——提示面层次感裁决值
    // （internal 单点：AddServerDialog 独立 show 路径同值消费，防双点漂移——审查席 B Minor-3）
    internal const val DIALOG_SCRIM_DIM = 0.75f
    internal const val DIALOG_ELEVATION_DP = 8
}
