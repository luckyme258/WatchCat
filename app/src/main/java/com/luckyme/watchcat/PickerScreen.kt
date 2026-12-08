package com.luckyme.watchcat

import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.luckyme.watchcat.xposed.PkgPolicy

/**
 * 名单选择器（保护名单 / 风险名单 / ROM 默认隐藏共用一套）。
 *
 * 规则（§5）：
 *   1. 整行点击切换勾选，不要求点中小方块；
 *   2. 已入选的默认勾上；取消 = 移出，确定时统一提交；
 *   3. 「系统应用」开关默认关（ROM 模式没有这个开关，那一层全是系统包）；
 *   4. 保护名单不硬禁任何应用，桌面/输入法/WebView 只给橙字提示；
 *   5. 风险名单硬禁三类：`system`（内部项，不出现）、当前桌面、`uid<10000`；
 *   6. 两个名单互斥（由 [ShenyinScreen] 在保存时执行）；
 *   7. 确定 → 回神隐页，数字更新，弹状态提示；
 *   8. 返回 = 直接关，丢弃草稿，不弹确认。
 *
 * 0.7.2 起多了第三种 [Mode.ROM]：**勾上 = 继续默认隐藏，取消勾 = 把这个 ROM 包放开（写进 `unrom`）**。
 * 它不做互斥：ROM 例外名单只描述"这一层要不要挡这个包"，跟保护名单是两回事。
 */
class PickerScreen(
    private val act: MainActivity,
    private val mode: Mode,
    initial: Set<String>,
    private val onConfirm: (Set<String>) -> Unit,
) {

    enum class Mode { PROTECT, RISK, ROM }

    private val root = Ui.col(act)
    private val list = ListView(act)
    private val adapter = PickerAdapter()
    private val selected = HashSet<String>(initial)
    private val pickedText = Ui.tv(act, "", 12f, Ui.MUTED, bold = true)
    private val emptyText = Ui.tv(act, "正在读取应用列表…", 12f, Ui.MUTED)
    private val confirmBtn: TextView

    private var all: List<Entry> = emptyList()
    private var shown: List<Entry> = emptyList()
    private var showSystem = false
    private var query = ""
    private val iconCache = HashMap<String, Drawable?>()
    private var home: String? = null
    private var ime: String? = null
    private var web: String? = null

    data class Entry(
        val pkg: String,
        val label: String,
        val uid: Int,
        val system: Boolean,
        /** 不能选的原因；null = 可选。风险名单的硬禁落在这里。 */
        val blocked: String?,
        /** 能选但要提醒的一句（保护名单的橙字提示）。 */
        val warn: String?,
    )

    init {
        confirmBtn = Ui.button(act, "确定", primary = true) { confirm() }
        build()
        load()
    }

    fun view(): View = root

    private fun build() {
        root.setBackgroundColor(Ui.BG)
        root.setPadding(Ui.dp(act, 16), Ui.dp(act, 8), Ui.dp(act, 16), 0)

        val head = Ui.row(act)
        head.addView(Ui.button(act, "‹ 神隐") { act.popOverlay() })
        val title = Ui.tv(
            act,
            when (mode) {
                Mode.PROTECT -> "加入保护名单"
                Mode.RISK -> "选择风险应用"
                Mode.ROM -> "默认隐藏的系统应用"
            },
            16f,
            Ui.TEXT,
            bold = true,
        )
        title.setPadding(Ui.dp(act, 10), 0, 0, 0)
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pickedText.setTextColor(Ui.ACCENT)
        head.addView(pickedText)
        root.addView(head)
        root.addView(Ui.spacer(act, 10))

        val search = EditText(act)
        search.hint = "搜索应用名 / 包名"
        search.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        search.setTextColor(Ui.TEXT)
        search.setHintTextColor(Ui.FAINT)
        search.setSingleLine(true)
        search.background = Ui.fill(Ui.CARD_ALT, Ui.dp(act, 12), Ui.STROKE, Ui.dp(act, 1))
        search.setPadding(Ui.dp(act, 12), Ui.dp(act, 9), Ui.dp(act, 12), Ui.dp(act, 9))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter()
            }
        })
        root.addView(search)
        root.addView(Ui.spacer(act, 8))

        val filterRow = Ui.row(act)
        if (mode == Mode.ROM) {
            filterRow.addView(
                Ui.tv(act, "勾上＝继续隐藏，取消勾＝放开给风险应用", 11.5f, Ui.MUTED),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            root.addView(filterRow)
        } else {
            filterRow.addView(Ui.tv(act, "系统应用", 11.5f, Ui.MUTED), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            filterRow.addView(Ui.switchView(act, showSystem) {
                showSystem = it
                applyFilter()
            })
            root.addView(filterRow)
        }
        root.addView(Ui.spacer(act, 4))

        emptyText.setPadding(0, Ui.dp(act, 6), 0, 0)
        root.addView(emptyText)

        list.divider = null
        list.dividerHeight = Ui.dp(act, 1)
        list.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 8))
        list.clipToPadding = false
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(Ui.divider(act))
        val bottom = Ui.col(act)
        bottom.setPadding(0, Ui.dp(act, 10), 0, Ui.dp(act, 12))
        bottom.addView(confirmBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(act, 44)))
        val hint = Ui.tv(
            act,
            if (mode == Mode.ROM) "放开后对风险应用可见；正在运行的需重启该应用生效"
            else "正在运行的风险应用需重启后生效",
            10.5f,
            Ui.FAINT,
        )
        hint.gravity = Gravity.CENTER
        hint.setPadding(0, Ui.dp(act, 6), 0, 0)
        bottom.addView(hint)
        root.addView(bottom)

        updatePicked()
    }

    private fun updatePicked() {
        if (mode == Mode.ROM) {
            val total = all.size
            pickedText.text = "隐藏 ${selected.size} / 放开 ${(total - selected.size).coerceAtLeast(0)}"
            confirmBtn.text = "确定（隐藏 ${selected.size}）"
        } else {
            pickedText.text = "已选 ${selected.size} 个"
            confirmBtn.text = "确定（${selected.size}）"
        }
        confirmBtn.setTextColor(if (selected.isEmpty() && mode != Mode.ROM) Ui.MUTED else Ui.ACCENT)
    }

    private fun load() {
        act.bg {
            val pm = act.packageManager
            val h = PolicyGuard.currentHome(act)
            val i = PolicyGuard.currentIme(act)
            val w = PolicyGuard.currentWeb(act)
            val selfPkg = act.packageName
            val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            val rows = ArrayList<Entry>(apps.size)
            for (ai in apps) {
                val pkg = ai.packageName
                if (pkg == selfPkg || pkg == "system") continue
                if (mode == Mode.ROM && !PkgPolicy.isRomFeature(pkg)) continue
                val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg)
                val blocked = when {
                    mode == Mode.RISK && pkg == h -> "当前桌面 · 保护应用的图标会从桌面消失"
                    mode == Mode.RISK && ai.uid < 10000 -> "系统骨架（uid ${ai.uid}）· 注入系统应用不生效"
                    else -> null
                }
                val warn = when (mode) {
                    Mode.PROTECT -> when {
                        pkg == h -> "当前桌面 · 藏了它，桌面上看不到这些应用图标"
                        pkg == i -> "当前输入法 · 藏了它，风险应用里可能没有键盘"
                        pkg == w -> "当前 WebView · 藏了它，内嵌网页可能打不开"
                        else -> null
                    }
                    Mode.ROM -> if (pkg == h) "当前桌面 · 放开它，风险应用能直接看到桌面包名" else null
                    else -> null
                }
                rows += Entry(pkg, label, ai.uid, system, blocked, warn)
            }
            val sorted = rows.sortedWith(compareBy({ it.system }, { it.label.lowercase() }))
            act.ui {
                all = sorted
                home = h; ime = i; web = w
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val q = query
        shown = all.filter { e ->
            (mode == Mode.ROM || showSystem || !e.system) &&
                (q.isEmpty() || e.label.lowercase().contains(q) || e.pkg.lowercase().contains(q))
        }
        emptyText.text = when {
            all.isEmpty() && mode == Mode.ROM -> "本机没有 ROM 自带应用（这一层只认 LineageOS 的包名）"
            all.isEmpty() -> "正在读取应用列表…"
            shown.isEmpty() && !query.isEmpty() -> "没有匹配「$query」的应用"
            shown.isEmpty() -> "当前开关下没有可显示的应用"
            else -> ""
        }
        emptyText.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun toggle(e: Entry) {
        if (e.blocked != null) return
        if (!selected.remove(e.pkg)) selected.add(e.pkg)
        updatePicked()
        adapter.notifyDataSetChanged()
    }

    private fun confirm() {
        val picked = selected.toSet()
        act.popOverlay()
        onConfirm(picked)
    }

    private fun icon(pkg: String): Drawable? {
        if (iconCache.containsKey(pkg)) return iconCache[pkg]
        val d = runCatching { act.packageManager.getApplicationIcon(pkg) }.getOrNull()
        iconCache[pkg] = d
        return d
    }

    private inner class PickerAdapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val e = shown[position]
            val on = e.pkg in selected
            val usable = e.blocked == null

            val row = Ui.row(act)
            row.setPadding(Ui.dp(act, 8), Ui.dp(act, 9), Ui.dp(act, 8), Ui.dp(act, 9))
            if (usable) {
                row.background = Ui.clickableBackground(act, 12, if (on) Ui.alpha(Ui.ACCENT, 0x12) else Ui.CARD)
                row.isClickable = true
                row.setOnClickListener { toggle(e) }
            } else {
                row.background = Ui.fill(Ui.CARD, Ui.dp(act, 12))
                row.alpha = 0.5f
            }

            val box = Ui.tv(act, if (on) "☑" else "☐", 20f, if (on) Ui.ACCENT else Ui.FAINT)
            val blp = LinearLayout.LayoutParams(Ui.dp(act, 28), ViewGroup.LayoutParams.WRAP_CONTENT)
            blp.rightMargin = Ui.dp(act, 4)
            row.addView(box, blp)

            val img = ImageView(act)
            img.setImageDrawable(icon(e.pkg))
            val ilp = LinearLayout.LayoutParams(Ui.dp(act, 34), Ui.dp(act, 34))
            ilp.rightMargin = Ui.dp(act, 10)
            row.addView(img, ilp)

            val col = Ui.col(act)
            col.addView(Ui.tv(act, e.label, 14f, Ui.TEXT))
            val sub = Ui.tv(act, e.pkg, 10.5f, Ui.FAINT)
            sub.setPadding(0, Ui.dp(act, 2), 0, 0)
            col.addView(sub)
            val note = e.blocked ?: e.warn
            if (note != null) {
                val n = Ui.tv(act, note, 10.5f, if (e.blocked != null) Ui.MUTED else Ui.WARN)
                n.setPadding(0, Ui.dp(act, 3), 0, 0)
                col.addView(n)
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (e.system) row.addView(Ui.pill(act, "系统", Ui.FAINT))

            row.layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return row
        }
    }
}
