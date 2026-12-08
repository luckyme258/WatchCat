package com.luckyme.watchcat

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.luckyme.watchcat.xposed.PkgPolicy

/**
 * 「神隐」页（0.7.0 的默认页，也是整个功能的主入口）。
 *
 * 三个方块，没有开关：
 *   · 保护名单 —— 不想被别人看见的应用（落 `hideList`）；
 *   · 风险名单 —— 会去翻你手机装了什么的应用（落框架 scope）；
 *   · 系统默认隐藏 —— ROM 自带包（`org.lineageos.*` 等），默认挡着，可逐个放开（落 `unrom`，0.7.2）。
 *
 * 保护名单与风险名单都非空才生效；系统默认隐藏跟着保护名单一起生效。状态行把这件事写成人话，
 * 因为"我明明配了为什么没效果"是这类工具最常见的误解。
 */
class ShenyinScreen(private val act: MainActivity) {

    private val root = Ui.col(act)
    private val protectCount = Ui.tv(act, "0 个", 13f, Ui.MUTED, bold = true)
    private val riskCount = Ui.tv(act, "0 个", 13f, Ui.MUTED, bold = true)
    private val romCount = Ui.tv(act, "0 个", 13f, Ui.MUTED, bold = true)
    private val statusText = Ui.tv(act, "", 12.5f, Ui.MUTED)
    private val subHint = Ui.tv(act, "", 11f, Ui.FAINT)

    private var hide: Set<String> = emptySet()
    private var risk: Set<String> = emptySet()
    /** ROM 特征包全集（这台机器上真实装着的）。 */
    private var romAll: Set<String> = emptySet()
    /** ROM 例外名单：用户逐个放开的。 */
    private var unrom: Set<String> = emptySet()
    private var romLayerOn = true
    private var loaded = false

    init {
        build()
        refresh()
    }

    fun view(): View = root

    private fun build() {
        root.setBackgroundColor(Ui.BG)
        root.setPadding(Ui.dp(act, 16), Ui.dp(act, 10), Ui.dp(act, 16), 0)

        val scroll = android.widget.ScrollView(act)
        val body = Ui.col(act)
        body.setPadding(0, 0, 0, Ui.dp(act, 20))
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val head = Ui.col(act)
        head.addView(Ui.tv(act, "神隐", 20f, Ui.TEXT, bold = true))
        head.addView(
            Ui.tv(act, "不让别人翻你的应用列表", 11.5f, Ui.MUTED)
                .also { it.setPadding(0, Ui.dp(act, 4), 0, 0) },
        )
        body.addView(head)
        body.addView(Ui.spacer(act, 16))

        body.addView(block("保护名单", "不想被别人看见的应用", protectCount, PickerScreen.Mode.PROTECT))
        body.addView(Ui.spacer(act, 10))
        body.addView(block("风险名单", "会去翻你手机装了什么的应用", riskCount, PickerScreen.Mode.RISK))
        body.addView(Ui.spacer(act, 10))
        body.addView(block("系统默认隐藏", "ROM 自带应用 · 默认挡着，可逐个放开", romCount, PickerScreen.Mode.ROM))

        body.addView(Ui.spacer(act, 14))
        statusText.setPadding(0, 0, 0, 0)
        body.addView(statusText)
        subHint.setPadding(0, Ui.dp(act, 4), 0, 0)
        body.addView(subHint)
        body.addView(Ui.spacer(act, 16))

        val note = Ui.card(act)
        note.addView(
            Ui.tv(act, "范围说明", 12.5f, Ui.TEXT, bold = true),
        )
        note.addView(
            Ui.tv(
                act,
                "保护只对风险名单里的应用生效：只有它们看不到保护名单，其他应用完全不受影响。\n" +
                    "名单改完后，正在运行的风险应用要重启一次才会生效。",
                11f,
                Ui.MUTED,
            ).also { it.setPadding(0, Ui.dp(act, 6), 0, 0) },
        )
        body.addView(note)
    }

    /** 一个可点的方块：左标题 + 副标题，右数字 + 箭头。 */
    private fun block(title: String, sub: String, count: TextView, mode: PickerScreen.Mode): View {
        val card = Ui.card(act, 16)
        card.background = Ui.clickableBackground(act, 16, Ui.CARD)
        card.isClickable = true
        card.setOnClickListener { openPicker(mode) }

        val row = Ui.row(act)
        val col = Ui.col(act)
        col.addView(Ui.tv(act, title, 15.5f, Ui.TEXT, bold = true))
        col.addView(
            Ui.tv(act, sub, 11f, Ui.MUTED).also { it.setPadding(0, Ui.dp(act, 3), 0, 0) },
        )
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        count.setTextColor(Ui.TEXT)
        row.addView(count)
        val arrow = Ui.tv(act, "›", 18f, Ui.FAINT)
        arrow.setPadding(Ui.dp(act, 8), 0, 0, 0)
        row.addView(arrow)
        card.addView(row)
        return card
    }

    private fun openPicker(mode: PickerScreen.Mode) {
        val selected = when (mode) {
            PickerScreen.Mode.PROTECT -> hide
            PickerScreen.Mode.RISK -> risk
            PickerScreen.Mode.ROM -> if (romLayerOn) romAll - unrom else emptySet()
        }
        val picker = PickerScreen(act, mode, selected) { picked -> apply(mode, picked) }
        act.pushOverlay(picker.view())
    }

    fun refresh() {
        act.bg {
            val h = runCatching { P2Store.hideSet(act) }.getOrDefault(emptySet())
            val u = runCatching { P2Store.unromSet(act) }.getOrDefault(emptySet())
            val romFlag = runCatching { P2Store.readScheme(act)?.rom }.getOrNull() ?: true
            val all = runCatching {
                act.packageManager.getInstalledApplications(0)
                    .map { it.packageName }
                    .filter { PkgPolicy.isRomFeature(it) }
                    .toSet()
            }.getOrDefault(emptySet())
            val r = runCatching { P2Device.riskList() }.getOrNull()
            act.ui {
                hide = h
                unrom = u
                romLayerOn = romFlag
                romAll = all
                loaded = true
                if (r != null) risk = r.toSet()
                renderCounts()
                renderStatus()
            }
        }
    }

    private fun renderCounts() {
        countIn(protectCount, hide.size)
        countIn(riskCount, risk.size)
        countIn(romCount, if (romLayerOn) (romAll - unrom).size else 0)
    }

    /** 数字变了才做一次轻微强调（§10），不做滚动计数。 */
    private fun countIn(tv: TextView, n: Int) {
        val old = tv.text.toString()
        tv.text = "$n 个"
        if (old == "$n 个" || n == 0) return
        try {
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
            tv.animate().scaleX(1.06f).scaleY(1.06f).setDuration(70)
                .withEndAction { tv.animate().scaleX(1f).scaleY(1f).setDuration(70).start() }
                .start()
        } catch (t: Throwable) {
            // 动画失败不影响数字
        }
    }

    private fun renderStatus() {
        val romNote = if (romLayerOn && unrom.isNotEmpty()) "（ROM 自带里放开了 ${unrom.size} 个）" else ""
        when {
            hide.isEmpty() -> {
                statusText.text = "还没有保护名单，什么都没藏${if (romLayerOn) "（ROM 默认隐藏也跟着不生效）" else ""}"
                statusText.setTextColor(Ui.MUTED)
                subHint.text = ""
            }
            risk.isEmpty() -> {
                statusText.text = "保护名单已存好，但没选风险应用 → 现在不会生效"
                statusText.setTextColor(Ui.WARN)
                subHint.text = ""
            }
            else -> {
                val romPart = if (romLayerOn) " · 另挡 ${(romAll - unrom).size} 个 ROM 自带" else ""
                statusText.text = "已生效 · ${risk.size} 个风险应用看不到 ${hide.size} 个保护应用$romPart$romNote"
                statusText.setTextColor(Ui.ACCENT)
                subHint.text = "正在运行的风险应用需重启后生效"
            }
        }
    }

    /** 保存：先算互斥，再各自落库（保护=hideList，风险=scope，ROM 例外=unrom）。失败要把失败原因说到脸上。 */
    private fun apply(mode: PickerScreen.Mode, picked: Set<String>) {
        act.bg {
            val curHide = runCatching { P2Store.hideSet(act) }.getOrDefault(emptySet())
            val curUnrom = runCatching { P2Store.unromSet(act) }.getOrDefault(emptySet())
            val curRisk = runCatching { P2Device.riskList() }.getOrNull()?.toSet()
            val msgs = ArrayList<String>()

            if (mode == PickerScreen.Mode.ROM) {
                // 勾上＝继续隐藏，取消勾＝放开。放开集合 = 全集 - 勾上的
                val nextUnrom = (romAll - picked)
                val save = P2Store.saveScheme(act, curHide, rom = romLayerOn, unrom = nextUnrom)
                msgs.add(
                    if (!save.ok) save.msg
                    else "已保存：默认隐藏 ${picked.size} 个 · 放开 ${nextUnrom.size} 个",
                )
                act.ui { act.toast(msgs.joinToString(" · ")); refresh() }
                return@bg
            }

            if (mode == PickerScreen.Mode.PROTECT) {
                // 互斥：这次加进保护名单的包，如果原本在风险名单里，必须移出去
                val overlap = picked.filter { it in (curRisk ?: emptySet()) }.toSet()
                // rom/unrom 原样带回去：改保护名单不该顺手把 ROM 例外清空
                val save = P2Store.saveScheme(act, picked, rom = romLayerOn, unrom = curUnrom)
                msgs.add(save.msg)
                if (overlap.isNotEmpty()) {
                    msgs.add("已从风险名单移除 ${overlap.size} 个")
                    if (curRisk != null) {
                        msgs.add(P2Device.setScope(curRisk - picked).msg)
                    } else {
                        msgs.add("框架未连接，风险名单的互斥没有执行（下次保存风险名单时会覆盖）")
                    }
                }
            } else {
                // 互斥：这次选进风险名单的包，如果原本在保护名单里，必须移出去
                val overlap = picked.filter { it in curHide }.toSet()
                val save = P2Store.saveScheme(act, curHide - overlap, rom = romLayerOn, unrom = curUnrom)
                msgs.add(if (overlap.isEmpty()) "保护名单未变" else "已从保护名单移除 ${overlap.size} 个")
                if (!save.ok) msgs.add(save.msg)
                msgs.add(P2Device.setScope(picked).msg)
            }

            act.ui {
                act.toast(msgs.filter { it.isNotEmpty() }.joinToString(" · "))
                refresh()
            }
        }
    }
}
