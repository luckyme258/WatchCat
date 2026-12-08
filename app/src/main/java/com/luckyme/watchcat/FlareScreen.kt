package com.luckyme.watchcat

import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「照明弹」页：谁在什么时候想查什么。
 *
 * 数据只有一种来源：钩子写在风险应用 `cache/.tmp_journal` 里的即时行，归集时立刻抄进
 * 我们自己的 `files/ev/<pkg>.jsonl` 并把源文件清空（[P2Device.eventsBatch]），所以
 * 对方目录里不留长期记录。**打开页面才刷新**，不是常驻监听；
 * "发生即提醒"是 WC-02，不在这一页。
 *
 * 三个 chip 是同一份日志的三种排法：
 *   · 全部：时间流水（默认）；
 *   · 风险应用：按"查的人"聚合，行 = 应用 + 查了 N 次 / M 个不同包 + 是否枚举扫描；
 *   · 保护应用：按"被查的人"聚合，行 = 保护应用 + 被 N 个应用查过 M 次。
 *
 * 每一条都是"想看但没看到"（命中保护名单）——钩子只挂 `PackageManager`，
 * 它只能知道"查了哪个包"，不知道"读了通讯录"。这一点必须在页面上说清，别让人误解。
 */
class FlareScreen(private val act: MainActivity) {

    private enum class Tab { ALL, CALLER, TARGET }

    private val root = Ui.col(act)
    private val list = ListView(act)
    private val adapter = FlareAdapter()
    private val summary = Ui.tv(act, "读取中…", 12f, Ui.MUTED)
    private val empty = Ui.tv(act, "还没有应用来翻过", 12.5f, Ui.FAINT)
    private var chips: List<TextView> = emptyList()

    private var tab = Tab.ALL
    private var events: List<Events.Event> = emptyList()
    private var rows: List<Row> = emptyList()

    private sealed class Row {
        data class Caller(val d: Events.ByCaller) : Row()
        data class Target(val d: Events.ByTarget) : Row()
        data class Item(val e: Events.Event) : Row()
    }

    init {
        build()
        refresh()
    }

    fun view(): View = root

    private fun build() {
        root.setBackgroundColor(Ui.BG)
        root.setPadding(Ui.dp(act, 16), Ui.dp(act, 8), Ui.dp(act, 16), 0)

        root.addView(Ui.tv(act, "照明弹", 20f, Ui.TEXT, bold = true))
        summary.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 6))
        root.addView(summary)

        val chipRow = Ui.row(act)
        chips = listOf(
            Ui.chip(act, "全部", true) { tab = Tab.ALL; render() },
            Ui.chip(act, "风险应用", false, Ui.WARN) { tab = Tab.CALLER; render() },
            Ui.chip(act, "保护应用", false) { tab = Tab.TARGET; render() },
        )
        chips.forEachIndexed { i, c ->
            if (i > 0) {
                val gap = View(act)
                gap.layoutParams = LinearLayout.LayoutParams(Ui.dp(act, 8), 1)
                chipRow.addView(gap)
            }
            chipRow.addView(c)
        }
        chipRow.setPadding(0, Ui.dp(act, 8), 0, Ui.dp(act, 8))
        root.addView(chipRow)

        empty.setPadding(0, Ui.dp(act, 18), 0, 0)
        root.addView(empty)

        list.divider = null
        list.dividerHeight = Ui.dp(act, 1)
        list.setPadding(0, 0, 0, Ui.dp(act, 8))
        list.clipToPadding = false
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val foot = Ui.tv(act, "只保留最近 7 天 · 记录在你自己手机上，不上传", 10.5f, Ui.FAINT)
        foot.setPadding(0, Ui.dp(act, 6), 0, Ui.dp(act, 10))
        root.addView(foot)
    }

    fun refresh() {
        summary.text = "读取中…"
        act.bg {
            val risk = runCatching { P2Device.riskList() }.getOrNull()
            val batch = if (risk == null) emptyMap() else runCatching { P2Device.eventsBatch(act, risk) }.getOrDefault(emptyMap())
            val all = ArrayList<Events.Event>()
            for (lines in batch.values) all.addAll(Events.parseAll(lines))
            val now = System.currentTimeMillis()
            val kept = Events.withinDays(all, now).sortedByDescending { it.ts }
            act.ui {
                events = kept
                render()
                renderSummary(risk == null, kept, now)
            }
        }
    }

    private fun renderSummary(unknown: Boolean, list: List<Events.Event>, now: Long) {
        if (unknown) {
            summary.text = "框架未连接，读不到风险名单"
            summary.setTextColor(Ui.WARN)
            return
        }
        val today = list.filter { sameDay(it.ts, now) && it.hit }
        val callers = today.map { it.caller }.toSet()
        val listed = today.filter { !it.rom }
        val romHits = today.filter { it.rom }
        val targets = listed.map { it.target }.toSet()
        summary.setTextColor(if (today.isEmpty()) Ui.MUTED else Ui.TEXT)
        summary.text = when {
            today.isEmpty() -> "今天还没有应用来翻过"
            targets.isEmpty() -> "今天 ${callers.size} 个风险应用查了 ${today.sumOf { it.n }} 次，撞的全是 ROM 自带应用（不占保护名单）"
            else -> "今天 ${callers.size} 个风险应用查了 ${listed.sumOf { it.n }} 次，涉及 ${targets.size} 个保护应用" +
                if (romHits.isNotEmpty()) "，另有 ${romHits.sumOf { it.n }} 次撞的是 ROM 自带应用" else ""
        }
    }

    private fun render() {
        rows = when (tab) {
            Tab.ALL -> Events.timeline(events).map { Row.Item(it) }
            Tab.CALLER -> Events.byCaller(events).map { Row.Caller(it) }
            Tab.TARGET -> Events.byTarget(events).map { Row.Target(it) }
        }
        chips.forEachIndexed { i, c ->
            val on = i == tabIndex(tab)
            val tone = if (i == 1) Ui.WARN else Ui.ACCENT
            c.setTextColor(if (on) tone else Ui.MUTED)
            c.background = Ui.fill(
                if (on) Ui.alpha(tone, 0x26) else Ui.CARD_ALT,
                Ui.dp(act, 9),
                if (on) tone else Ui.STROKE,
                Ui.dp(act, 1),
            )
        }
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun tabIndex(t: Tab): Int = when (t) {
        Tab.ALL -> 0
        Tab.CALLER -> 1
        Tab.TARGET -> 2
    }

    private fun labelOf(pkg: String): String = runCatching {
        act.packageManager.getApplicationLabel(act.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun timeOf(ts: Long): String {
        val f = if (sameDay(ts, System.currentTimeMillis())) "HH:mm" else "MM-dd HH:mm"
        return runCatching { SimpleDateFormat(f, Locale.CHINA).format(Date(ts)) }.getOrDefault("")
    }

    private fun sameDay(a: Long, b: Long): Boolean {
        val fa = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        return fa.format(Date(a)) == fa.format(Date(b))
    }

    private fun icon(pkg: String): Drawable? =
        runCatching { act.packageManager.getApplicationIcon(pkg) }.getOrNull()

    private fun openDetail(title: String, body: List<String>) {
        val box = Ui.col(act)
        box.setBackgroundColor(Ui.BG)
        box.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 16), 0)

        val head = Ui.row(act)
        head.addView(Ui.button(act, "‹ 照明弹") { act.popOverlay() })
        box.addView(head)

        val scroll = android.widget.ScrollView(act)
        val col = Ui.col(act)
        col.setPadding(0, Ui.dp(act, 12), 0, Ui.dp(act, 20))
        col.addView(Ui.tv(act, title, 16f, Ui.TEXT, bold = true))
        val card = Ui.card(act)
        card.setPadding(Ui.dp(act, 14), Ui.dp(act, 10), Ui.dp(act, 14), Ui.dp(act, 10))
        body.forEachIndexed { i, line ->
            val t = Ui.tv(act, line, 12f, if (i == 0) Ui.TEXT else Ui.MUTED)
            if (i > 0) t.setPadding(0, Ui.dp(act, 8), 0, 0)
            card.addView(t)
        }
        val cw = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        cw.topMargin = Ui.dp(act, 10)
        col.addView(card, cw)
        scroll.addView(col)
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        act.pushOverlay(box)
    }

    private inner class FlareAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val r = rows[position]
            val row = Ui.row(act)
            row.setPadding(Ui.dp(act, 6), Ui.dp(act, 10), Ui.dp(act, 6), Ui.dp(act, 10))
            row.background = Ui.clickableBackground(act, 12, Ui.CARD)
            row.isClickable = true

            val pkg: String
            val title: String
            val sub: String
            val time: String
            when (r) {
                is Row.Caller -> {
                    pkg = r.d.caller
                    title = labelOf(pkg)
                    sub = "今天查了 ${r.d.times} 次 · ${r.d.targets.size} 个不同的包" +
                        if (r.d.scanned) " · 枚举扫描" else ""
                    time = timeOf(r.d.lastTs)
                    row.setOnClickListener {
                        openDetail(
                            title,
                            listOf(
                                "查了 ${r.d.times} 次，涉及 ${r.d.targets.size} 个被藏的应用",
                                "方法：" + r.d.methods.entries.sortedByDescending { it.value }
                                    .joinToString("、") { "${it.key} ×${it.value}" },
                                "被查的包：" + r.d.targets.take(12).joinToString("、") { labelOf(it) } +
                                    if (r.d.targets.size > 12) " 等 ${r.d.targets.size} 个" else "",
                                if (r.d.scanned) "包含枚举扫描：它在找同类应用，不只是确认单个包" else "只有单点确认：它在确认某个包在不在",
                            ),
                        )
                    }
                }
                is Row.Target -> {
                    pkg = r.d.target
                    title = labelOf(pkg)
                    sub = "被 ${r.d.callers.size} 个应用查过 ${r.d.times} 次"
                    time = timeOf(r.d.lastTs)
                    row.setOnClickListener {
                        openDetail(
                            title,
                            listOf(
                                "被 ${r.d.callers.size} 个应用查过 ${r.d.times} 次",
                                "方法：" + r.d.methods.entries.sortedByDescending { it.value }
                                    .joinToString("、") { "${it.key} ×${it.value}" },
                                "首次：${timeOf(r.d.firstTs)}　最近：${timeOf(r.d.lastTs)}",
                                "查它的应用：" + r.d.callers.joinToString("、") { labelOf(it) },
                            ),
                        )
                    }
                }
                is Row.Item -> {
                    pkg = r.e.caller
                    title = labelOf(pkg) + " → " + labelOf(r.e.target)
                    sub = r.e.api + " · " + actName(r.e.act) + if (r.e.kind == "scan") " · 枚举扫描" else " · 单点确认" +
                        if (r.e.rom) " · ROM 自带" else ""
                    time = timeOf(r.e.ts)
                    row.setOnClickListener {
                        openDetail(
                            localeTitle(r.e),
                            listOf(
                                "时间：${timeOf(r.e.ts)}　次数：${r.e.n}",
                                "调用方：${labelOf(r.e.caller)}（${r.e.caller}）",
                                "被查：${labelOf(r.e.target)}（${r.e.target}）",
                                "方法：${r.e.api}　" + (if (r.e.kind == "scan") "枚举扫描" else "单点确认"),
                                "被挡原因：" + (if (r.e.rom) "ROM 自带应用 · 系统默认隐藏层挡的" else "你的保护名单"),
                                "结果：${actName(r.e.act)}",
                            ),
                        )
                    }
                }
            }

            val img = ImageView(act)
            img.setImageDrawable(icon(pkg))
            val ilp = LinearLayout.LayoutParams(Ui.dp(act, 36), Ui.dp(act, 36))
            ilp.rightMargin = Ui.dp(act, 10)
            row.addView(img, ilp)

            val col = Ui.col(act)
            col.addView(Ui.tv(act, title, 13.5f, Ui.TEXT, bold = true))
            val s = Ui.tv(act, sub, 10.5f, Ui.MUTED)
            s.setPadding(0, Ui.dp(act, 2), 0, 0)
            col.addView(s)
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val t = Ui.tv(act, time, 10.5f, Ui.FAINT)
            row.addView(t)
            val arrow = Ui.tv(act, "›", 15f, Ui.FAINT)
            arrow.setPadding(Ui.dp(act, 6), 0, 0, 0)
            row.addView(arrow)

            row.layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return row
        }
    }

    private fun localeTitle(e: Events.Event): String = labelOf(e.caller) + " 想看 " + labelOf(e.target)

    private fun actName(act: String): String = when (act) {
        "nnf" -> "查不到（抛 NameNotFound）"
        "iae" -> "查不到（抛 IllegalArgument）"
        "null" -> "查不到（返回 null）"
        "filter" -> "从列表里被剔掉"
        "allow" -> "看到了（未命中保护名单）"
        else -> act
    }
}
