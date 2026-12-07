package com.luckyme.watchcat.xposed

/**
 * 旧「每目标一份策略」→ 新「模块一份隐藏名单」的合并规则（0.6.0，纯 JVM，可单测）。
 *
 * 为什么必须无损：0.5.x 里每个目标可能有不同的集合，直接丢掉等于把用户的配置抹了。
 *
 * 规则：
 *   · `mode=hide` 且有名单 → 直接并入；同一个包在多个目标里出现只算一次；
 *   · `mode=show` **且真的在藏东西**（`armed=yes`）→ 黑名单表达不了"只放基础集"这个语义，
 *     记进 paused，由 UI 明说"这几个目标用了旧的白名单设置，已暂停套用"；
 *   · `armed=no` 的 show 模式本来就全放行，等于"什么都没藏"，直接忽略，不进 paused；
 *   · 空文本 / 坏文本解析成空快照 → 忽略。
 *
 * 这一层不碰存储、不引 android.*，只做纯字符串决策，方便在 CI 里直接跑。
 */
object LegacyMerge {

    data class Result(val hide: Set<String>, val paused: List<String>)

    fun merge(policies: Map<String, String?>): Result {
        val hide = LinkedHashSet<String>()
        val paused = ArrayList<String>()
        for ((pkg, text) in policies) {
            if (text.isNullOrBlank()) continue
            val s = PkgPolicy.parse(text)
            when {
                s.mode == PkgPolicy.Mode.SHOW && s.armed && s.show.isNotEmpty() -> paused.add(pkg)
                s.mode == PkgPolicy.Mode.HIDE && s.hide.isNotEmpty() -> hide.addAll(s.hide)
            }
        }
        return Result(hide, paused)
    }

    data class Strip(val hide: Set<String>, val dropped: Int)

    /**
     * 从旧名单里剥掉"当前系统默认实现"三件套（桌面 / 输入法 / WebView）。
     *
     * 为什么必须在迁移时做：0.5.x 的文本没有 keep 键，判定层的完整性闸会跳过，
     * 于是"uid<10000 保护"是唯一防线——而第三方桌面、输入法 uid 都 >10000。
     * 去掉开机过期闸之后，旧名单会立刻生效，如果里面混着当前桌面/输入法，
     * 升级当场就是没桌面或没键盘。这里用现场探测的保护集做减法，是那条闸的安全网。
     */
    fun stripKeep(hide: Set<String>, keep: Collection<String?>): Strip {
        val guarded = keep.filterNotNull().filter { it.isNotBlank() }.toSet()
        if (guarded.isEmpty() || hide.isEmpty()) return Strip(hide, 0)
        val kept = hide.filterNot { it in guarded }
        return Strip(kept.toSet(), hide.size - kept.size)
    }
}
