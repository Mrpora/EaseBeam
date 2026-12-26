package io.easebeam.app.network

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dialogScrollMaxHeightPx
import io.easebeam.app.ui.dialogWidthPx
import io.easebeam.app.ui.home.M3Dialogs
import io.easebeam.app.R
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.app.lan.FtpBrowser
import io.easebeam.app.lan.LanErrors
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.NfsBrowser
import io.easebeam.app.lan.RtspProbe
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.lan.SftpBrowser
import io.easebeam.app.lan.SftpHostKeyGate
import io.easebeam.app.lan.SftpTofu
import io.easebeam.app.lan.SftpTofuRequiredException
import io.easebeam.app.lan.SftpTofuVerdict
import io.easebeam.app.lan.SmbAuth
import io.easebeam.app.lan.SmbBrowser
import io.easebeam.app.lan.WebDavBrowser
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import java.net.URL
import java.util.UUID

/**
 * 添加/编辑服务器对话框（M2-W2 Task 10；spec §4.4 全规格）——AlertDialog+编程式单列
 * 焦点表单（无 layout XML，沿 M1 惯例）：
 *
 * - **类型 ◀▶ 轮播**（§4.4 F1）：SMB/WebDAV/DLNA/FTP/SFTP/NFS/RTSP（枚举序=轮播序），
 *   类型行上左右键切换，端口按表预填 SMB=445 / WebDAV=80(HTTPS 开=443) / FTP=21 /
 *   SFTP=22 / NFS=2049 / DLNA、RTSP 无端口字段。**NFS 端口字段=记录性保留**（T5
 *   fix r1 C-2 裁决，不禁用）：NFS 连接端口恒由服务端 portmapper 解析（nfs-client
 *   无 port 参数），cfg.port 对连接零效果——字段保留预填 2049 作运维记录/备忘
 *   （用户 NAS 侧 NFS 端口非标时的记录面），NfsBrowser 不读该值；
 * - **HTTPS 行仅 WebDAV**（F2）：开=TLS——持久化映射=`port==443 → https`（T6 端口约定，
 *   WebDavBrowser.buildUrl 判定口径），关=80；
 * - **匿名访问**：开=清空并禁用用户名/密码两字段；RTSP/DLNA 隐藏用户名/密码与匿名行、
 *   SFTP **隐藏整行开关**（无匿名语义）、NFS 保留（含义=免凭据访问 export——R2 P3-3②）；
 * - **DLNA 手动**（R2 P3-3①存储映射）：host=完整设备描述 URL、port 强制 0、share/rootPath
 *   留空，拆解在 DlnaBrowser 内完成；
 * - **RTSP**：host=完整 rtsp:// URL、端口/共享/凭据/匿名字段全隐藏；
 * - **[测试连接] 语义**（P3-15）：SMB 空 share=共享枚举探测（ux T11，回读共享数）；
 *   SMB 非空 share / WebDAV / FTP / SFTP / NFS=列根目录成功回读条目数（临时浏览器
 *   实例+LanRuntime.ioExecutor——禁默认参每实例一池；NFS 测试连接=列 export 根，W3 T5
 *   解禁；FTP 同款解禁随 T7 接线收口）；DLNA=friendlyName 回读（T10 强制输入④）；
 *   RTSP=DESCRIBE 回读 SDP 摘要
 *   「连接成功：<编码器 分辨率>」绿字（W3 T6 解禁——RtspProbe 最小客户端 OPTIONS/
 *   DESCRIBE，media3-rtsp 无独立 DESCRIBE API，自写成本已核；测试 daemon 线程直调
 *   阻塞探针）；
 * - **SFTP TOFU**（W3 T4，spec §5 F13）：测试连接经 [SftpBrowser] 的 hostKeyGate——
 *   gate 拒绝并记下待确认裁决时浏览器抛 [SftpTofuRequiredException]，本类捕获后弹
 *   TOFU 模态框（首连=指纹确认框；指纹不符=红字 #FF5D5D 强警告框，BACK=拒绝）：
 *   确认 → 指纹落库（编辑态=立即 `ServerStore.upsert` 只更新 hostKeyFingerprint 字段；
 *   新增态=暂存表单态随保存落库——未保存即关框则零信任残留，方向 fail-safe）→
 *   自动重跑测试（第二次连接存指纹一致静默放行）。拒绝/BACK → 灰字「已取消连接」，
 *   不重驱。SFTP 无 AcceptAll 路径（SftpHostKeyGate 缺省即 fail-closed）；
 * - **[保存]**（强制输入⑤）：`ServerStore.upsert`（rootPath 校验在 store 侧，IAE 捕获显红）
 *   与 `setCredentials` 均**UI 主线程串行调用**（ServerStore KDoc ①席 M-1 纪律——
 *   delete/setCredentials 的 rawRemove 锁外窗口靠 UI 单线程串行闭合）→ 回调进浏览态；
 * - **编辑模式**（§4.4 P3-19②）：cfg 预填全字段、serverId 不变；密码字段空+占位提示
 *   「••••」=不改凭据（setCredentials 不调用）；匿名开=清凭据条目；
 * - SFTP hostKeyFingerprint：编辑时原样透传，本类确认后的新指纹（表单态）优先——
 *   非恒 null（§3.1「仅 SFTP 会写值」：类型已切离 SFTP 时置 null 防跨协议残留）。
 *
 * 线程模型：表单操作全在主线程；测试连接走 daemon 线程阻塞等浏览器内部 io.submit
 * （浏览器方法绝不在 ioExecutor 池线程内调用——嵌套提交自锁，NetworkActivity 同款纪律），
 * 结果 runOnUiThread 回填（dialog 在显检查防泄漏窗口）；成功绿字/失败红字经
 * LanIoException.category→strings lan_err_* 映射（T3 8 键+W3 T2 扩 2 键，裁决 3-B）。
 */
class AddServerDialog(
    private val activity: Activity,
    private val store: ServerStore,
    /** 编辑模式（serverId 不变；null=新增）。 */
    private val editCfg: LanServerConfig? = null,
    /** SMB 发现预填（新条目：type=SMB、host/port 预填，仅差凭据/共享名）。 */
    private val prefill: Prefill? = null,
) {

    data class Prefill(val protocol: LanProtocol, val host: String, val port: Int)

    private val types: List<LanProtocol> = LanProtocol.entries
    private var typeIndex = 0
    private var https = false
    private var anonymous = false
    private val editing = editCfg != null

    private lateinit var dialog: AlertDialog

    private lateinit var typeRow: LinearLayout
    private lateinit var formScroll: ScrollView
    private lateinit var typeValue: TextView
    private lateinit var httpsRow: LinearLayout
    private lateinit var httpsValue: TextView
    private lateinit var nameEdit: EditText
    private lateinit var hostEdit: EditText
    private lateinit var portEdit: EditText
    private lateinit var portRow: LinearLayout
    private lateinit var shareEdit: EditText
    private lateinit var shareRow: LinearLayout
    private lateinit var userEdit: EditText
    private lateinit var userRow: LinearLayout
    private lateinit var passEdit: EditText
    private lateinit var passRow: LinearLayout
    private lateinit var anonRow: LinearLayout
    private lateinit var anonValue: TextView
    private lateinit var testButton: TextView
    private lateinit var saveButton: TextView
    private lateinit var resultText: TextView

    private var dialogShowing = false

    /**
     * 保存 in-flight 闸（T5 ②席 I-1，M3-W2 Task 6 回接义务——「编辑态回接时保存按钮补
     * in-flight 闸（连点双写防护）」）：保存落库链（upsert+setCredentials，UI 主线程串行）
     * 进行中再按 OK 直接早退，防连点双执行。成功路径不回落闸（对话框随即 dismiss 按钮面
     * 消失）；失败路径（校验显红未入闸/IAE 显红开闸）允许修正重试。M2 现状无闸系现状
     * 平移非缺陷（M2-W2 交付原样），本闸系 T6 回接面补装；对 NetworkActivity 既有
     * 添加/编辑路径为纯增量幂等守卫（同步链内第二击不可能达，行为零变更披露）。
     */
    private var saveInFlight = false

    /**
     * 测试连接 in-flight 闸（W3 T7 落地=T4 ①席 I-1 强制输入）：测试 daemon 在途时
     * 再按 OK 直接早退，防重入叠开第二线程互踩 resultText/TOFU 暂存态。重驱路径
     * （TOFU 确认→runTest）不受影响——闸在结果收口的 runOnUiThread 处先开。
     */
    /** 测试连接 in-flight 闸（W3 T7 落地=T4 ①席 I-1 强制输入） */
    private var testInFlight = false

    /** 单测注入钩子（ux T11）：SMB 空 share 探测时替代真实 SmbBrowser.listShares。 */
    internal var smbShareProber: ((LanServerConfig) -> List<String>)? = null

    /**
     * SFTP TOFU 确认后的待落库指纹（表单态）：确认框 OK 时写入；buildConfig 落
     * hostKeyFingerprint、重跑测试时经它让 gate 静默放行。null=无新确认（编辑透传旧值）。
     */
    private var pendingFingerprint: String? = null
    // T4 ①席 I-2：pendingFingerprint 绑定确认时的主机——主机已改则旧信任不带走（新主机重新走 TOFU）
    private var pendingFingerprintHost: String? = null

    /**
     * SFTP 连接的 TOFU gate（非阻塞形态，[SftpHostKeyGate] KDoc 接线契约）：accept 在
     * ioExecutor 线程的 transport reader 侧被调——查策略、不一致记裁决即拒（不等待）；
     * 浏览器连接失败路径读回 [pendingVerdict] 包装 [SftpTofuRequiredException]，本类在
     * 测试线程捕获后 runOnUiThread 弹模态框。@Volatile 保证跨线程可见。
     */
    private val sftpTofuGate = object : SftpHostKeyGate {

        @Volatile
        private var verdict: SftpTofuVerdict? = null

        override fun accept(cfg: LanServerConfig, fingerprint: String): Boolean {
            verdict = null
            val v = SftpTofu.evaluate(cfg.hostKeyFingerprint, fingerprint)
            if (v != null) {
                verdict = v // 拒绝+记录：连接以 HOST_KEY_NOT_VERIFIABLE 失败，结构化出口交 UI
            }
            return v == null
        }

        override fun acceptWithVerdict(
            cfg: LanServerConfig,
            fingerprint: String,
            onVerdict: (SftpTofuVerdict) -> Unit,
        ): Boolean {
            val v = SftpTofu.evaluate(cfg.hostKeyFingerprint, fingerprint)
            if (v != null) {
                onVerdict(v)
                return false
            }
            return true
        }

        override fun pendingVerdict(): SftpTofuVerdict? {
            val v = verdict
            verdict = null // 读后即清（单次连接语义）
            return v
        }
    }

    // ------------------------------------------------------------ 对外入口

    /** 构建并显示对话框；保存成功后（对话框已收起）回调 [onSaved]（主线程）。 */
    fun show(onSaved: (LanServerConfig) -> Unit) {
        dialog = AlertDialog.Builder(activity)
            .setView(buildForm(onSaved))
            .create()
        dialog.window?.setBackgroundDrawable(surfaceDrawable())
        // M9-D3（提示面层次感，审查席 A Important-1 补齐）：与 M3Dialogs.show 同裁决值——
        // 本对话框走独立 show 路径，scrim/投影须在此单点补齐
        dialog.window?.setDimAmount(M3Dialogs.DIALOG_SCRIM_DIM)
        dialog.window?.setElevation(dp(M3Dialogs.DIALOG_ELEVATION_DP).toFloat())
        val host = activity as? M3Dialogs.ModalDialogHost
        dialog.setOnDismissListener {
            dialogShowing = false
            CompanionWindowTracker.onDialogDismissed(dialog)
            host?.onDialogDismissed(dialog)
        }
        if (activity.isFinishing || activity.isDestroyed) return
        host?.onDialogShown(dialog)
        dialog.show()
        CompanionWindowTracker.onDialogShown(dialog)
        dialog.window?.setLayout(
            dialogWidthPx(activity.resources),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialogShowing = true
        restorePrefill()
        applyType(fromUser = false)
        typeRow.requestFocus() // 首焦点=类型行（◀▶ 轮播可直接左右切换，§4.4）
        // 布局后二次兜底：防 AlertDialog 首帧 traversal 或外置底栏抢走首焦点
        typeRow.post {
            if (dialogShowing && dialog.isShowing &&
                (dialog.currentFocus == null || dialog.currentFocus === testButton)
            ) {
                typeRow.requestFocus()
            }
        }
    }

    // ------------------------------------------------------------ 表单构建

    private fun buildForm(onSaved: (LanServerConfig) -> Unit): View {
        val isCompact = FormFactors.from(activity.resources).heightClass == HeightClass.COMPACT
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(DIALOG_PAD_H_DP)
            val padTop = dp(if (isCompact) DIALOG_PAD_V_COMPACT_DP else DIALOG_PAD_H_DP)
            val padBottom = dp(if (isCompact) DIALOG_PAD_BOTTOM_COMPACT_DP else DIALOG_PAD_BOTTOM_DP)
            setPadding(padH, padTop, padH, padBottom)
        }
        root.addView(TextView(activity, null, 0, R.style.M3Text_TitleS).apply {
            text = activity.getString(
                if (editing) R.string.lan_dialog_title_edit else R.string.lan_dialog_title_add,
            )
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
        })

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(SCROLL_CONTENT_PAD_END_DP), 0)
        }

        // 类型行（◀▶ 轮播：左右键切换；OK 无操作）
        typeValue = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（legacy 面最小干预，不 ellipsize）
        }
        typeRow = formRow(activity.getString(R.string.lan_field_type), typeValue, focusable = true).apply {
            id = View.generateViewId()
        }
        typeRow.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    shiftType(-1); true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    shiftType(1); true
                }
                else -> false
            }
        }
        column.addView(typeRow)

        // HTTPS 行（仅 WebDAV；OK 切换，开→端口预填 443）
        httpsValue = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（legacy 面最小干预，不 ellipsize）
        }
        httpsRow = formRow(activity.getString(R.string.lan_field_https), httpsValue, focusable = true)
        httpsRow.setOnClickListener { toggleHttps() }
        column.addView(httpsRow)

        // 名称（默认取主机名，可改——§4.4 尾行）
        nameEdit = column.addEditor(activity.getString(R.string.lan_field_name), R.string.lan_hint_name, numeric = false)

        // 主机（DLNA=描述 URL / RTSP=rtsp:// 完整地址——hint 随类型切换）
        hostEdit = column.addEditor(activity.getString(R.string.lan_field_host), R.string.lan_hint_host, numeric = false)
        httpsRow.id = View.generateViewId()
        nameEdit.id = View.generateViewId()
        httpsRow.nextFocusUpId = typeRow.id
        httpsRow.nextFocusDownId = nameEdit.id
        hostEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val current = s?.toString()?.trim()
                if (pendingFingerprintHost != null && current != pendingFingerprintHost) {
                    pendingFingerprint = null
                    pendingFingerprintHost = null
                }
            }
        })

        // 端口（DLNA/RTSP 隐藏）
        portEdit = column.addEditor(activity.getString(R.string.lan_field_port), R.string.lan_hint_port, numeric = true)
        portRow = portEdit.parent as LinearLayout

        // 共享/路径（SMB=共享名、WebDAV=根路径、NFS=export、FTP/SFTP=初始目录，可留空=根；DLNA/RTSP 隐藏）
        shareEdit = column.addEditor(activity.getString(R.string.lan_field_share), R.string.lan_hint_share, numeric = false)
        shareRow = shareEdit.parent as LinearLayout

        // 用户名 / 密码（掩码；RTSP/DLNA 隐藏；编辑态密码留空=不改凭据——hint 在 restorePrefill 切换）
        userEdit = column.addEditor(activity.getString(R.string.lan_field_username), R.string.lan_hint_username, numeric = false)
        userRow = userEdit.parent as LinearLayout
        passEdit = column.addEditor(activity.getString(R.string.lan_field_password), R.string.lan_hint_password_new, numeric = false)
        passEdit.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        passRow = passEdit.parent as LinearLayout

        // 匿名访问行（RTSP/DLNA 隐藏用户名/密码+此行；SFTP 隐藏整行开关——无匿名语义）
        anonValue = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（legacy 面最小干预，不 ellipsize）
        }
        anonRow = formRow(activity.getString(R.string.lan_field_anonymous), anonValue, focusable = true)
        anonRow.setOnClickListener { toggleAnonymous() }
        column.addView(anonRow)

        formScroll = M3Dialogs.MaxHeightScrollView(activity, dialogScrollMaxHeightPx(activity.resources)).apply {
            addView(
                column,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        root.addView(formScroll, rowParams(topMarginDp = 8))

        // 测试结果区（固定在滚动区与底栏之间，任何高度下错误/成功提示均立即可见）
        resultText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(0f, 1.3f)
            visibility = View.GONE
        }
        root.addView(resultText, rowParams(topMarginDp = 10))

        // [测试连接] [保存] 固定底栏（M3 文字按钮 + accent 焦点环）
        testButton = actionButton(activity.getString(R.string.lan_btn_test), primary = false) { runTest() }
        saveButton = actionButton(activity.getString(R.string.lan_btn_save), primary = true) { onSave(onSaved) }
        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(
                testButton,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(12) },
            )
            addView(saveButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(buttons, rowParams(topMarginDp = if (isCompact) 12 else 16))
        return root
    }

    /** 标签+编辑器表单行（追加到接收列，返回编辑器）。 */
    private fun LinearLayout.addEditor(label: String, hintRes: Int, numeric: Boolean): EditText {
        val labelView = TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_secondary))
        }
        val editor = EditText(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            setHintTextColor(ContextCompat.getColor(activity, R.color.m3_text_disabled))
            setHint(hintRes)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = editorBackground(focused = false)
            val padH = dp(12)
            setPadding(padH, dp(8), padH, dp(8))
            setOnFocusChangeListener { v, hasFocus ->
                v.background = editorBackground(hasFocus)
            }
            // TV 焦点纪律（T10 fix r1 走查实证）：EditText 一经键入（Editor 激活），
            // TextView 的 movement method 会把 DPAD DOWN/UP 当光标移动**消费掉**，
            // 焦点从此卡死本字段（输入法开合均不解）。显式拦截 DOWN/UP 做焦点跳转；
            // 字符键不拦（返回 false 走默认输入）。GONE 行由 focusSearch 自动跳过。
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
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(labelView)
            addView(editor, rowParams(topMarginDp = 4))
        }
        addView(row, rowParams(topMarginDp = 12))
        return editor
    }

    /** 标签+只读值行（类型/HTTPS/匿名）。 */
    private fun formRow(label: String, value: TextView, focusable: Boolean): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            val padH = dp(12)
            setPadding(padH, dp(4), padH, dp(4))
            background = toggleBackground(focused = false)
            if (focusable) {
                isFocusable = true
                isClickable = true
                setOnFocusChangeListener { v, hasFocus -> v.background = toggleBackground(hasFocus) }
            }
            addView(
                TextView(activity).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(ContextCompat.getColor(activity, R.color.m3_text_secondary))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(value)
        }

    /** M3 文字动作按钮（无实体底色，焦点显示 accent 描边环——对齐 M3Dialogs）。 */
    private fun actionButton(
        label: String,
        primary: Boolean = false,
        padH: Int = dp(14),
        onClick: () -> Unit,
    ): TextView = TextView(activity, null, 0, R.style.M3Text_BodyM).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(
            ContextCompat.getColor(activity, if (primary) R.color.m3_accent else R.color.m3_text_secondary),
        )
        setPadding(padH, dp(6), padH, dp(6))
        isFocusable = true
        isClickable = true
        setOnFocusChangeListener { v, hasFocus ->
            v.background = if (hasFocus) focusRing() else null
        }
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------ 预填与类型切换

    private fun restorePrefill() {
        val cfg = editCfg
        when {
            cfg != null -> {
                nameEdit.setText(cfg.displayName)
                hostEdit.setText(cfg.host)
                if (cfg.port > 0) portEdit.setText(cfg.port.toString())
                anonymous = cfg.anonymous
                https = cfg.protocol == LanProtocol.WEBDAV && cfg.port == 443 // T6 持久化映射回读
                typeIndex = types.indexOf(cfg.protocol)
                shareEdit.setText(shareFieldOf(cfg))
                passEdit.hint = activity.getString(R.string.lan_hint_password_keep)
            }
            prefill != null -> {
                typeIndex = types.indexOf(prefill.protocol)
                hostEdit.setText(prefill.host)
                portEdit.setText(prefill.port.toString())
                nameEdit.setText(prefill.host)
            }
            else -> {
                typeIndex = 0 // SMB
            }
        }
    }

    /** 编辑态共享/路径字段回读（与保存映射互逆：SMB/NFS→share，WebDAV/FTP/SFTP→rootPath）。 */
    private fun shareFieldOf(cfg: LanServerConfig): String = when (cfg.protocol) {
        LanProtocol.SMB, LanProtocol.NFS -> cfg.share
        else -> cfg.rootPath
    }

    private fun shiftType(delta: Int) {
        typeIndex = (typeIndex + delta + types.size) % types.size
        https = false // 类型切换重置 HTTPS（仅 WebDAV 有意义，回 WebDAV 重新开关）
        pendingFingerprint = null // 类型切换重置 TOFU 待落库指纹（防跨类型/跨主机残留）
        pendingFingerprintHost = null
        applyType(fromUser = true)
    }

    /** 类型切换联动：值文本/行可见性/端口预填/hint/测试可用性（§4.4 端口预填表）。 */
    private fun applyType(fromUser: Boolean) {
        val t = currentType()
        typeValue.text = "◀ ${t.name} ▶"
        httpsValue.text = onOff(https)
        anonValue.text = onOff(anonymous)
        httpsRow.visibility = if (t == LanProtocol.WEBDAV) View.VISIBLE else View.GONE
        typeRow.nextFocusDownId = if (httpsRow.visibility == View.VISIBLE) httpsRow.id else nameEdit.id
        nameEdit.nextFocusUpId = if (httpsRow.visibility == View.VISIBLE) httpsRow.id else typeRow.id
        val noFields = t == LanProtocol.DLNA || t == LanProtocol.RTSP
        portRow.visibility = if (noFields) View.GONE else View.VISIBLE
        shareRow.visibility = if (noFields) View.GONE else View.VISIBLE
        userRow.visibility = if (noFields) View.GONE else View.VISIBLE
        passRow.visibility = if (noFields) View.GONE else View.VISIBLE
        anonRow.visibility = when {
            noFields -> View.GONE // RTSP/DLNA：无凭据语义
            t == LanProtocol.SFTP -> View.GONE // SFTP 无匿名语义（§4.4 R2 P3-3②）
            else -> View.VISIBLE
        }
        hostEdit.hint = activity.getString(
            when (t) {
                LanProtocol.DLNA -> R.string.lan_hint_dlna_url
                LanProtocol.RTSP -> R.string.lan_hint_rtsp_url
                else -> R.string.lan_hint_host
            },
        )
        shareEdit.hint = activity.getString(
            if (t == LanProtocol.SMB) R.string.lan_hint_share_smb else R.string.lan_hint_share,
        )
        // 端口预填：类型切换/HTTPS 切换均回默认表（仅在切换触发时执行，构造时 restorePrefill 已带值）
        if (fromUser) {
            when {
                noFields -> portEdit.setText("")
                else -> portEdit.setText(defaultPort(t).toString())
            }
        }
        // 匿名旗标与行可见性联动（fix r2 M-1）：匿名行不可见的类型（RTSP/DLNA/SFTP）
        // 不承载匿名语义——可见性落定后强制归位 false，否则「匿名开→切 SFTP」会把
        // anonymous=true 冻结进表单态、保存时写空凭据且隐藏行状态与保存值脱节
        if (anonRow.visibility == View.GONE) anonymous = false
        applyAnonymousState()
        hideResult()
    }

    private fun toggleHttps() {
        if (currentType() != LanProtocol.WEBDAV) return
        https = !https
        httpsValue.text = onOff(https)
        portEdit.setText(defaultPort(LanProtocol.WEBDAV).toString()) // 开=443（T6 持久化映射）/ 关=80
        hideResult()
    }

    private fun toggleAnonymous() {
        anonymous = !anonymous
        anonValue.text = onOff(anonymous)
        applyAnonymousState()
        hideResult()
    }

    /** 匿名开=清空并禁用用户名/密码两字段（§4.4）；关=恢复可编辑。 */
    private fun applyAnonymousState() {
        val disable = anonymous
        userEdit.setText(if (disable) "" else userEdit.text.toString())
        passEdit.setText(if (disable) "" else passEdit.text.toString())
        userEdit.isEnabled = !disable
        passEdit.isEnabled = !disable
        userEdit.alpha = if (disable) DISABLED_ALPHA else 1f
        passEdit.alpha = if (disable) DISABLED_ALPHA else 1f
    }

    // ------------------------------------------------------------ 测试连接

    // 七协议测试连接全部解禁（SFTP 随 T4、NFS 随 T5、RTSP 随 T6、FTP 随 T7 接线收口）：
    // testButton 自 actionButton 构造即 enabled+focusable，无禁用分支——类型切换不再
    // 触碰按钮可用性（applyType 只 hideResult 重置上次结果）

    private fun runTest() {
        if (testInFlight) return // T4 ①席 I-1：in-flight 守卫（测试 daemon 在途再按 OK 直接早退）
        val cfg = buildConfig() ?: return // 校验失败已在 buildConfig 显红
        testInFlight = true
        // T4 ①席 I-2：pendingFingerprint 绑定确认时主机——host 已改则旧信任不带走，新主机重新走 TOFU
        if (cfg.protocol == LanProtocol.SFTP && pendingFingerprint != null && pendingFingerprintHost != cfg.host) {
            pendingFingerprint = null
            pendingFingerprintHost = null
        }
        showResult(activity.getString(R.string.lan_test_running), RESULT_GRAY)
        Thread({
            // TOFU 确认流：测试线程捕获结构化异常后置位，UI 线程弹模态框（runOnUiThread
            // 的 Handler post 提供 happens-before；对话框接管本次结果，不落 result）
            var tofu: SftpTofuVerdict? = null
            val result: Pair<Int, String>? = try {
                when (cfg.protocol) {
                    LanProtocol.SMB -> {
                        if (cfg.share.isBlank()) {
                            val shares = probeSmbShares(cfg)
                            RESULT_OK to activity.getString(R.string.lan_test_success_shares, shares.size)
                        } else {
                            val browser = SmbBrowser(
                                io = LanRuntime.ioExecutor, // 注入纪律：禁默认参每实例一池
                                auth = SmbAuth(credentials = ::formCredentials),
                            )
                            val n = try {
                                browser.list(cfg, "").size
                            } finally {
                                runCatching { browser.close() }
                            }
                            RESULT_OK to activity.getString(R.string.lan_test_success_entries, n)
                        }
                    }
                    LanProtocol.WEBDAV -> {
                        val browser = WebDavBrowser(
                            io = LanRuntime.ioExecutor,
                            credentials = ::formCredentials,
                        )
                        val n = try {
                            browser.list(cfg, "").size
                        } finally {
                            runCatching { browser.close() }
                        }
                        RESULT_OK to activity.getString(R.string.lan_test_success_entries, n)
                    }
                    LanProtocol.FTP -> {
                        // W3 T7 接线收口（类 KDoc「FTP 解禁随 T7」兑现）：测试连接=列根
                        // 目录回读条目数（P3-15，SMB/WebDAV/SFTP/NFS 同款）；临时实例
                        // 即抛即 close（失败红字同经下方类别映射）
                        val browser = FtpBrowser(
                            io = LanRuntime.ioExecutor,
                            credentials = ::formCredentials,
                        )
                        val n = try {
                            browser.list(cfg, "").size
                        } finally {
                            runCatching { browser.close() }
                        }
                        RESULT_OK to activity.getString(R.string.lan_test_success_entries, n)
                    }
                    LanProtocol.SFTP -> {
                        // W3 T4：TOFU gate 注入（sftpTofuGate KDoc）；确认后重驱时
                        // buildConfig 已带 pendingFingerprint → gate 静默放行
                        val browser = SftpBrowser(
                            io = LanRuntime.ioExecutor,
                            credentials = ::formCredentials,
                            hostKeyGate = sftpTofuGate,
                        )
                        val n = try {
                            browser.list(cfg, "").size
                        } finally {
                            runCatching { browser.close() }
                        }
                        RESULT_OK to activity.getString(R.string.lan_test_success_entries, n)
                    }
                    LanProtocol.NFS -> {
                        // W3 T5：测试连接=列 export 根回读条目数（P3-15）；NFS 保留匿名
                        // 整行=免凭据访问 export 的表单声明（§4.4 R2 P3-3②——nfsUidGid
                        // anonymous=65534 nobody 惯例身份）；错误映射含 insecure 专属人话
                        // （NFS_EXPORT_INSECURE→lan_err_nfs_insecure，resIdOf 已扩表）
                        val browser = NfsBrowser(
                            io = LanRuntime.ioExecutor, // 注入纪律：禁默认参每实例一池
                            credentials = ::formCredentials,
                        )
                        val n = try {
                            browser.list(cfg, "").size
                        } finally {
                            runCatching { browser.close() }
                        }
                        RESULT_OK to activity.getString(R.string.lan_test_success_entries, n)
                    }
                    LanProtocol.DLNA -> {
                        // 强制输入④：DlnaBrowser.friendlyName 回读（成功绿字回读名；
                        // 描述缺 friendlyName 字段=null→按 SERVER_ERROR 显红）
                        val browser = DlnaBrowser(LanRuntime.ioExecutor)
                        val name = try {
                            browser.friendlyName(cfg)
                        } finally {
                            runCatching { browser.close() }
                        }
                        if (name == null) {
                            RESULT_FAIL to activity.getString(R.string.lan_err_server_error)
                        } else {
                            RESULT_OK to activity.getString(R.string.lan_test_success_dlna, name)
                        }
                    }
                    LanProtocol.RTSP -> {
                        // W3 T6：测试连接=DESCRIBE 回读 SDP 摘要（P3-15——media3-rtsp 无
                        // 独立 DESCRIBE API，自写最小客户端 RtspProbe OPTIONS/DESCRIBE；
                        // 成功绿字=「连接成功：<编码器 分辨率>」摘要）。阻塞 socket IO 在
                        // 本测试 daemon 线程直调（探针无浏览器式 ioExecutor 两段提交结构，
                        // 类 KDoc 线程模型段同口径披露）；失败红字=LanIoException 类别
                        // （DESCRIBE_FAILED/TIMEOUT/UNREACHABLE）经 resIdOf 映射
                        val info = RtspProbe.describe(cfg.host)
                        RESULT_OK to activity.getString(R.string.lan_test_success_rtsp, info.summary())
                    }
                }
            } catch (e: SftpTofuRequiredException) {
                tofu = e.verdict
                null
            } catch (e: Exception) {
                // 失败红字：LanIoException.category→lan_err_* 映射（T3 8 键+W3 T2 扩 2 键
                // +W3 T4 扩 1 键+W3 T5 扩 1 键）
                val category = (e as? LanIoException)?.category ?: LanErrors.category(e)
                RESULT_FAIL to activity.getString(resIdOf(category))
            }
            activity.runOnUiThread {
                testInFlight = false // 收口先开闸（TOFU verdict 分支 settleAccept→runTest 重驱依赖）
                val verdict = tofu
                when {
                    verdict != null -> showTofuDialog(verdict) // TOFU 确认框/强警告框接管
                    result != null && dialogShowing -> showResult(result.second, result.first)
                }
            }
        }, "lan-dialog-test").apply {
            isDaemon = true
            start()
        }
    }

    // ------------------------------------------------------------ SFTP TOFU 模态框（W3 T4）

    /**
     * TOFU 模态对话框（TV 编程式惯例：GradientDrawable 焦点环/焦点显式落位/BACK=拒绝）：
     * - 首连（FirstUse）=指纹确认框，焦点落「信任并继续」；确认 → 指纹落库（编辑态立即
     *   upsert 只改 hostKeyFingerprint；新增态暂存表单态随保存落库）→ 自动重跑测试；
     * - 指纹不符（Mismatch）=红字强警告框（#FF5D5D=color/error，spec §5 钉死文案），
     *   **焦点落「取消连接」**（安全默认：危险动作不默认聚焦）；
     * - 拒绝/BACK（setOnCancelListener）→ 灰字「已取消连接」，不落库不重驱。
     * 编辑框已收起（dialogShowing=false）时不再弹（孤儿确认框防泄漏）。
     */
    private fun showTofuDialog(verdict: SftpTofuVerdict) {
        if (!dialogShowing) return
        val isCompact = FormFactors.from(activity.resources).heightClass == HeightClass.COMPACT
        val mismatch = verdict is SftpTofuVerdict.Mismatch
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(DIALOG_PAD_H_DP)
            val padTop = dp(if (isCompact) DIALOG_PAD_V_COMPACT_DP else DIALOG_PAD_H_DP)
            val padBottom = dp(if (isCompact) DIALOG_PAD_BOTTOM_COMPACT_DP else DIALOG_PAD_BOTTOM_DP)
            setPadding(padH, padTop, padH, padBottom)
        }
        root.addView(TextView(activity, null, 0, R.style.M3Text_TitleS).apply {
            text = activity.getString(R.string.lan_sftp_tofu_title)
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
        })
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(SCROLL_CONTENT_PAD_END_DP), 0)
        }
        body.addView(
            TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setLineSpacing(0f, 1.3f)
                setTextColor(ContextCompat.getColor(activity, if (mismatch) R.color.m3_error else R.color.m3_text_primary))
                text = activity.getString(
                    if (mismatch) R.string.lan_sftp_tofu_mismatch else R.string.lan_sftp_tofu_first_use,
                )
            },
            rowParams(topMarginDp = 4),
        )
        if (mismatch) {
            body.addView(
                TextView(activity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(0f, 1.3f)
                    setTextColor(ContextCompat.getColor(activity, R.color.m3_text_secondary))
                    text = activity.getString(R.string.lan_sftp_tofu_mismatch_hint)
                },
                rowParams(topMarginDp = 8),
            )
        }
        body.addView(
            TextView(activity).apply {
                typeface = android.graphics.Typeface.MONOSPACE // 指纹逐字符核对友好
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
                text = activity.getString(R.string.lan_sftp_tofu_fingerprint, verdict.fingerprint)
            },
            rowParams(topMarginDp = 12),
        )
        root.addView(
            M3Dialogs.MaxHeightScrollView(activity, dialogScrollMaxHeightPx(activity.resources)).apply {
                addView(body)
            },
            rowParams(topMarginDp = 8),
        )

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        var settled = false // 确认/拒绝双通道恰一次语义（BACK 与按钮互斥落定）
        lateinit var dialog: AlertDialog

        fun settleReject() {
            if (settled) return
            settled = true
            dialog.dismiss()
            if (dialogShowing) showResult(activity.getString(R.string.lan_sftp_tofu_cancelled), RESULT_GRAY)
        }

        fun settleAccept() {
            if (settled) return
            settled = true
            dialog.dismiss()
            applyTofuConfirmed(verdict.fingerprint)
            runTest() // 重驱：pendingFingerprint 已就位，第二次连接静默放行
        }

        val acceptLabel = if (mismatch) R.string.lan_sftp_tofu_connect_anyway else R.string.lan_sftp_tofu_trust
        val acceptButton = tofuButton(activity.getString(acceptLabel), primary = !mismatch) { settleAccept() }
        val rejectButton = tofuButton(activity.getString(R.string.lan_sftp_tofu_reject), primary = mismatch) { settleReject() }
        buttons.addView(
            acceptButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) },
        )
        buttons.addView(rejectButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons, rowParams(topMarginDp = if (isCompact) 12 else 16))

        dialog = AlertDialog.Builder(activity)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawable(surfaceDrawable())
        // M9-D3（同上）：TOFU 对话框同裁决值 scrim+投影
        dialog.window?.setDimAmount(M3Dialogs.DIALOG_SCRIM_DIM)
        dialog.window?.setElevation(dp(M3Dialogs.DIALOG_ELEVATION_DP).toFloat())
        val host = activity as? M3Dialogs.ModalDialogHost
        dialog.setOnDismissListener {
            host?.onDialogDismissed(dialog)
        }
        if (activity.isFinishing || activity.isDestroyed) return
        host?.onDialogShown(dialog)
        dialog.show()
        dialog.window?.setLayout(
            dialogWidthPx(activity.resources),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        // 焦点显式落位：首连=信任（正向默认）；不符=取消（安全默认，危险动作不聚焦）
        (if (mismatch) rejectButton else acceptButton).requestFocus()
        // BACK=拒绝（spec §5 交互语义）：cancel 通道与按钮通道由 settled 恰一次闭合
        dialog.setOnCancelListener { settleReject() }
    }

    /** TOFU 确认落库：编辑态=仅当 host 未改时立即 upsert 更新 hostKeyFingerprint（防串主机）；新增态=表单态暂存。 */
    private fun applyTofuConfirmed(fingerprint: String) {
        val currentHost = hostEdit.text.toString().trim()
        pendingFingerprint = fingerprint
        pendingFingerprintHost = currentHost
        val cfg = editCfg
        if (cfg != null && cfg.protocol == LanProtocol.SFTP && cfg.host.trim() == currentHost) {
            // 只动指纹字段：其余字段以存档值为准（用户可能在表单改了别的——以保存为准）
            store.upsert(cfg.copy(hostKeyFingerprint = fingerprint))
        }
    }

    /** TOFU 对话框动作按钮（T4 ②M-2 已收敛：=actionButton(padH=14)，勿再复制）。 */
    private fun tofuButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        actionButton(label, primary = primary, padH = dp(14), onClick = onClick)

    /** SMB 空 share 探测：优先走单测注入钩子，否则临时 SmbBrowser 调 listShares 并立即回收。 */
    private fun probeSmbShares(cfg: LanServerConfig): List<String> {
        smbShareProber?.let { return it(cfg) }
        val browser = SmbBrowser(
            io = LanRuntime.ioExecutor, // 注入纪律：禁默认参每实例一池
            auth = SmbAuth(credentials = ::formCredentials),
        )
        return try {
            browser.listShares(cfg)
        } finally {
            runCatching { browser.close() }
        }
    }

    /** 测试期凭据钩子：取表单现值（未保存——不经 ServerStore）；匿名=走匿名路径。 */
    private fun formCredentials(cfg: LanServerConfig): Pair<String, String>? {
        if (anonymous) return null
        val u = userEdit.text.toString()
        val p = passEdit.text.toString()
        return if (u.isEmpty() && p.isEmpty()) null else u to p
    }

    // ------------------------------------------------------------ 保存（强制输入⑤）

    private fun onSave(onSaved: (LanServerConfig) -> Unit) {
        if (saveInFlight) return // T5 ②席 I-1：连点双写防护（闸 KDoc）
        val cfg = buildConfig() ?: return // 校验失败未入闸（显红可修正重试）
        saveInFlight = true
        try {
            store.upsert(cfg) // rootPath 安全校验在 store 侧（非法抛 IAE）
        } catch (e: IllegalArgumentException) {
            saveInFlight = false // 失败开闸允许重试
            showResult(activity.getString(R.string.lan_err_server_error), RESULT_FAIL)
            return
        }
        applyCredentials(cfg.id)
        dialog.dismiss()
        dialogShowing = false
        onSaved(cfg) // 成功路径不回落闸——对话框已收起，按钮面消失
    }

    /**
     * 凭据持久化（**强制输入⑤**：与 upsert 同为 UI 主线程串行调用——ServerStore KDoc
     * ①席 M-1：delete/setCredentials 的 rawRemove 锁外窗口靠 UI 单线程串行闭合）：
     * 匿名开=清条目；编辑态两字段全空=不改凭据（不调用）；其余按表单值写入。
     */
    private fun applyCredentials(id: String) {
        val user = userEdit.text.toString()
        val pass = passEdit.text.toString()
        when {
            anonymous && anonRow.visibility == View.VISIBLE -> store.setCredentials(id, "", "")
            editing && user.isEmpty() && pass.isEmpty() -> Unit // 留空=不改凭据（§4.4 编辑模式）
            else -> store.setCredentials(id, user, pass)
        }
    }

    /** 表单 → 配置（含轻校验：host 非空；RTSP=rtsp:// 前缀；DLNA=http(s) 描述 URL）。 */
    private fun buildConfig(): LanServerConfig? {
        val host = hostEdit.text.toString().trim()
        if (host.isEmpty()) {
            showResult(activity.getString(R.string.lan_err_host_blank), RESULT_FAIL)
            return null
        }
        val t = currentType()
        when (t) {
            LanProtocol.RTSP ->
                if (!host.startsWith(RTSP_SCHEME, ignoreCase = true)) {
                    showResult(activity.getString(R.string.lan_err_rtsp_url), RESULT_FAIL)
                    return null
                }
            LanProtocol.DLNA -> {
                val proto = runCatching { URL(host).protocol }.getOrNull()
                if (proto != "http" && proto != "https") {
                    showResult(activity.getString(R.string.lan_err_dlna_url), RESULT_FAIL)
                    return null
                }
            }
            else -> Unit
        }
        val noFields = t == LanProtocol.DLNA || t == LanProtocol.RTSP
        val port = when {
            noFields -> 0 // DLNA 强制 0（domain init 校验）；RTSP 端口含在 rtsp:// URL 内
            else -> portEdit.text.toString().trim().toIntOrNull()?.coerceIn(1, 65535) ?: defaultPort(t)
        }
        val shareField = shareEdit.text.toString().trim()
        val cfg = LanServerConfig(
            id = editCfg?.id ?: ("srv-" + UUID.randomUUID()),
            protocol = t,
            host = host,
            port = port,
            share = if (t == LanProtocol.SMB || t == LanProtocol.NFS) shareField else "",
            rootPath = if (t == LanProtocol.WEBDAV || t == LanProtocol.FTP || t == LanProtocol.SFTP) {
                shareField.trimStart('/')
            } else {
                ""
            },
            displayName = nameEdit.text.toString().trim().ifBlank { host },
            anonymous = anonymous && anonRow.visibility == View.VISIBLE,
            hostKeyFingerprint = if (t == LanProtocol.SFTP) {
                // TOFU 确认后的新指纹必须绑定当前主机；编辑态旧值同理仅在 host 未改时透传；
                // 非 SFTP 恒 null（§3.1「仅 SFTP 会写值」——类型切离时防跨协议残留）
                resolveSftpFingerprint(
                    currentHost = host,
                    pendingFingerprint = pendingFingerprint,
                    pendingFingerprintHost = pendingFingerprintHost,
                    editHost = editCfg?.host,
                    editFingerprint = editCfg?.hostKeyFingerprint,
                )
            } else {
                null
            },
        )
        return cfg
    }

    // ------------------------------------------------------------ 工具

    private fun currentType(): LanProtocol = types[typeIndex]

    private fun defaultPort(t: LanProtocol): Int = when (t) {
        LanProtocol.SMB -> 445
        LanProtocol.WEBDAV -> if (https) 443 else 80
        LanProtocol.FTP -> 21
        LanProtocol.SFTP -> 22
        LanProtocol.NFS -> 2049
        else -> 0
    }

    private fun onOff(value: Boolean): String =
        activity.getString(if (value) R.string.switch_on else R.string.switch_off)

    private fun resIdOf(category: LanErrorCategory): Int = when (category) {
        LanErrorCategory.UNREACHABLE -> R.string.lan_err_unreachable
        LanErrorCategory.AUTH_FAILED -> R.string.lan_err_auth_failed
        LanErrorCategory.NOT_FOUND -> R.string.lan_err_not_found
        LanErrorCategory.TIMEOUT -> R.string.lan_err_timeout
        LanErrorCategory.UNSUPPORTED -> R.string.lan_err_unsupported
        LanErrorCategory.SERVER_ERROR -> R.string.lan_err_server_error
        LanErrorCategory.SERVER_DELETED -> R.string.lan_err_server_deleted
        LanErrorCategory.SOURCE_EXPIRED -> R.string.lan_err_source_expired
        LanErrorCategory.DESCRIBE_FAILED -> R.string.lan_err_describe_failed
        LanErrorCategory.STREAM_TIMEOUT -> R.string.lan_err_stream_timeout
        LanErrorCategory.ALGO_UNSUPPORTED -> R.string.lan_err_algo_unsupported
        LanErrorCategory.NFS_EXPORT_INSECURE -> R.string.lan_err_nfs_insecure
    }

    /**
     * 测试/校验结果显字（灰/绿/红）。**errorHint 出屏复核结论（T5 ②席 I-2，M3-W2 T6
     * 回接义务——「编辑表单加共享名字段后复核 errorHint 可见性」）**：resultText 位于
     * 滚动容器（formScroll）内、动作按钮行**正上方**——TV 交互下 OK 激活前提=保存按钮
     * 已聚焦（DPAD focusSearch 先滚入屏），即按钮在视口内；此时 resultText 置 VISIBLE
     * 使内容增高恰落在按钮上方区域=视口内呈现，无出屏缺陷（对比：若 errorHint 系滚动
     * 容器末子项而按钮在容器外，长表单场景会出现「按保存显红但红字在折叠线下」出屏形
     * 态——M3Dialogs.addServer 简化表单即彼形态，但其字段集少一档（无共享行）内容较短，
     * 且复核面按本 task 义务锚定本完整表单，彼侧挂账披露不改）。结论=零代码变更复核
     * 通过（T6 落账义务非缺陷修复）。
     */
    private fun showResult(text: String, kind: Int) {
        resultText.text = text
        resultText.setTextColor(
            ContextCompat.getColor(activity,
                when (kind) {
                    RESULT_OK -> R.color.success
                    RESULT_FAIL -> R.color.m3_error
                    else -> R.color.m3_text_secondary
                },
            ),
        )
        resultText.visibility = View.VISIBLE
    }

    private fun hideResult() {
        if (::resultText.isInitialized) resultText.visibility = View.GONE
    }

    private fun surfaceDrawable(): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(activity, R.color.m3_surface_2))
        cornerRadius = activity.resources.getDimensionPixelSize(R.dimen.m3_radius_card).toFloat()
    }

    private fun editorBackground(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(activity, R.color.m3_surface))
        setStroke(
            dp(if (focused) 2 else 1),
            ContextCompat.getColor(activity, if (focused) R.color.m3_accent else R.color.m3_divider),
        )
        cornerRadius = dp(8f).toFloat()
    }

    private fun focusRing(): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(
            activity.resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
            ContextCompat.getColor(activity, R.color.m3_accent),
        )
        cornerRadius = dp(6f).toFloat()
    }

    private fun toggleBackground(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(6f).toFloat()
        if (focused) {
            setColor(ContextCompat.getColor(activity, R.color.m3_accent_dim))
            setStroke(
                activity.resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
                ContextCompat.getColor(activity, R.color.m3_accent),
            )
        } else {
            setColor(TRANSPARENT)
        }
    }

    private fun rowParams(topMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    internal companion object {
        /** 测试结果三态（灰=进行中/W3；绿=成功；红=失败）。 */
        private const val RESULT_GRAY = 0
        private const val RESULT_OK = 1
        private const val RESULT_FAIL = 2

        private const val RTSP_SCHEME = "rtsp://"

        private const val DISABLED_ALPHA = 0.4f
        private const val TRANSPARENT = 0x00000000
        private const val DIALOG_PAD_H_DP = 24
        private const val DIALOG_PAD_V_COMPACT_DP = 16
        private const val DIALOG_PAD_BOTTOM_DP = 12
        private const val DIALOG_PAD_BOTTOM_COMPACT_DP = 10
        private const val SCROLL_CONTENT_PAD_END_DP = 16

        internal fun resolveSftpFingerprint(
            currentHost: String,
            pendingFingerprint: String?,
            pendingFingerprintHost: String?,
            editHost: String?,
            editFingerprint: String?,
        ): String? = when {
            pendingFingerprint != null && pendingFingerprintHost == currentHost -> pendingFingerprint
            editHost?.trim() == currentHost -> editFingerprint
            else -> null
        }
    }
}
