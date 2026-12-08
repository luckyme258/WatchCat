package com.luckyme.watchcat.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用列表判定层验收表（P2，0.7.0）。
 *
 * 这里每条用例都对应一条"写错就会出事"的规则：
 *   · 默认全可见（fail-open），否则用户什么都没配就把应用搞崩；
 *   · 系统身份/自身永不隐藏（自杀保护）；
 *   · 名单非空即长期生效，bootId 不再是生效条件（0.6.1）；
 *   · 白名单模式与 keep 保护集在 0.7.0 被删：旧文本里的 `show=` / `keep.*` 只忽略，不生效；
 *   · ROM 层必须显式 `rom=yes`，且必须排在"系统应用永不隐藏"之前。
 */
class PkgPolicyTest {

    private val p = PkgPolicy
    private val selfPkg = "com.example.target"
    private val selfUid = 10200
    private val boot = "boot-aaa"

    private fun hide(vararg names: String, armed: Boolean = true, bootId: String = boot) =
        p.parse(
            buildString {
                append("version=1\n")
                append("armed=").append(if (armed) "yes" else "no").append('\n')
                append("bootId=").append(bootId).append('\n')
                append("mode=hide\n")
                append("hide=").append(names.joinToString(",")).append('\n')
            }
        )

    @Test
    fun emptyPolicyIsNeverEnabled() {
        val snap = p.parse(null)
        assertFalse(p.enabled(snap))
        assertFalse(p.isHidden("com.other.app", null, selfPkg, selfUid, snap))
    }

    @Test
    fun armedSurvivesReboot() {
        val snap = hide("com.other.app")
        assertTrue(p.enabled(snap))
        // 旧文本里写着别的开机指纹也不能让名单失效：这就是"去除授权过期"的验收点
        val oldBoot = p.parse("version=1\narmed=yes\nbootId=boot-bbb\nmode=hide\nhide=com.other.app\n")
        assertEquals("boot-bbb", oldBoot.bootId)
        assertTrue(p.enabled(oldBoot))
    }

    @Test
    fun armedWithoutListIsNotEnabled() {
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nmode=hide\nhide=\n")
        assertFalse("名单为空 → 什么都没得藏，不许给每个进程白挂钩子", p.enabled(snap))
    }

    @Test
    fun hideListHidesOnlyListedPackage() {
        val snap = hide("com.other.app")
        assertTrue(p.isHidden("com.other.app", null, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.third.app", null, selfPkg, selfUid, snap))
    }

    @Test
    fun selfPackageAndSelfUidAreNeverHidden() {
        val snap = hide(selfPkg)
        assertFalse("自己的包被隐藏会让应用第一次自检就崩", p.isHidden(selfPkg, null, selfPkg, selfUid, snap))

        val snapUid = hide("com.sibling.app")
        assertFalse(p.isHidden("com.sibling.app", selfUid, selfPkg, selfUid, snapUid))
    }

    @Test
    fun systemAppsAndFrameworkAreNeverHidden() {
        val snap = hide("android", "com.android.systemui", "com.android.settings")
        assertFalse(p.isHidden("android", null, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.android.systemui", 1000, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.android.settings", 1000, selfPkg, selfUid, snap))
    }

    @Test
    fun legacyShowModeIsInert() {
        // 0.5.x 的白名单目标：0.7.0 不再支持 show，旧文本必须退化成"全可见"而不是"藏掉一切"
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nmode=show\nshow=com.keep.app\n")
        assertFalse(p.enabled(snap))
        assertFalse(p.isHidden("com.other.app", null, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.keep.app", null, selfPkg, selfUid, snap))
    }

    @Test
    fun legacyKeepKeysAreIgnoredNotFatal() {
        // 0.6.0 的 keep.* 在 0.7.0 被删；旧文本里还带着也不能让整份名单判死
        val snap = p.parse(
            "version=1\narmed=yes\nbootId=$boot\nmode=hide\n" +
                "hide=com.other.app,com.miui.home\n" +
                "keep.home=com.miui.home\nkeep.ime=com.google.android.inputmethod.latin\n",
        )
        assertTrue(p.enabled(snap))
        assertTrue(p.isHidden("com.other.app", null, selfPkg, selfUid, snap))
        // 判定层不再保护桌面/输入法：keep.* 一律忽略，桌面进了保护名单就该被藏
        assertTrue(
            "0.7.0 不再有 keep 保护：桌面/输入法进了保护名单就该被藏",
            p.isHidden("com.miui.home", 10002, selfPkg, selfUid, snap),
        )
    }

    @Test
    fun parseIgnoresBrokenLinesAndComments() {
        val snap = p.parse(
            """
            # 注释
            version=1
            armed=yes
            bootId=$boot
            mode=hide
            hide=com.a,,com.b
            unknown=whatever
            broken-line-without-equals
            """.trimIndent()
        )
        assertEquals(setOf("com.a", "com.b"), snap.hide)
        assertTrue(p.enabled(snap))
    }

    // ---- ROM 特征包层（0.7.2：默认开 + 例外名单） ----

    @Test
    fun romLayerIsOnByDefaultButNeverEnablesAlone() {
        // 0.7.2 口径：ROM 层缺省开（用户不用去找开关），但名单为空时整层跟着不生效
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nmode=hide\nhide=\n")
        assertTrue("rom 缺省为开", snap.rom)
        assertFalse("名单空 → 整份不启用，ROM 层也不生效", p.enabled(snap))

        val withList = p.parse("version=1\narmed=yes\nbootId=$boot\nmode=hide\nhide=com.other.app\n")
        assertTrue(p.enabled(withList))
        assertTrue(p.isHidden("org.lineageos.updater", 1000, selfPkg, selfUid, withList))
    }

    @Test
    fun unromReleasesOnePackageOnly() {
        // 用户口径："把这些放到默认隐藏，但也要能逐个取消"
        val snap = p.parse(
            "version=1\narmed=yes\nhide=com.other.app\n" +
                "unrom=org.lineageos.updater\n",
        )
        assertFalse(
            "取消隐藏的那个必须放开",
            p.isHidden("org.lineageos.updater", 1000, selfPkg, selfUid, snap),
        )
        assertTrue(
            "其余 ROM 包继续默认挡着",
            p.isHidden("org.lineageos.jelly", 1000, selfPkg, selfUid, snap),
        )
        assertEquals("rom", p.hiddenReason("org.lineageos.jelly", 1000, selfPkg, selfUid, snap))
        assertEquals("list", p.hiddenReason("com.other.app", null, selfPkg, selfUid, snap))
        assertNull(p.hiddenReason("org.lineageos.updater", 1000, selfPkg, selfUid, snap))    }

    @Test
    fun unromDoesNotBypassTheProtectList() {
        // 放开 ROM 层 ≠ 从保护名单里豁免：同一个包既在名单里又在 unrom 里，仍然要被藏
        val snap = p.parse("version=1\narmed=yes\nhide=org.lineageos.jelly\nunrom=org.lineageos.jelly\n")
        assertTrue(
            "unrom 只关掉 ROM 层，保护名单照旧",
            p.isHidden("org.lineageos.jelly", 10500, selfPkg, selfUid, snap),
        )
    }

    @Test
    fun romLayerHidesLineagePackagesEvenThoughTheyAreSystemUid() {
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nrom=yes\nhide=\n")
        assertTrue("LOS 系统应用常是 uid<10000，ROM 层必须排在系统应用保护之前",
            p.isHidden("org.lineageos.updater", 1000, selfPkg, selfUid, snap))
        assertTrue(p.isHidden("org.lineageos.settingsoverlay.fuxi", 1000, selfPkg, selfUid, snap))
        assertTrue(p.isHidden("lineageos.platform", 1000, selfPkg, selfUid, snap))
        assertTrue(p.isHidden("android.overlay.lineage", 1000, selfPkg, selfUid, snap))
    }

    @Test
    fun romLayerNeverTouchesAospCoreOrSelf() {
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nrom=yes\nhide=\n")
        assertFalse(p.isHidden("android", null, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.android.systemui", 1000, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.android.settings", 1000, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("com.android.webview", 1000, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("org.lineageos.updater", null, "org.lineageos.updater", selfUid, snap))
    }

    @Test
    fun romNoTurnsLayerOff() {
        val snap = p.parse("version=1\narmed=yes\nbootId=$boot\nrom=no\nhide=com.other.app\n")
        assertTrue(p.isHidden("com.other.app", null, selfPkg, selfUid, snap))
        assertFalse(p.isHidden("org.lineageos.updater", 1000, selfPkg, selfUid, snap))
    }

    @Test
    fun systemReaderNeverJudges() {
        val snap = hide("com.tencent.mm")
        assertFalse(
            "注入进系统进程（selfUid<10000）时不能判定，否则藏任何包都会波及整个系统",
            p.isHidden("com.tencent.mm", 10181, selfPkg, 1000, snap),
        )
    }

    @Test
    fun preinstalledNonSkeletonCanStillBeHidden() {
        val snap = hide("com.miui.systemAdSolution", "com.android.chrome")
        assertTrue(
            "FLAG_SYSTEM 只提示不否决：厂商商城、预装浏览器应当能藏",
            p.isHidden("com.miui.systemAdSolution", 10500, selfPkg, selfUid, snap),
        )
        assertTrue(p.isHidden("com.android.chrome", 10210, selfPkg, selfUid, snap))
    }
}
