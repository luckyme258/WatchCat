package com.luckyme.watchcat

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * 壳：顶栏 + 内容区 + 四个页签（神隐 / 照明弹 / 应用 / 设置）。
 *
 * 四个 Tab 的职责（0.7.0）：
 *   0 神隐：两个名单（保护 / 风险），默认页；
 *   1 照明弹：谁在什么时候想查什么；
 *   2 应用：权限列表（旧页原样，只换了位置）；
 *   3 设置：日志 / 诊断 / 采集级别，低频入口收进来。
 *
 * 子页（选择器、日志、诊断、详情）统一走 [pushOverlay]：盖在内容区上的一层，返回时先出栈。
 * 返回键按 33+ 的 `OnBackInvokedDispatcher` 注册，**栈空时不注册**——那时让系统按默认行为
 * 退出 App（这也是为什么不能再靠 `onBackPressed`：targetSdk 36 上系统根本不调它）。
 */
class MainActivity : Activity() {

    private lateinit var content: FrameLayout
    private lateinit var overlayHost: FrameLayout
    private lateinit var tabRow: LinearLayout
    private val tabs = ArrayList<TextView>()
    private var identityPill: TextView? = null

    private var apps: AppsScreen? = null
    private var shenyin: ShenyinScreen? = null
    private var flare: FlareScreen? = null
    private var settings: SettingsScreen? = null
    private var current = 0

    private val overlays = ArrayList<View>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawable(ColorDrawable(Ui.BG))

        val rootLayout = Ui.col(this)
        rootLayout.setBackgroundColor(Ui.BG)

        // 顶栏
        val top = Ui.row(this)
        top.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 8))
        val titleCol = Ui.col(this)
        titleCol.addView(Ui.tv(this, "WatchCat", 21f, Ui.TEXT, bold = true))
        val sub = Ui.tv(this, "权限看门狗 · ${BuildConfig.VERSION_NAME}", 11f, Ui.MUTED)
        sub.setPadding(0, Ui.dp(this, 2), 0, 0)
        titleCol.addView(sub)
        top.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val pill = Ui.pill(this, "检测中", Ui.MUTED)
        pill.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5))
        identityPill = pill
        top.addView(pill)
        rootLayout.addView(top)

        val bodyHost = FrameLayout(this)
        content = FrameLayout(this)
        overlayHost = FrameLayout(this)
        bodyHost.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        bodyHost.addView(overlayHost, FrameLayout.LayoutParams(MATCH, MATCH))
        rootLayout.addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 底部页签
        rootLayout.addView(Ui.divider(this))
        tabRow = Ui.row(this, Gravity.CENTER)
        tabRow.setBackgroundColor(0xFF08080A.toInt())
        addTab("神隐")
        addTab("照明弹")
        addTab("应用")
        addTab("设置")
        rootLayout.addView(tabRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 54)))

        setContentView(rootLayout)

        // 系统栏配色必须放在 setContentView 之后：DecorView 此时才存在，
        // 之前拿 window.insetsController 会拿到 null 并抛 NPE（2026-11-21 真机崩过）。
        if (Build.VERSION.SDK_INT >= 30) {
            window.setStatusBarColor(Ui.BG)
            window.setNavigationBarColor(Ui.BG)
            window.insetsController?.setSystemBarsAppearance(
                0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        }

        // 边到边：targetSdk 36 强制 edge-to-edge，内容必须自己让开系统栏。
        // 0.7.0 补上 IME：键盘弹起时把整个内容区抬起来（edge-to-edge 下 adjustResize 不生效）。
        rootLayout.setOnApplyWindowInsetsListener { v, insets ->
            val bars = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } else {
                @Suppress("DEPRECATION")
                android.graphics.Insets.of(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            val ime = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                0
            }
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime))
            insets
        }

        refreshIdentity()
        showTab(0)
    }

    private fun addTab(name: String) {
        val index = tabs.size
        val t = Ui.tv(this, name, 13f, Ui.MUTED)
        t.gravity = Gravity.CENTER
        t.setOnClickListener { showTab(index) }
        tabs.add(t)
        tabRow.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    }

    private fun selectTab(index: Int) {
        tabs.forEachIndexed { i, t ->
            val on = i == index
            t.setTextColor(if (on) Ui.ACCENT else Ui.MUTED)
            t.alpha = if (on) 1f else 0.8f
        }
    }

    fun showTab(index: Int) {
        if (overlays.isNotEmpty()) return
        current = index
        selectTab(index)
        val v: View = when (index) {
            0 -> (shenyin ?: ShenyinScreen(this).also { shenyin = it }).view()
            1 -> (flare ?: FlareScreen(this).also { flare = it }).view()
            2 -> (apps ?: AppsScreen(this).also { apps = it }).view()
            else -> (settings ?: SettingsScreen(this).also { settings = it }).view()
        }
        content.removeAllViews()
        content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        tabEnter(v)
        when (index) {
            0 -> shenyin?.refresh()
            1 -> flare?.refresh()
            2 -> apps?.reload()
            3 -> settings?.refresh()
        }
        // 页面切换时顺手复核一次身份：服务被杀了要当场看见（W10.2）
        refreshIdentity()
    }

    // ---- 子页栈 -------------------------------------------------------------------

    private fun pushOverlayInternal(view: View) {
        overlayHost.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        overlays.add(view)
        overlayEnter(view)
        syncBack()
    }

    fun pushOverlay(view: View) = pushOverlayInternal(view)

    fun popOverlay() {
        if (overlays.isEmpty()) return
        val v = overlays.removeAt(overlays.size - 1)
        v.isClickable = false
        closing++
        overlayExit(v) {
            overlayHost.removeView(v)
            closing--
            syncBack()
        }
        syncBack()
    }

    fun popAllOverlays() {
        while (overlays.isNotEmpty()) {
            val v = overlays.removeAt(overlays.size - 1)
            overlayHost.removeView(v)
        }
        syncBack()
    }

    fun openDetail(pkg: String, uid: Int, label: String) {
        pushOverlayInternal(pushScreenWithBack(DetailScreen(this, pkg, uid, label).view()))
    }

    /** 日志/诊断这类旧整屏页：外面包一层「← 返回」，否则用户只能靠系统返回。 */
    fun pushScreenWithBack(screen: View): View {
        val box = Ui.col(this)
        box.setBackgroundColor(Ui.BG)
        val backRow = Ui.row(this)
        backRow.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), 0)
        backRow.addView(Ui.button(this, "← 返回") { popOverlay() })
        box.addView(backRow)
        box.addView(screen, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return box
    }

    // 返回键：33+ 用注册器；栈空就注销，交给系统退出 App
    private var backRegistered: Any? = null

    /** 正在做退场动画的子页个数：动画期间仍占着返回栈，避免"连按两次返回直接退 App"。 */
    private var closing = 0

    private fun syncBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val d = onBackInvokedDispatcher
        if (overlays.isEmpty() && closing == 0) {
            val old = backRegistered
            if (old is OnBackInvokedCallback) d.unregisterOnBackInvokedCallback(old)
            backRegistered = null
            return
        }
        if (backRegistered != null) return
        if (Build.VERSION.SDK_INT >= 34) {
            val cb = object : android.window.OnBackAnimationCallback {
                override fun onBackStarted(backEvent: android.window.BackEvent) = startDrag()
                override fun onBackProgressed(backEvent: android.window.BackEvent) = dragTo(backEvent.progress)
                override fun onBackCancelled() = settleDrag()
                override fun onBackInvoked() {
                    settleDrag()
                    if (overlays.isNotEmpty()) popOverlay()
                }
            }
            // 平台没有独立的「注册动画回调」入口：把实现了 OnBackAnimationCallback 的实例
            // 交给 registerOnBackInvokedCallback，框架据 instanceof 判定并回放 started/progressed/cancelled。
            d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backRegistered = cb
        } else {
            val cb = OnBackInvokedCallback {
                if (overlays.isNotEmpty()) popOverlay()
            }
            d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backRegistered = cb
        }
    }

    // ---- 动效 ---------------------------------------------------------------------

    private fun animationsOn(): Boolean = try {
        ValueAnimator.areAnimatorsEnabled()
    } catch (t: Throwable) {
        true
    }

    private fun tabEnter(v: View) {
        if (!animationsOn()) return
        v.alpha = 0f
        v.translationY = Ui.dp(this, 8).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(160).start()
    }

    private fun overlayEnter(v: View) {
        if (!animationsOn()) return
        v.alpha = 0f
        v.translationY = Ui.dp(this, 28).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(240).start()
    }

    private fun overlayExit(v: View, done: () -> Unit) {
        if (!animationsOn()) {
            done()
            return
        }
        v.animate().alpha(0f).translationY(Ui.dp(this, 24).toFloat()).setDuration(180).withEndAction(done).start()
    }

    /** 34+ 预测性返回：手指滑多少，页面上移多少（只动最上面那一层）。 */
    private fun topOverlay(): View? = overlays.lastOrNull()

    private fun startDrag() {
        topOverlay()?.let { it.animate().cancel() }
    }

    private fun dragTo(progress: Float) {
        val v = topOverlay() ?: return
        val p = progress.coerceIn(0f, 1f)
        v.translationY = (1f - p) * v.height.toFloat()
        v.alpha = 0.35f + 0.65f * p
    }

    private fun settleDrag() {
        val v = topOverlay() ?: return
        if (!animationsOn()) {
            v.translationY = 0f
            v.alpha = 1f
            return
        }
        v.animate().translationY(0f).alpha(1f).setDuration(140).start()
    }

    @Deprecated("API 30–32 才需要；33+ 由 OnBackInvokedDispatcher 接管")
    override fun onBackPressed() {
        if (overlays.isNotEmpty()) {
            popOverlay()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---- 公共能力 -----------------------------------------------------------------

    fun refreshIdentity() {
        bg {
            val text = Engine.identityText()
            val ok = text.startsWith("root")
            ui {
                // 顶栏胶囊和列表页的身份条是同一份事实，必须同时更新，
                // 否则会出现「顶栏 root、卡片还在检测中」的自相矛盾（2026-11-21 真机见）
                apps?.setIdentity(text, ok)
                identityPill?.let {
                    it.text = if (ok) "root" else "未授权"
                    it.setTextColor(if (ok) Ui.ACCENT else Ui.WARN)
                    it.background = Ui.fill(
                        if (ok) Ui.alpha(Ui.ACCENT, 0x22) else Ui.alpha(Ui.WARN, 0x22),
                        Ui.dp(this, 8),
                        if (ok) Ui.ACCENT else Ui.WARN,
                        Ui.dp(this, 1),
                    )
                }
            }
        }
    }

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    fun bg(block: () -> Unit) {
        Thread { block() }.apply {
            isDaemon = true
            name = "watchcat-bg"
        }.start()
    }

    fun ui(block: () -> Unit) {
        runOnUiThread { block() }
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置/授权弹窗回来后，权限可能已经变了：一律重新校验，不吃启动时的缓存
        refreshIdentity()
        when (current) {
            0 -> if (overlays.isEmpty()) shenyin?.refresh()
            1 -> if (overlays.isEmpty()) flare?.refresh()
            2 -> if (overlays.isEmpty()) apps?.reload()
        }
    }

    private companion object {
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
