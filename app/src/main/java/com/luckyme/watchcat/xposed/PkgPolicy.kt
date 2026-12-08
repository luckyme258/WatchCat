package com.luckyme.watchcat.xposed

/**
 * 应用列表判定层（P2）。
 *
 * 与 [ClipPolicy] 同一套纪律：**这个文件不许出现任何 android.* / java.io 引用**，
 * 判定必须能在 CI 的纯 JVM 单测里直接跑（L16.2.1）。
 *
 * 0.7.0 起模型只剩**一份保护名单**（落 `hideList`）。"对谁生效"由框架 scope 决定——
 * 钩子只装在风险名单里的进程里，所以"保护范围只到风险名单"这件事是**结构性**的，
 * 不靠这个文件判断，也不需要在文本里写第二份名单。
 *
 * 格式（一行一条，`#` 注释，未知键忽略）：
 *
 * ```
 * version=1
 * armed=yes                       # 必须显式写 yes；缺省=不启用（L10.1 默认不生效）
 * mode=hide                       # 0.7.0 只写 hide；旧文本的 show 已无意义，解析时忽略
 * hide=com.a,com.b                # 保护名单
 * rom=yes                         # 内建 ROM 特征包层（org.lineageos.* 等），缺省=关
 * bootId=<历史字段，只做诊断>       # 不参与任何判定
 * keep.home/keep.ime/keep.web     # 0.6.0 的旧键，解析时直接忽略，不报错
 * ```
 *
 * 设计取舍：
 *   · **默认全可见**：没有策略、策略坏掉、`armed` 不是显式 yes，一律不隐藏（L10.4 fail-open）。
 *   · **名单非空即长期生效**：不再有"换一次开机就失效"的闸门（0.6.1 起）。
 *   · **没有白名单模式**：`show` 与"只看基础"整套在 0.7.0 被删。白名单要求"基础可见集必须完整"，
 *     那套完整性闸是 0.5.x 的补丁，代价是用户一升级就整份不生效；新模型不做这件事。
 *   · **系统身份与自身永不隐藏**：调用者自己的包、自身 uid 下的包、uid<10000 的系统应用、
 *     `android` 包，一律放行——这四条是"隐藏"功能的自杀保护。
 *   · **不再保护桌面/输入法/WebView**：0.6.0 的 `keep.*` 是"怕藏掉唯一桌面/输入法"的补丁，
 *     但隐藏只发生在风险应用进程里，而当前桌面在风险名单里是**硬禁**的，输入法/WebView 用户
 *     真要加进保护名单也应该是他们的选择（顶多给一句橙字提示）。判定层不再替用户做这个决定。
 */
object PkgPolicy {

    /**
     * ROM 特征包（当前只认 LineageOS，因为主力机就是 LOS；别的 ROM 没实测过，不写进来假装支持）。
     *
     * 判定用"前缀 + 两个精确名"，不用固定清单：LOS 的包有 `org.lineageos.updater` 这种用户
     * 可见应用，也有 `org.lineageos.settingsoverlay.fuxi` 这种每台设备都不一样的 overlay，
     * 清单维护不过来；而按前缀扫 `org.lineageos.` 是风控最常见的写法，正好一并挡掉。
     */
    private val ROM_NAME_PREFIXES = listOf("org.lineageos.")
    private val ROM_NAME_EXACT = setOf("lineageos.platform", "android.overlay.lineage")

    /** 这个包名是不是 ROM 身份特征。纯字符串判断，不读系统。 */
    fun isRomFeature(pkg: String): Boolean =
        ROM_NAME_EXACT.contains(pkg) || ROM_NAME_PREFIXES.any { pkg.startsWith(it) }

    data class Snapshot(
        val hide: Set<String> = emptySet(),
        val armed: Boolean = false,
        /** 内建 ROM 特征包层：**必须显式 `rom=yes` 才开**（与 `armed=yes` 同一条纪律：默认不生效）。 */
        val rom: Boolean = false,
        val version: Int = 1,
        /** 旧文本里带的开机指纹，**只做诊断/兼容，不参与判定**。 */
        val bootId: String? = null,
    )

    /** 解析策略文本；任何一行坏掉只丢那一行，不让整份策略失效（与 ClipPolicy 同口径）。 */
    fun parse(text: String?): Snapshot {
        if (text.isNullOrBlank()) return Snapshot()
        val hide = HashSet<String>()
        var armed = false
        var bootId: String? = null
        var version = 1
        var rom = false

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "version" -> version = value.toIntOrNull() ?: version
                "armed" -> armed = value.equals("yes", ignoreCase = true) || value == "1" || value.equals("true", ignoreCase = true)
                "bootId" -> if (value.isNotEmpty()) bootId = value
                "hide" -> value.split(',').forEach { tok -> tok.trim().takeIf { it.isNotEmpty() }?.let { hide.add(it) } }
                "rom" -> rom = value.equals("yes", ignoreCase = true) || value == "1" || value.equals("true", ignoreCase = true)
                // mode / show / keep.* 是 0.5.x–0.6.x 的字段：解析时忽略，不让旧文本把新模型带歪
            }
        }
        return Snapshot(hide, armed, rom, version, bootId)
    }

    /**
     * 这份策略是否真的启用：显式 `armed=yes`，且**有东西可藏**（保护名单非空，或 `rom=yes`）。
     *
     * 不启用时钩子一个都不挂：每个被注入进程白挂几十个钩子、每次查询都读一遍策略，是纯浪费。
     * **不看 bootId**（0.6.1 起）：重启、换开机都不影响生效——名单是用户偏好，撤销的唯一方式
     * 是把它从名单里删掉。
     */
    fun enabled(snapshot: Snapshot): Boolean {
        if (!snapshot.armed) return false
        return snapshot.rom || snapshot.hide.isNotEmpty()
    }

    /**
     * 是否对该调用者隐藏 [pkg]。纯函数，同样输入永远同样输出。
     *
     * 优先级（顺序即语义，改动必须同步改单测）：
     *   0. **读取方闸**：`selfUid < 10000` —— 注入进系统进程时整份策略不判定，一律放行；
     *   1. 空包名 / `android` —— 放行（框架自身）；
     *   2. 调用者自己的包 —— 放行（自杀保护）；
     *   3. **ROM 特征包层**（`rom=yes` 且命中 [isRomFeature]）—— 隐藏；
     *   4. `pkgUid` 已知时：与自身同 uid、或 uid<10000（系统应用）—— 放行；
     *   5. 保护名单命中 —— 隐藏；
     *   6. 其余一律放行。
     *
     * 第 3 条**必须**排在第 4 条前面：ROM 特征包几乎全是 uid<10000 的系统应用
     * （`org.lineageos.updater` 这类），要是先走"系统应用永不隐藏"，这一层就永远不生效。
     * 反过来，**内建 ROM 名单只能收 ROM 专属包，绝不能碰 AOSP 核心**（`android`、`com.android.systemui`、
     * Settings、WebView、媒体/电话 provider）——那些是应用的依赖，藏了就是崩。
     *
     * `pkgUid == null`（列表项没带 uid、只有包名）时第 4 条跳过：那是查询结果的常态，
     * 不能因为"不知道 uid"就把命中保护名单的包放过去。
     */
    fun isHidden(
        pkg: String?,
        pkgUid: Int?,
        selfPkg: String,
        selfUid: Int,
        snapshot: Snapshot,
    ): Boolean {
        if (selfUid < 10000) return false
        if (pkg == null || pkg.isEmpty() || pkg == "android") return false
        if (pkg == selfPkg) return false
        if (snapshot.rom && isRomFeature(pkg)) return true
        if (pkgUid != null && (pkgUid == selfUid || pkgUid < 10000)) return false
        return snapshot.hide.contains(pkg)
    }
}
