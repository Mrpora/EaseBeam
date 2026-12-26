package io.easebeam.app.ui.cast

import android.graphics.Color

/**
 * 键帽/遮罩公共点（E-4 挂账清偿——W3/W4 出口「键帽常量与遮罩渐变数组抽公共」）：
 * 全 M3 键位条/键帽盒/黑色淡出遮罩的**单点配置**（此前四文件重复字面量——KeyBarView/
 * M3BrowseActivity/PlayerActivity/M3CastActivity，grep 判据「四文件无重复数组字面量」）。
 *
 * 等价替换红线自守：仅收编四文件**同值**项；差异化值（如浏览页键帽盒 padV=4 vs 键位条
 * 同位 2——视觉微调并存）保留本地常量不强行统一（收编即改视觉，违等价替换纪律）。
 */
object CastKeycaps {

    // ---- 键帽名常量（M9-D2 提示语全中文化：键名盒显示文案单点——原四文件拉丁字面量
    // 「OK/MENU」退役收编于此。G6 红线自守：本组常量是**显示文案**不是键位语义，
    // KeyEvent.KEYCODE_* 映射零变更；spec §8「键名=拉丁字面量非文案」基准由本裁决
    // （用户硬约束全中文，2026-12-12）取代——中文键帽定名：OK→确认 / MENU→菜单 /
    // INFO→信息 / BACK→返回（BACK 既有 m3_key_name_back 资源键同文，消费面保留资源键））。

    /** 「OK」键帽中文名。 */
    const val KEY_CAP_OK = "确认"

    /** 「MENU」键帽中文名。 */
    const val KEY_CAP_MENU = "菜单"

    /** 「INFO」键帽中文名（MENU 等价键别名组的显示名）。 */
    const val KEY_CAP_INFO = "信息"

    /** 「BACK」键帽中文名（消费面走 m3_key_name_back 资源键，此处为文档/对齐单点——
     *  预期零编译消费，勿作接线面误用——审查席 B Minor-4）。 */
    const val KEY_CAP_BACK = "返回"

    /** 黑色淡出遮罩基色 #0B0F12（p2 稿 rgba(11,15,18,*)——KeyBarView 原单点收编）。 */
    const val SCRIM_COLOR = 0x0B0F12

    /** 遮罩满标 α（85% 换算 0xD9=217——KeyBarView 同式）。 */
    const val SCRIM_ALPHA_FULL = 0xD9

    /**
     * 底栏黑色淡出遮罩三停点（渐变豁免②可读性语义，spec §2.1）：透明→85% 近黑→85%
     * （TOP_BOTTOM 向——p2/p4 稿止点 45%，等距三停点近似 50%，偏离披露 W2 KeyBarView
     * 同源）。消费方：KeyBarView（主页/接收页键位条）/M3BrowseActivity（浏览页键位条）。
     * 播放页 OSD 顶/底栏自 ux T3 起不再消费本数组（65% 专用基调走 PlayerChrome
     * .PLAYER_FADE_COLORS 本地数组——红线=本数组值/形状不改，主页/浏览页观感不变）。
     */
    val FADE_SCRIM_BOTTOM = intArrayOf(
        Color.argb(0x00, 0x0B, 0x0F, 0x12),
        Color.argb(SCRIM_ALPHA_FULL, 0x0B, 0x0F, 0x12),
        Color.argb(SCRIM_ALPHA_FULL, 0x0B, 0x0F, 0x12),
    )

    /** 键帽盒描边宽（p2 稿 .keys b border 1px——四文件同值）。 */
    const val KEY_BOX_STROKE_DP = 1

    /** 键帽盒圆角（p2 稿 .keys b 圆角 6——四文件同值）。 */
    const val KEY_BOX_RADIUS_DP = 6

    /** 键帽盒横向内距（p2 稿 .keys b padding-x 12——四文件同值）。 */
    const val KEY_BOX_PAD_H_DP = 12

    /** 键帽盒纵向内距（p2 稿 .keys b padding-y 2——KeyBarView/PlayerActivity 同值；浏览页=4 本地保留）。 */
    const val KEY_BOX_PAD_V_DP = 2
}
