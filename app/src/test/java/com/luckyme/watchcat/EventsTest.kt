package com.luckyme.watchcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 照明弹的事件解析/聚合验收（纯 JVM）。
 *
 * 锁三件事：
 *   · 事件行里的 `n=`（全量模式的批次计数）必须被算进次数，不能当成 1；
 *   · `allow` 不是命中，不能出现在"想看但没看到"的聚合里；
 *   · 坏行只丢自己，不让一页都空。
 */
class EventsTest {

    private fun line(ts: Long, caller: String, api: String, target: String, act: String, n: Int = 1, kind: String = "single", why: String? = null) =
        "ts=$ts pkg=$caller uid=10194 pid=123 api=$api target=$target act=$act n=$n kind=$kind" +
            (if (why != null) " why=$why" else "") + " module=0.7.2"

    @Test
    fun parseReadsEveryField() {
        val e = Events.parse(line(1_700_000_000_000, "com.microsoft.bing", "getPackageInfo", "com.taobao.taobao", "nnf", 3, "single"))
        requireNotNull(e)
        assertEquals(1_700_000_000_000, e.ts)
        assertEquals("com.microsoft.bing", e.caller)
        assertEquals("com.taobao.taobao", e.target)
        assertEquals("nnf", e.act)
        assertEquals(3, e.n)
        assertTrue(e.hit)
    }

    @Test
    fun allowIsNotAHit() {
        val e = Events.parse(line(1, "com.a", "queryIntentActivities", "com.b", "allow", 1, "scan"))!!
        assertFalse(e.hit)
    }

    @Test
    fun badLineIsDroppedOnly() {
        assertNull(Events.parse("garbage"))
        assertNull(Events.parse("ts=1 pkg=com.a api=getPackageInfo"))
        val ok = Events.parseAll(listOf("garbage", line(5, "com.a", "getPackageInfo", "com.b", "nnf")))
        assertEquals(1, ok.size)
    }

    @Test
    fun byCallerCountsNandTargets() {
        val ev = Events.parseAll(
            listOf(
                line(10, "com.bing", "getPackageInfo", "com.taobao", "nnf", 2),
                line(20, "com.bing", "queryIntentActivities", "com.pdd", "filter", 5, "scan"),
                line(30, "com.bing", "getPackageInfo", "com.taobao", "allow", 9),
                line(40, "com.coolapk", "getPackageInfo", "com.taobao", "nnf", 1),
            )
        )
        val rows = Events.byCaller(ev)
        assertEquals(2, rows.size)
        val bing = rows.first { it.caller == "com.bing" }
        assertEquals("allow 不能算进次数", 7, bing.times)
        assertEquals(setOf("com.taobao", "com.pdd"), bing.targets)
        assertTrue("有 queryIntentActivities 就算枚举扫描", bing.scanned)
        assertEquals(20L, bing.lastTs)
    }

    @Test
    fun byTargetAggregatesCallers() {
        val ev = Events.parseAll(
            listOf(
                line(10, "com.bing", "getPackageInfo", "com.taobao", "nnf"),
                line(20, "com.alipay", "getPackageInfo", "com.taobao", "nnf", 4),
            )
        )
        val rows = Events.byTarget(ev)
        assertEquals(1, rows.size)
        assertEquals(5, rows[0].times)
        assertEquals(setOf("com.bing", "com.alipay"), rows[0].callers)
    }

    @Test
    fun romHitsStayOutOfProtectTargets() {
        // 0.7.2 口径修正：撞 ROM 默认隐藏层的命中不能算进"涉及 N 个保护应用"
        val ev = Events.parseAll(
            listOf(
                line(10, "com.coolapk.market", "getPackageInfo", "com.taobao", "nnf", why = "list"),
                line(20, "com.coolapk.market", "getPackageInfo", "org.lineageos.updater", "nnf", why = "rom"),
                line(30, "com.coolapk.market", "getPackageInfo", "org.lineageos.jelly", "nnf", why = "rom"),
            )
        )
        assertTrue("老文本没有 why 的仍算名单命中", ev[0].why == "list")
        assertTrue(ev[1].rom)
        val rows = Events.byTarget(ev)
        assertEquals(1, rows.size)
        assertEquals("com.taobao", rows[0].target)
        // 调用方侧仍要看到这些查询：藏没藏是另一回事
        assertEquals(3, Events.byCaller(ev).first().times)
    }

    @Test
    fun withinDaysDropsOldLines() {
        val now = 1_700_000_000_000L
        val ev = Events.parseAll(
            listOf(
                line(now - 1_000, "com.a", "getPackageInfo", "com.b", "nnf"),
                line(now - 10L * 24 * 3600 * 1000, "com.a", "getPackageInfo", "com.b", "nnf"),
            )
        )
        assertEquals(1, Events.withinDays(ev, now, 7).size)
    }
}
