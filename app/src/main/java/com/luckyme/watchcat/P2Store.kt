package com.luckyme.watchcat

import android.content.Context
import android.content.SharedPreferences
import com.luckyme.watchcat.xposed.LegacyMerge
import com.luckyme.watchcat.xposed.PkgPolicy

/**
 * P2（应用列表伪装）的存储层：**远程 prefs 为正式通道**，本地 prefs 只兜底。
 *
 * 和剪贴板的 [PolicyStore] 是两套 group：钩子侧读的是 `getRemotePreferences("p2")`，
 * 这里写的必须同一个 group，否则"页面保存了但钩子读不到"这种最难查的错就会出现。
 *
 * 0.7.0 的数据模型只剩两样东西：
 *   · 保护名单：一份文本，键 `hideList`（[Scheme]）；
 *   · 风险名单：**不在这里**——它是框架 scope，见 [P2Device.setScope]。
 *
 * 0.5.x 的 `policy.<目标包>`、0.6.0 的 `Target` 三态 API、`show` 白名单、`keep.*` 全部删除；
 * 旧文本由 [migrateLegacy] 一次性并成 `hideList`（幂等）。
 */
object P2Store {

    const val GROUP = "p2"
    private const val LOCAL = "watchcat_p2"

    /** 保护名单的键，钩子侧（`PkgHook.Source`）读的也是这个。 */
    const val KEY_LIST = "hideList"
    private const val KEY_MIGRATED = "hideList.migrated"

    /** 采集级别：`off` / `hit` / `all`。钩子侧按这个决定写不写事件行。 */
    const val KEY_COLLECT = "collect"
    const val COLLECT_OFF = "off"
    const val COLLECT_HIT = "hit"
    const val COLLECT_ALL = "all"

    /** 归集水位：App 读完事件后写自己这次读的时刻，钩子据此裁掉已搬走的行（0.7.1 §14）。 */
    const val KEY_ACK = "ack"

    /** 写水位。用 `commit()`：钩子下一个事件就要看它，异步 `apply()` 会晚一拍。 */
    fun setAck(ctx: Context, millis: Long) {
        runCatching { prefs(ctx).edit().putString(KEY_ACK, millis.toString()).commit() }
    }

    fun prefs(ctx: Context): SharedPreferences {
        val remote = runCatching { FrameworkState.service()?.getRemotePreferences(GROUP) }.getOrNull()
        return remote ?: ctx.getSharedPreferences(LOCAL, Context.MODE_PRIVATE)
    }

    fun isRemote(): Boolean = runCatching {
        FrameworkState.service()?.getRemotePreferences(GROUP) != null
    }.getOrDefault(false)

    /**
     * 一份保护名单。**没有 `armed`**——名单非空即生效，这是"配置了但没启用"在数据模型上消失的关键。
     * `rom` 是内建 ROM 特征包层，跟着名单一起开关：名单空 → 整份不生效，ROM 层也不生效。
     * `unrom` 是 0.7.2 的 ROM 例外名单：从默认隐藏里逐个放开，不影响 [hide] 与 [rom] 的整层状态。
     */
    data class Scheme(
        val hide: Set<String> = emptySet(),
        val rom: Boolean = true,
        val unrom: Set<String> = emptySet(),
    )

    fun textScheme(s: Scheme): String = buildString {
        append("# WatchCat 保护名单（由 App 生成，勿手改）\n")
        append("version=1\n")
        append("armed=").append(if (s.hide.isEmpty()) "no" else "yes").append('\n')
        append("mode=hide\n")
        append("hide=").append(s.hide.sorted().joinToString(",")).append('\n')
        append("rom=").append(if (s.hide.isNotEmpty() && s.rom) "yes" else "no").append('\n')
        append("unrom=").append(s.unrom.sorted().joinToString(",")).append('\n')
    }

    /** 没配过返回 null（不拿一份"看起来正常"的空名单骗页面）。 */
    fun readScheme(ctx: Context): Scheme? {
        val text = runCatching { prefs(ctx).getString(KEY_LIST, null) }.getOrNull() ?: return null
        val snap = PkgPolicy.parse(text)
        return Scheme(snap.hide, snap.rom, snap.unrom)
    }

    /** 只要名单本身（页面算状态行用）；读不到就是空集合。 */
    fun hideSet(ctx: Context): Set<String> = runCatching { readScheme(ctx)?.hide }.getOrNull() ?: emptySet()

    /** ROM 例外名单；读不到就是空集合（＝一个都没放开）。 */
    fun unromSet(ctx: Context): Set<String> = runCatching { readScheme(ctx)?.unrom }.getOrNull() ?: emptySet()

    data class Save(val ok: Boolean, val msg: String)

    /**
     * 保存 + 回读校验。只信读回来的内容——remote prefs 的 `apply()` 是异步的，
     * 光看返回值等于自欺。回读不符就当失败，页面不许显示"已生效"。
     */
    fun saveScheme(
        ctx: Context,
        hide: Set<String>,
        rom: Boolean = true,
        unrom: Set<String> = emptySet(),
    ): Save {
        if (!isRemote()) {
            return Save(false, "框架未连接：远程 prefs 不可用，名单没有下发（先确认 Vector 在运行、模块已启用）")
        }
        val body = textScheme(Scheme(hide, rom, unrom))
        val p = prefs(ctx).edit().putString(KEY_LIST, body)
        if (!p.commit()) return Save(false, "写入失败：框架拒绝了这次 commit")
        val back = runCatching { prefs(ctx).getString(KEY_LIST, null) }.getOrNull()
        if (back != body) return Save(false, "写入后回读不符，已放弃（页面不显示为已生效）")
        return Save(true, if (hide.isEmpty()) "已保存：保护名单已清空" else "已保存：藏 ${hide.size} 个")
    }

    // ---- 采集级别 ----------------------------------------------------------------

    fun collectLevel(ctx: Context): String = runCatching {
        prefs(ctx).getString(KEY_COLLECT, null)
    }.getOrNull() ?: COLLECT_HIT

    fun setCollectLevel(ctx: Context, level: String): Boolean = runCatching {
        prefs(ctx).edit().putString(KEY_COLLECT, level).commit()
    }.getOrDefault(false)

    /**
     * 0.5.x → 0.7.0 的一次性迁移。
     *
     * 1. 把 `policy.<pkg>` 里 `mode=hide` 的集合**取并集**成一份保护名单（规则见 [LegacyMerge]）；
     * 2. `armed=yes` 的白名单目标无法用黑名单表达 → 记进 paused（页面可以提示"旧白名单设置已暂停"）；
     * 3. 原键改名 `legacy.policy.<pkg>` 而不是删除——留给回滚，也不再被新 UI 当成"已配置"。
     *
     * 幂等：`hideList` 已存在或 `hideList.migrated` 已置位就直接返回 `done=false`，跑两次不会重复合并。
     */
    data class Migrate(val merged: Int, val paused: List<String>, val done: Boolean)

    fun migrateLegacy(ctx: Context): Migrate {
        if (!isRemote()) return Migrate(0, emptyList(), false)
        val p = prefs(ctx)
        if (p.getString(KEY_LIST, null) != null || p.getBoolean(KEY_MIGRATED, false)) {
            return Migrate(0, emptyList(), false)
        }
        val map = LinkedHashMap<String, String?>()
        for ((k, v) in p.all) {
            if (!k.startsWith("policy.")) continue
            map[k.removePrefix("policy.")] = v as? String
        }
        val r = LegacyMerge.merge(map)
        val body = textScheme(Scheme(r.hide, rom = true))
        val ed = p.edit().putString(KEY_LIST, body).putBoolean(KEY_MIGRATED, true)
        for ((legacyPkg, text) in map) {
            ed.remove("policy.$legacyPkg")
            if (!text.isNullOrBlank()) ed.putString("legacy.policy.$legacyPkg", text)
        }
        if (!ed.commit()) return Migrate(0, emptyList(), false)
        val back = runCatching { p.getString(KEY_LIST, null) }.getOrNull()
        return if (back == body) Migrate(r.hide.size, r.paused, true) else Migrate(0, emptyList(), false)
    }
}
