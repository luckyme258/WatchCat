package com.luckyme.watchcat

/**
 * 照明弹的事件解析与聚合（纯 JVM，无 android.*，可单测）。
 *
 * 事件行由 `PkgHook` 写：
 * `ts=<ms> pkg=<调用方> api=<方法> target=<被查包> act=<nnf|iae|null|filter|allow> n=<次数> kind=<single|scan> why=<list|rom> pid=<pid> module=<ver>`
 *
 * 只有 `act` 属于 `nnf/iae/null/filter` 的才是"想看但没看到"（命中保护名单）；
 * `allow` 只会在"全量采集"档出现，是"看了而且看到了"，照明弹默认不展示，但解析保留。
 *
 * 0.7.2 起带 `why`：`list`＝撞的是用户保护名单里的包，`rom`＝撞的是 ROM 默认隐藏层。
 * 老版本的行没有这个字段，一律按 `list` 算（那时 ROM 层命中也被算进名单，口径一致）。
 */
object Events {

    data class Event(
        val ts: Long,
        val caller: String,
        val api: String,
        val target: String,
        val act: String,
        val n: Int,
        val kind: String,
        val why: String = "list",
    ) {
        /** 命中：真的被藏掉了（照明弹的正片）。 */
        val hit: Boolean get() = act == "nnf" || act == "iae" || act == "null" || act == "filter"

        /** 是 ROM 默认隐藏层挡的，不是用户保护名单。 */
        val rom: Boolean get() = why == "rom"
    }

    private val RE_TS = Regex(" ts=([0-9]+)")
    private val RE_N = Regex(" n=([0-9]+)")
    private val RE_KV = Regex("([a-zA-Z_]+)=([^ ]*)")

    fun parse(line: String): Event? {
        if (line.isBlank()) return null
        val map = HashMap<String, String>()
        for (m in RE_KV.findAll(line)) {
            map[m.groupValues[1]] = m.groupValues[2]
        }
        val ts = map["ts"]?.toLongOrNull() ?: return null
        val caller = map["pkg"]?.takeIf { it.isNotBlank() } ?: return null
        val api = map["api"]?.takeIf { it.isNotBlank() } ?: return null
        val target = map["target"]?.takeIf { it.isNotBlank() } ?: return null
        val act = map["act"]?.takeIf { it.isNotBlank() } ?: return null
        return Event(
            ts = ts,
            caller = caller,
            api = api,
            target = target,
            act = act,
            n = RE_N.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1,
            kind = map["kind"] ?: if (api.startsWith("query") || api.startsWith("getInstalled")) "scan" else "single",
            why = map["why"] ?: "list",
        )
    }

    /** 批量解析，坏行直接丢（证据文件可能被写坏，不让一行坏掉整页）。 */
    fun parseAll(lines: List<String>): List<Event> = lines.mapNotNull { runCatching { parse(it) }.getOrNull() }

    /** 按调用方聚合（照明弹「风险应用」chip）。 */
    data class ByCaller(
        val caller: String,
        val times: Int,
        val targets: Set<String>,
        val lastTs: Long,
        val scanned: Boolean,
        val methods: Map<String, Int>,
    )

    fun byCaller(events: List<Event>): List<ByCaller> {
        val groups = LinkedHashMap<String, MutableList<Event>>()
        for (e in events) {
            if (!e.hit) continue
            groups.getOrPut(e.caller) { mutableListOf() }.add(e)
        }
        return groups.map { (caller, list) ->
            ByCaller(
                caller = caller,
                times = list.sumOf { it.n },
                targets = list.map { it.target }.toSet(),
                lastTs = list.maxOf { it.ts },
                scanned = list.any { it.kind == "scan" },
                methods = list.groupBy { it.api }.mapValues { (_, v) -> v.sumOf { it.n } },
            )
        }.sortedByDescending { it.times }
    }

    /** 按被查看的包聚合（照明弹「保护应用」chip）。**只算用户保护名单的命中**，ROM 层命中不进这里。 */
    data class ByTarget(
        val target: String,
        val times: Int,
        val callers: Set<String>,
        val firstTs: Long,
        val lastTs: Long,
        val methods: Map<String, Int>,
    )

    fun byTarget(events: List<Event>): List<ByTarget> {
        val groups = LinkedHashMap<String, MutableList<Event>>()
        for (e in events) {
            if (!e.hit || e.rom) continue
            groups.getOrPut(e.target) { mutableListOf() }.add(e)
        }
        return groups.map { (target, list) ->
            ByTarget(
                target = target,
                times = list.sumOf { it.n },
                callers = list.map { it.caller }.toSet(),
                firstTs = list.minOf { it.ts },
                lastTs = list.maxOf { it.ts },
                methods = list.groupBy { it.api }.mapValues { (_, v) -> v.sumOf { it.n } },
            )
        }.sortedByDescending { it.times }
    }

    /** 时间流水（照明弹「全部」chip）：只留命中、按时间倒序、截断展示条数。 */
    fun timeline(events: List<Event>, limit: Int = 200): List<Event> =
        events.filter { it.hit }.sortedByDescending { it.ts }.take(limit)

    /** 保留 7 天（§6）。 */
    fun withinDays(events: List<Event>, nowMs: Long, days: Int = 7): List<Event> {
        val floor = nowMs - days.toLong() * 24 * 3600 * 1000
        return events.filter { it.ts >= floor }
    }
}
