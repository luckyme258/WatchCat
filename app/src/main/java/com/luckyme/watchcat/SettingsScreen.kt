package com.luckyme.watchcat

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 「设置」页（0.7.0 的低频入口）：日志 / 诊断 / 采集级别。
 *
 * 日志与诊断不再占 Tab，也**不在启动时创建**——点进去才 new，返回即销毁。
 * 采集级别是照明弹的采样率（关 / 只记命中 / 全量），钩子侧每次查询现读，改完立即生效。
 */
class SettingsScreen(private val act: MainActivity) {

    private val root = Ui.col(act)
    private val collectValue = Ui.tv(act, "", 12f, Ui.MUTED)

    init {
        build()
        refresh()
    }

    fun view(): View = root

    private fun build() {
        root.setBackgroundColor(Ui.BG)
        root.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 16), 0)

        root.addView(Ui.tv(act, "设置", 20f, Ui.TEXT, bold = true))
        root.addView(Ui.spacer(act, 14))

        val card = Ui.card(act, 2)
        card.addView(row("日志", "改过什么、什么时候改的", null) {
            val v = act.pushScreenWithBack(LogScreen(act).view())
            act.pushOverlay(v)
        })
        card.addView(Ui.divider(act))
        card.addView(row("诊断", "这台机器现在能干什么", null) {
            val v = act.pushScreenWithBack(DiagScreen(act).view())
            act.pushOverlay(v)
        })
        card.addView(Ui.divider(act))
        card.addView(row("采集级别", "记多少条「谁在查什么」", collectValue) {
            act.pushOverlay(collectPage())
        })
        root.addView(card)
    }

    private fun row(title: String, sub: String, right: TextView?, onClick: () -> Unit): View {
        val row = Ui.row(act)
        row.setPadding(Ui.dp(act, 14), Ui.dp(act, 14), Ui.dp(act, 12), Ui.dp(act, 14))
        row.background = Ui.clickableBackground(act, 10, Ui.CARD)
        row.isClickable = true
        row.setOnClickListener { onClick() }

        val col = Ui.col(act)
        col.addView(Ui.tv(act, title, 14f, Ui.TEXT, bold = true))
        col.addView(Ui.tv(act, sub, 10.5f, Ui.MUTED).also { it.setPadding(0, Ui.dp(act, 3), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        right?.let { row.addView(it) }
        val arrow = Ui.tv(act, "›", 16f, Ui.FAINT)
        arrow.setPadding(Ui.dp(act, 8), 0, 0, 0)
        row.addView(arrow)
        return row
    }

    fun refresh() {
        collectValue.text = label(P2Store.collectLevel(act))
    }

    private fun label(level: String): String = when (level) {
        P2Store.COLLECT_OFF -> "关"
        P2Store.COLLECT_ALL -> "全量"
        else -> "只记命中"
    }

    /** 采集级别子页：三选一，选中即写、即返回；写失败不撒谎。 */
    private fun collectPage(): View {
        val box = Ui.col(act)
        box.setBackgroundColor(Ui.BG)
        box.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 16), 0)

        val head = Ui.row(act)
        head.addView(Ui.button(act, "‹ 设置") { act.popOverlay() })
        box.addView(head)

        box.addView(
            Ui.tv(act, "采集级别", 16f, Ui.TEXT, bold = true)
                .also { it.setPadding(0, Ui.dp(act, 14), 0, Ui.dp(act, 4)) },
        )
        box.addView(
            Ui.tv(
                act,
                "决定钩子往事件文件里写多少。「全量」是开发期用的，会记下所有 PackageManager 查询（去重计数，按 5 秒批次落盘）。",
                11f,
                Ui.MUTED,
            ),
        )
        box.addView(Ui.spacer(act, 12))

        val card = Ui.card(act, 2)
        val options = listOf(
            P2Store.COLLECT_OFF to ("关" to "什么都不记，照明弹永远是空的"),
            P2Store.COLLECT_HIT to ("只记命中" to "只记「想看但被藏掉了」的查询（默认）"),
            P2Store.COLLECT_ALL to ("全量" to "所有查询都记：用来分析哪些包被反复问、哪些是噪音"),
        )
        options.forEachIndexed { i, (level, pair) ->
            val (name, desc) = pair
            val cur = P2Store.collectLevel(act) == level
            val r = Ui.row(act)
            r.setPadding(Ui.dp(act, 14), Ui.dp(act, 12), Ui.dp(act, 12), Ui.dp(act, 12))
            r.background = Ui.clickableBackground(act, 10, if (cur) Ui.alpha(Ui.ACCENT, 0x10) else Ui.CARD)
            r.isClickable = true
            r.setOnClickListener {
                val ok = P2Store.setCollectLevel(act, level)
                act.toast(if (ok) "已切到「$name」" else "写入失败：远程 prefs 不可用")
                refresh()
                act.popOverlay()
            }
            val col = Ui.col(act)
            col.addView(Ui.tv(act, name, 13.5f, if (cur) Ui.ACCENT else Ui.TEXT, bold = cur))
            col.addView(Ui.tv(act, desc, 10.5f, Ui.MUTED).also { it.setPadding(0, Ui.dp(act, 2), 0, 0) })
            r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(Ui.tv(act, if (cur) "✓" else "", 15f, Ui.ACCENT))
            card.addView(r)
            if (i != options.lastIndex) card.addView(Ui.divider(act))
        }
        box.addView(card)
        return box
    }
}
