package io.easebeam.app.ui

import android.app.Activity
import android.content.Context
import android.provider.Settings
import io.easebeam.app.R

/**
 * M3 动效全局判据+页面转场（M3-W4 Task 3，spec §5.1 dur-nav/§5.3-5）。
 *
 * **「减少动画」判据**（§5.3-5，U9）：系统「移除动画/动画时长缩放」=
 * [Settings.Global.ANIMATOR_DURATION_SCALE]==0 时：
 * - 光聚/呼吸降为**静态首帧**（LumenView 内检改派——见其三段 KDoc）；
 * - 页面转场降为**直切**（[applyNavTransition] → `overridePendingTransition(0,0)`）。
 *
 * 判据**每次调用现读**（不缓存）：U9 走查形态=`settings put global
 * animator_duration_scale 0` 后须重进页面——重进即新 Activity 重新判据，现读保证
 * 设置变更在下一次组件装配/转场即生效（StatusBarView.animationsEnabled 一次性读的
 * ①席 I-B 挂账形态=构造期读、重进生效；本类按调用点现读，语义更紧，见各自披露）。
 *
 * 框架语义披露（其余 M3 动效组件零显式分支的判别依据，②席深审面）：scale==0 时
 * [android.animation.ValueAnimator]/[android.view.ViewPropertyAnimator] 的 duration
 * 会被系统乘以该缩放→0，动画在**下一动画帧**即到达终态并正常派发
 * onAnimationEnd/withEndAction——凡「终态=属性直写、无跨帧回调依赖」的组件
 * （M3Focus 环/M3FocusRow、PlayerActivity OSD 显隐、续播 toast 卡片、
 * M3CastActivity swapPanels/toggleCastBar）在零缩放下**自然瞬时完成**，终态与有动画
 * 完全一致，不需要（也不应有）显式降级分支。仅两类场景需要显式分支：
 * ①无限往复动画（infinite repeat × 0 时长=每帧全速翻转——CPU 空耗+视觉频闪），
 * ②转场窗口级动画（窗口机制不走 ValueAnimator 缩放管线，须显式 (0,0) 直切）。
 * 逐组件判别表见 Task 3 交付报告与各组件 KDoc。
 */
object M3Motion {

    /**
     * 系统「减少动画」开启（animator 时长缩放==0）——M3 全动效组件的统一降级判据。
     * 每次调用现读 [Settings.Global]（见类 KDoc 现读语义）。
     */
    fun reducedMotion(ctx: Context): Boolean =
        Settings.Global.getFloat(
            ctx.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f

    /**
     * 页面转场挂接（spec §5.1/§5.2：fade-through=**全 app 唯一转场**，主页→各页）。
     *
     * 落地口径（plan Task 3 Produces）：旧页 scale 1→.96+alpha→0 / 120ms
     * （[R.anim.m3_nav_exit]）+新页 scale 1.02→1+alpha 0→1 / 200ms
     * （[R.anim.m3_nav_enter]），经 `overridePendingTransition` 自定义补间 XML
     * （窗口级 tween，API 21-34 全兼容；spec §5.1 dur-nav=320ms 的两段错峰在窗口级
     * 机制下的近似——跨 Activity 两窗口无法共享同一 320ms 时间线，120ms 出让位
     * 200ms 入即「旧淡出先毕、新淡入后毕」的错峰观感，量值=spec §5.1 行内钉面值）。
     *
     * 挂接形态：
     * - **进入侧**：各 M3 页 [Activity.onCreate]（setContentView 后）调
     *   `applyNavTransition(this, isEnter = true)`——enter 动画落本页、exit 动画落
     *   让位页，一次调用即覆盖整组转场；
     * - **退出侧**：[Activity.finish] 后紧随
     *   `applyNavTransition(this, isEnter = false)`（overridePendingTransition 契约=
     *   finish/startActivity 后立即调用）——BACK/回主页路径同享 fade-through。
     *
     * [isEnter] 两向取同一对 anim（窗口机制下 enter/exit 角色由系统按 appearing/
     * departing 自动分派，无需反向）；参数仅钉面调用点语义（进入侧/退出侧），便于
     * grep 审计挂接面。
     *
     * 「减少动画」（[reducedMotion]）→ `overridePendingTransition(0, 0)` **直切**
     * （§5.3-5 转场降级——显式分支场景②：窗口级动画不经 ValueAnimator 缩放管线，
     * 不存在「自然瞬时」，必须显式 (0,0) 压掉系统默认转场）。
     */
    @Suppress("UNUSED_PARAMETER") // isEnter 钉面语义参数（见 KDoc）——两向取同一对 anim
    fun applyNavTransition(activity: Activity, isEnter: Boolean) {
        if (reducedMotion(activity)) {
            activity.overridePendingTransition(0, 0)
        } else {
            activity.overridePendingTransition(R.anim.m3_nav_enter, R.anim.m3_nav_exit)
        }
    }
}
