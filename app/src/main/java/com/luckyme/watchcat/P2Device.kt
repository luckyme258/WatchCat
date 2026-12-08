package com.luckyme.watchcat

/**
 * P2 的设备侧动作：读/写框架 scope、批量读事件。
 *
 * 全部走"能读就读、读不到就说读不到"的口径（L12/L15.1）：这里没有一个"应该已注入"的猜测。
 */
object P2Device {

    /** 框架内部项：system_server 注入，永远在 scope 里，**不显示给用户、不进风险名单**。 */
    const val SYSTEM_SCOPE = "system"

    /** 框架给的 scope；框架没连上返回 null（未知，不等于空）。 */
    fun scope(): List<String>? = FrameworkState.snapshot()?.scope

    /** 用户的「风险名单」= scope 去掉内部项 `system`。 */
    fun riskList(): List<String>? = scope()?.filter { it != SYSTEM_SCOPE }

    data class SetResult(val ok: Boolean, val msg: String, val scope: List<String>?)

    /**
     * **一次 CLI 覆盖整份 scope**。
     *
     * 为什么不用框架的 `requestScope`：它一个包一次回调，批量会串成几十秒，而且 Vector 2.2 上
     * 回调不来（3 s 超时要自己兜）；实测 `vector-cli scope set` 接受多参数，
     * `Successfully ... N apps` 一次写完，幂等、不会重复。
     *
     * `system/0` **永远带上**：去掉它，剪贴板那条功能就失去 system_server 注入（本轮不碰剪贴板，
     * 但没理由顺手把它的地基拆了）。
     *
     * 写完必须回读：`scope ls` 的表格和 intent 不一致就当失败，页面不许显示"已生效"。
     */
    fun setScope(pkgs: Collection<String>): SetResult {
        val module = BuildConfig.APPLICATION_ID
        val want = (pkgs.filter { it.isNotBlank() && it != module }.toSet() + SYSTEM_SCOPE)
            .sorted()
            .joinToString(" ") { "$it/0" }
        val r = Shell.su("/data/adb/lspd/cli scope set $module $want 2>&1", 20_000)
        val text = r.output.trim()
        if (!r.ok) {
            return SetResult(false, "写入失败：" + text.ifEmpty { "exit=" + r.code }, null)
        }
        val after = cliScopeList()
            ?: return SetResult(false, "写入命令已执行，但回读失败（无法确认是否生效）：$text", null)
        val missing = pkgs.filter { it.isNotBlank() && it != module && it !in after }
        val extra = after.filter { it != SYSTEM_SCOPE && it !in pkgs && it != module }
        if (missing.isNotEmpty() || extra.isNotEmpty()) {
            return SetResult(
                false,
                buildString {
                    append("回读不符：")
                    if (missing.isNotEmpty()) append("少 ").append(missing.joinToString(", "))
                    if (extra.isNotEmpty()) {
                        if (missing.isNotEmpty()) append("；")
                        append("多 ").append(extra.joinToString(", "))
                    }
                },
                after,
            )
        }
        return SetResult(true, "已生效：${pkgs.size} 个风险应用", after)
    }

    /** 走 CLI 读 scope 表格（与框架 API 分开：CLI 是落库真相，API 可能是缓存）。 */
    fun cliScopeList(): List<String>? {
        val module = BuildConfig.APPLICATION_ID
        val r = Shell.su("/data/adb/lspd/cli scope ls $module 2>&1", 10_000)
        if (!r.ok) return null
        val out = LinkedHashSet<String>()
        for (line in r.output.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("APP_PACKAGE") || t.startsWith("---")) continue
            val parts = t.split(Regex("\\s+"))
            if (parts.size >= 2 && parts[1].toIntOrNull() != null) out.add(parts[0])
        }
        return out.toList()
    }

    /**
     * 一次 su 批量读多个目标的事件（照明弹整页刷新用）。
     *
     * 纪律：**禁止逐条 su**（一次 fork 一个 root shell 的代价会被列表放大）——
     * 一条 `su -M -c` 里用 shell 循环把这些文件依次 cat 出来，用 `@@<pkg>` 分隔。
     */
    fun eventsBatch(pkgs: List<String>): Map<String, List<String>> {
        if (pkgs.isEmpty()) return emptyMap()
        val names = pkgs.joinToString(" ")
        val cmd = "for p in $names; do echo \"@@\$p\"; cat /data/user/0/\$p/files/watchcat.p2.events.jsonl 2>/dev/null; done"
        val r = Shell.suMount(cmd, 20_000)
        if (r.output.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, MutableList<String>>()
        var cur: MutableList<String>? = null
        for (line in r.output.lineSequence()) {
            if (line.startsWith("@@")) {
                cur = out.getOrPut(line.removePrefix("@@").trim()) { mutableListOf() }
            } else if (line.isNotBlank()) {
                cur?.add(line)
            }
        }
        return out
    }

    /** 重启目标应用：force-stop 再拉起。拉不起来就如实报，不假装"已重启"。 */
    fun restart(pkg: String): String {
        val r = Shell.su("am force-stop $pkg; sleep 1; monkey -p $pkg -c android.intent.category.LAUNCHER 1 2>&1", 12_000)
        val out = r.output.trim()
        return when {
            !r.ok -> "重启失败：${out.ifEmpty { "exit=" + r.code }}"
            out.contains("No activities found", true) -> "已强停，但没有可启动的 Launcher Activity，请手动打开一次"
            else -> "已重启 $pkg（有 Launcher 入口）"
        }
    }
}
