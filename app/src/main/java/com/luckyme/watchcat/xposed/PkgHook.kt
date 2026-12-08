package com.luckyme.watchcat.xposed

import android.content.ComponentName
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.VersionedPackage
import com.luckyme.watchcat.BuildConfig
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 应用列表的注入面（P2），装在**目标应用进程**里的那一半。
 *
 * 事实来源：2026-11-22 从小米 13（Android 17 / SDK 37）的 `framework.jar` 里 `dexdump -n`
 * 导出 `ApplicationPackageManager` 全类（363 个方法），核对结论见 `docs/应用列表-API核对.md`。
 * 三条不能忘的：
 *
 *   1. 应用侧只有 `android.app.ApplicationPackageManager` 一个真实现（全框架唯一
 *      `PackageManager` 子类）；`PackageManager` 只是抽象契约 + 过渡桥。
 *   2. 每个语义几乎都是双份重载（`int flags` + `PackageInfoFlags`/`ApplicationInfoFlags`/
 *      `ResolveInfoFlags`/`ComponentInfoFlags`），所以**按方法名族钩、签名运行时枚举**，
 *      一个名字下的所有重载一起钩，绝不写死签名。
 *   3. 原方案里的 `queryIntentProviders`、`queryIntentReceivers` 在 Android 17 不存在，
 *      真实名字是 `queryIntentContentProviders` / `queryContentProviders` / `resolveContentProvider`
 *      与 `queryBroadcastReceivers`。
 *
 * 契约（真机实测，见核对文档 §4.1）：隐藏时各方法必须"表现成什么样"——
 * `getPackageInfo`/`getApplicationInfo`/`getPackageUid` 抛 `NameNotFoundException`；
 * `getApplicationEnabledSetting`/`getComponentEnabledSetting`/`getInstallerPackageName`
 * **抛 `IllegalArgumentException`**（把 `getInstallerPackageName` 写成返回 null 是错的）；
 * 列表/查询给空集合；`resolve*` 与 `launchIntent*` 给 null；`getNamesForUids` 原位置 null。
 *
 * 纪律：
 *   · 默认不生效：策略里 `armed=yes` 且名单非空才挂钩（L10.1）；
 *     0.6.1 起**不再要求 bootId 匹配**——名单是长期配置，重启不会失效；
 *   · 探针不受闸门影响（L17.2.1），但只在 debug 包写，落点 `cache/.tmp_probe`
 *     （0.7.1 起正式包不写、文件名不带自身字样，见 §14）；
 *   · fail-open：判定/过滤里任何异常都退回原逻辑（L10.4）；只有**明确判定要隐藏**时才抛契约异常；
 *   · 证据走 L15.2：钩子进程是应用 uid，只能写目标应用私有目录，由 App 用 su 归集；
 *   · 绝不隐藏调用者自己、自己同 uid 的包、uid<10000 的系统应用（`PkgPolicy` 里硬编码）。
 *
 * 异常模式用 `PASSTHROUGH`：`PROTECTIVE` 会把我们要抛的 `NameNotFoundException` 吞掉，
 * 那样"隐藏"就变成"照常返回"，等于没做。代价是框架不再替我们兜 bug，所以判定/过滤
 * 全部内部 try 住，异常只允许来自 `chain.proceed()` 本身或我们自己的契约异常。
 */
object PkgHook {

    private const val GROUP = "p2"
    private const val CLS = "android.app.ApplicationPackageManager"

    /** 0.7.1 起落点改成目标应用 `cache/` 下的中性名：不再出现 `watchcat` 字样（见文档 §14）。 */
    private const val D_CACHE = "cache"
    private const val F_PROBE = ".tmp_probe"
    private const val F_JOURNAL = ".tmp_journal"

    /** 0.7.0 的旧落点，只在本轮做一次性搬迁/清理时用。 */
    private const val F_OLD_MARKER = "watchcat.p2.marker"
    private const val F_OLD_EVENTS = "watchcat.p2.events.jsonl"
    private const val F_OLD_POLICY = "watchcat.p2.policy"

    /** 0.7.0 的保护名单：所有被注入目标共用一份。 */
    private const val KEY_LIST = "hideList"
    private const val KEY_COLLECT = "collect"

    /** App 归集完成的水位：`ack=<读的时刻>`，钩子据此裁掉已经搬走的旧行（§14）。 */
    private const val KEY_ACK = "ack"

    private const val MAX_EVENT_BYTES = 1024L * 1024L
    private const val KEEP_EVENT_LINES = 4_000

    /** 进程内只装一次（不是跨进程状态，每个被注入进程各有一份）。 */
    @Volatile
    private var installed = false

    /** 上次生效的 ack，避免每写一行都去 stat 一遍日志。 */
    @Volatile
    private var lastAck = 0L

    /** 列表面：返回 `List<PackageInfo>` / `List<ApplicationInfo>`，剔除即可。 */
    private val LIST_NAMES = setOf(
        "getInstalledPackages",
        "getInstalledPackagesAsUser",
        "getInstalledApplications",
        "getInstalledApplicationsAsUser",
    )

    /** 单点面：查不到时按契约抛 `NameNotFoundException`。 */
    private val NNF_NAMES = setOf(
        "getPackageInfo",
        "getPackageInfoAsUser",
        "getApplicationInfo",
        "getApplicationInfoAsUser",
        "getPackageUid",
        "getPackageUidAsUser",
    )

    /** 单点面：查不到时按契约抛 `IllegalArgumentException`（真机实测，不是返回默认值/null）。 */
    private val IAE_NAMES = setOf(
        "getApplicationEnabledSetting",
        "getComponentEnabledSetting",
        "getInstallerPackageName",
    )

    /** 单点面：查不到时按契约返回 null。 */
    private val NULL_NAMES = setOf(
        "getLaunchIntentForPackage",
        "getLeanbackLaunchIntentForPackage",
        "getLaunchIntentSenderForPackage",
    )

    /** Intent/组件面：返回 `List<ResolveInfo>` / `List<ProviderInfo>`，剔除。 */
    private val QUERY_NAMES = setOf(
        "queryIntentActivities",
        "queryIntentActivitiesAsUser",
        "queryIntentServices",
        "queryIntentServicesAsUser",
        "queryIntentContentProviders",
        "queryIntentContentProvidersAsUser",
        "queryBroadcastReceivers",
        "queryBroadcastReceiversAsUser",
        "queryIntentActivityOptions",
        "queryContentProviders",
    )

    /** Intent/组件面：返回单个对象，命中隐藏则给 null。 */
    private val RESOLVE_NAMES = setOf(
        "resolveActivity",
        "resolveActivityAsUser",
        "resolveService",
        "resolveServiceAsUser",
        "resolveContentProvider",
        "resolveContentProviderAsUser",
        "resolveContentProviderForUid",
    )

    private val UID_NAMES = setOf("getPackagesForUid", "getNamesForUids")
    private val PREFERRED_NAMES = setOf("getPreferredActivities")

    private val ALL_NAMES: Set<String> =
        LIST_NAMES + NNF_NAMES + IAE_NAMES + NULL_NAMES + QUERY_NAMES + RESOLVE_NAMES + UID_NAMES + PREFERRED_NAMES

    /**
     * 一次性搬迁 0.7.0 的旧落点（都在目标应用 `files/` 下、名字自带 `watchcat`）：
     *
     *   · `watchcat.p2.events.jsonl` → 现在的 `cache/.tmp_journal`（保留历史，不丢事件）；
     *   · `watchcat.p2.policy` / `watchcat.p2.marker` → 直接删（前者已无读取通道，后者只在 debug 写）。
     *
     * 只能在钩子（目标应用 uid）里做：root 侧 `su -M` 对这些目录只有读权限，删不动。
     */
    private fun migrateOldFiles(ctx: Ctx) {
        try {
            val dir = File(ctx.dataDir, "files")
            val oldEvents = File(dir, F_OLD_EVENTS)
            if (oldEvents.exists()) {
                val dst = journal(ctx)
                if (!dst.exists() || dst.length() == 0L) {
                    if (!oldEvents.renameTo(dst)) {
                        dst.appendText(oldEvents.readText())
                        oldEvents.delete()
                    }
                } else {
                    dst.appendText(oldEvents.readText())
                    oldEvents.delete()
                }
            }
            File(dir, F_OLD_POLICY).delete()
            File(dir, F_OLD_MARKER).delete()
        } catch (t: Throwable) {
            // 搬不动就留着，不影响任何判定（这些文件已经不参与决策）
        }
    }

    /**
     * 在目标应用进程的 `onPackageLoaded` 里调用。
     *
     * `appInfo.dataDir` 是唯一可靠的"自己私有目录"来源（工作资料/多用户都不用手算），
     * 写不进去就整块降级为"证据缺失"，不影响钩子本身。
     */
    @JvmStatic
    fun install(api: XposedInterface, pkgName: String, appInfo: ApplicationInfo?, loader: ClassLoader?) {
        // 一个进程只装一次：`onPackageLoaded` 会按包回调多次（共享 uid / 多包进程），
        // 重复装会把同一方法钩两遍，过滤跑两次、审计双份。
        if (installed) return
        installed = true

        val dataDir = (appInfo?.dataDir ?: "/data/user/0/$pkgName").trimEnd('/')
        val ctx = Ctx(
            selfPkg = pkgName,
            selfUid = android.os.Process.myUid(),
            dataDir = dataDir,
            bootId = readBootId(),
            source = Source(openPrefs(api)),
        )
        migrateOldFiles(ctx)
        val snap = ctx.source.current()
        val armed = PkgPolicy.enabled(snap)

        val hooked = ArrayList<String>()
        val hookedNames = HashSet<String>()
        val diag = ArrayList<String>()
        var declared = 0

        if (armed) {
            val cls = try {
                (loader ?: ClassLoader.getSystemClassLoader()).loadClass(CLS)
            } catch (t: Throwable) {
                diag.add("noclass=$CLS:${brief(t)}")
                null
            }
            if (cls != null) {
                val methods = try {
                    cls.declaredMethods.also { declared = it.size }
                } catch (t: Throwable) {
                    diag.add("declared:${brief(t)}")
                    emptyArray<Method>()
                }
                for (m in methods) {
                    val name = m.name
                    if (name !in ALL_NAMES) continue
                    if (Modifier.isStatic(m.modifiers)) continue
                    val err = hookOne(api, m, name, ctx)
                    if (err == null) {
                        hookedNames.add(name)
                        hooked.add(name)
                    } else {
                        diag.add("fail=$name(${arity(m)}p):$err")
                    }
                }
                val missing = ALL_NAMES.filter { it !in hookedNames }
                if (missing.isNotEmpty()) diag.add("miss=" + missing.joinToString(","))
            }
        }

        writeMarker(
            ctx,
            buildString {
                append("stage=p2_pkg_hook")
                append("\narmed=").append(if (armed) "yes" else "no")
                append("\npolicy=").append(when {
                    !ctx.source.present() -> "missing"
                    snap.armed -> "ok"
                    else -> "disarmed"
                })
                append("\nrom=").append(if (snap.rom) "yes" else "no")
                append("\nhide=").append(snap.hide.size)
                append("\ncollect=").append(ctx.source.collect())
                append("\nselfPkg=").append(ctx.selfPkg)
                append("\nselfUid=").append(ctx.selfUid)
                append("\nhooked=").append(hooked.size)
                append("\nmethods=").append(if (hooked.isEmpty()) "-" else hooked.distinct().joinToString(","))
                append("\ndeclared=").append(declared)
                append("\ndiag=").append(if (diag.isEmpty()) "-" else diag.joinToString(";").take(600))
                append("\nbootId=").append(ctx.bootId)
                // 仅诊断：旧文本里写过的开机指纹。0.6.1 起不参与判定，重启也不会失效。
                append("\nbootIdInText=").append(snap.bootId ?: "none")
            },
        )

        if (ctx.source.collect() == "all") startFlusher(ctx)
    }

    private fun hookOne(api: XposedInterface, method: Method, name: String, ctx: Ctx): String? = try {
        api.hook(method)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept { chain -> handle(chain, name, ctx) }
        null
    } catch (t: Throwable) {
        brief(t)
    }

    /**
     * 一次调用的全过程：读策略 → 参数级预判 → 原调用 → 结果过滤 → 审计。
     *
     * 只有"参数本身就是被隐藏的包名/组件/启动 Intent 目标"时才走预判；其余一律先 proceed
     * 再过滤，这样处理的是真实返回对象的字段，不猜系统实现。
     */
    private fun handle(chain: XposedInterface.Chain, name: String, ctx: Ctx): Any? {
        val snap = ctx.source.current()
        if (!PkgPolicy.enabled(snap)) return chain.proceed()

        val argPkg = argPackage(chain)
        if (argPkg != null && safelyHidden(argPkg, null, ctx, snap)) {
            // 参数级预判只拿到包名、拿不到 uid，而 uid<10000 的保护规则需要 uid。
            // 所以预判只当"候选"，先拿真实返回对象里的 uid 再定案（L10.4：宁可漏，不可错杀系统 provider）。
            val raw = chain.proceed()
            val uid = pkgUidOf(raw)
            if (!safelyHidden(argPkg, uid, ctx, snap)) return filter(chain, name, raw, ctx, snap)
            val why = whyOf(argPkg, uid, ctx, snap)
            when {
                name in NULL_NAMES -> {
                    audit(ctx, name, argPkg, "null", why)
                    return null
                }
                name in NNF_NAMES -> {
                    audit(ctx, name, argPkg, "nnf", why)
                    throw PackageManager.NameNotFoundException(argPkg)
                }
                name in IAE_NAMES -> {
                    audit(ctx, name, argPkg, "iae", why)
                    throw IllegalArgumentException(
                        (if (name == "getComponentEnabledSetting") "Unknown component: " else "Unknown package: ") + argPkg
                    )
                }
            }
            return filter(chain, name, raw, ctx, snap)
        }

        val raw = chain.proceed()
        val out = filter(chain, name, raw, ctx, snap)
        // 全量采集：没命中也要留一行（开发期用来定噪音库）。列表类没有单一目标，记成扫描。
        if (collectAll(ctx)) {
            val t = argPkg ?: if (name in LIST_NAMES || name in QUERY_NAMES) "*" else null
            if (t != null) audit(ctx, name, t, "allow", "allow")
        }
        return out
    }

    /** 从参数里取"包名"：String 型方法取第一个 String，`VersionedPackage` 取包名，组件取 `packageName`。 */
    private fun argPackage(chain: XposedInterface.Chain): String? = try {
        when (val a = chain.getArg(0)) {
            is String -> a
            is VersionedPackage -> a.packageName
            is ComponentName -> a.packageName
            else -> null
        }
    } catch (t: Throwable) {
        null
    }

    private fun filter(
        chain: XposedInterface.Chain,
        name: String,
        raw: Any?,
        ctx: Ctx,
        snap: PkgPolicy.Snapshot,
    ): Any? = try {
        when {
            name in LIST_NAMES || name in QUERY_NAMES -> filterList(raw, name, ctx, snap)
            name in RESOLVE_NAMES -> {
                val p = pkgOf(raw)
                if (p != null && safelyHidden(p, pkgUidOf(raw), ctx, snap)) {
                    audit(ctx, name, p, "null", whyOf(p, pkgUidOf(raw), ctx, snap))
                    null
                } else {
                    raw
                }
            }
            name == "getPackagesForUid" -> filterPackagesForUid(raw, chainUid(chain), ctx, snap)
            name == "getNamesForUids" -> filterNamesForUids(raw, ctx, snap)
            name in PREFERRED_NAMES -> filterPreferred(raw, chain, ctx, snap)
            else -> raw
        }
    } catch (t: Throwable) {
        // 过滤失败一律退回原值（L10.4）：宁可漏隐藏，也不能把应用搞崩
        raw
    }

    private fun filterList(raw: Any?, name: String, ctx: Ctx, snap: PkgPolicy.Snapshot): Any? {
        val list = raw as? List<*> ?: return raw
        val kept = ArrayList<Any?>(list.size)
        var removed = 0
        for (item in list) {
            val p = pkgOf(item)
            if (p != null && safelyHidden(p, pkgUidOf(item), ctx, snap)) {
                removed++
                // 每条被剔的包单独记一行：照明弹的「保护应用」要按"被查的人"聚合，只记总数没法定位
                audit(ctx, name, p, "filter", whyOf(p, pkgUidOf(item), ctx, snap))
                continue
            }
            kept.add(item)
        }
        if (removed == 0) return raw
        return kept
    }

    private fun filterPackagesForUid(raw: Any?, uid: Int?, ctx: Ctx, snap: PkgPolicy.Snapshot): Any? {
        val arr = raw as? Array<*> ?: return raw
        if (uid != null && uid == ctx.selfUid) return raw
        val kept = ArrayList<String>(arr.size)
        var removed = 0
        for (e in arr) {
            val p = e as? String
            if (p != null && safelyHidden(p, uid, ctx, snap)) {
                removed++
                audit(ctx, "getPackagesForUid", p, "filter", whyOf(p, uid, ctx, snap))
            } else if (p != null) {
                kept.add(p)
            }
        }
        if (removed == 0) return raw
        return kept.toTypedArray()
    }

    @Suppress("UNCHECKED_CAST")
    private fun filterNamesForUids(raw: Any?, ctx: Ctx, snap: PkgPolicy.Snapshot): Any? {
        // 实参/返回值都是 String[]，这里只把命中项置 null（数组长度与下标必须保持，调用方按 uid 对位）
        val arr = raw as? Array<Any?> ?: return raw
        for (i in arr.indices) {
            val p = arr[i] as? String ?: continue
            if (safelyHidden(p, null, ctx, snap)) {
                try {
                    arr[i] = null
                    audit(ctx, "getNamesForUids", p, "filter", whyOf(p, null, ctx, snap))
                } catch (t: Throwable) {
                    // 个别运行时对 String[] 写 null 也可能抛，忽略单项
                }
            }
        }
        return raw
    }

    /**
     * `getPreferredActivities(outFilters, outActivities, packageName)`：往调用方传进来的两个可变
     * 列表里写结果、返回写入条数。按 ComponentName 的包名成对剔除，并把计数一起改小。
     */
    @Suppress("UNCHECKED_CAST")
    private fun filterPreferred(
        raw: Any?,
        chain: XposedInterface.Chain,
        ctx: Ctx,
        snap: PkgPolicy.Snapshot,
    ): Any? {
        val filters = try {
            chain.getArg(0) as? MutableList<Any?>
        } catch (t: Throwable) {
            null
        } ?: return raw
        val activities = try {
            chain.getArg(1) as? MutableList<Any?>
        } catch (t: Throwable) {
            null
        } ?: return raw

        var i = 0
        var removed = 0
        while (i < activities.size) {
            val cn = activities[i] as? ComponentName
            if (cn != null && safelyHidden(cn.packageName, null, ctx, snap)) {
                activities.removeAt(i)
                if (i < filters.size) filters.removeAt(i)
                removed++
                audit(ctx, "getPreferredActivities", cn.packageName, "filter", whyOf(cn.packageName, null, ctx, snap))
            } else {
                i++
            }
        }
        return activities.size
    }

    private fun chainUid(chain: XposedInterface.Chain): Int? = try {
        chain.getArg(0) as? Int
    } catch (t: Throwable) {
        null
    }

    private fun pkgOf(o: Any?): String? = when (o) {
        is PackageInfo -> o.packageName
        is ApplicationInfo -> o.packageName
        is ProviderInfo -> o.packageName
        is ResolveInfo -> o.activityInfo?.packageName
            ?: o.serviceInfo?.packageName
            ?: o.providerInfo?.packageName
        is ComponentName -> o.packageName
        else -> null
    }

    private fun pkgUidOf(o: Any?): Int? = when (o) {
        is ApplicationInfo -> o.uid
        is PackageInfo -> o.applicationInfo?.uid
        is ProviderInfo -> o.applicationInfo?.uid
        is ResolveInfo -> o.activityInfo?.applicationInfo?.uid
            ?: o.serviceInfo?.applicationInfo?.uid
            ?: o.providerInfo?.applicationInfo?.uid
        else -> null
    }

    private fun safelyHidden(pkg: String, pkgUid: Int?, ctx: Ctx, snap: PkgPolicy.Snapshot): Boolean = try {
        PkgPolicy.isHidden(pkg, pkgUid, ctx.selfPkg, ctx.selfUid, snap)
    } catch (t: Throwable) {
        false
    }

    /**
     * 命中原因（0.7.2）：ROM 默认隐藏层 vs 用户保护名单。照明弹靠它把"涉及 67 个保护应用"
     * 这种虚高数字拆开。算不出来就退回 `list`——宁可归错一层，也不要丢一条证据。
     */
    private fun whyOf(pkg: String?, pkgUid: Int?, ctx: Ctx, snap: PkgPolicy.Snapshot): String = try {
        PkgPolicy.hiddenReason(pkg, pkgUid, ctx.selfPkg, ctx.selfUid, snap) ?: PkgPolicy.REASON_LIST
    } catch (t: Throwable) {
        PkgPolicy.REASON_LIST
    }

    // ---- 审计（证据） ---------------------------------------------------------------

    private fun collectLevel(ctx: Ctx): String = try {
        ctx.source.collect()
    } catch (t: Throwable) {
        "hit"
    }

    private fun collectAll(ctx: Ctx): Boolean = collectLevel(ctx) == "all"

    /**
     * 写一行事件。`act` 取值：`nnf` / `iae` / `null` / `filter` / `allow`。
     *
     * 采集级别在**每次调用**时现读，不在 install 时定死：设置页一改，下一次查询就按新档走。
     *   · `off`：什么都不写；
     *   · `hit`：只有命中保护名单才会走到这里，写即命中（默认）；
     *   · `all`：命中照写，未命中也由 [handle] 记 `allow`——为了避免逐条 I/O，
     *     全量模式走内存计数（[AllBuf]），每 5 s 或攒满 64 个不同三元组才 flush 一次。
     *
     * 行格式（照明弹的解析依赖它，改字段必须同步 `Events.parse`）：
     * `ts=<ms> pkg=<调用方> api=<方法> target=<被查包> act=<结果> n=<次数> kind=<single|scan> pid=<pid> module=<ver>`
     */
    private fun audit(ctx: Ctx, api: String, target: String, act: String, why: String = PkgPolicy.REASON_LIST) {
        try {
            when (collectLevel(ctx)) {
                "off" -> return
                "all" -> {
                    AllBuf.add(ctx.selfPkg, ctx.selfUid, api, target, act, kindOf(api), why)
                        ?.let { writeEvents(ctx, it) }
                }
                else -> writeEvents(ctx, listOf(Rec(System.currentTimeMillis(), ctx.selfPkg, ctx.selfUid, api, target, act, 1, kindOf(api), why)))
            }
        } catch (t: Throwable) {
            // 写不进就吞掉（L10.4 / L15.2），证据缺失不影响业务
        }
    }

    private fun kindOf(api: String): String = when {
        api in NNF_NAMES || api in IAE_NAMES || api in NULL_NAMES || api in RESOLVE_NAMES -> "single"
        api == "getPackagesForUid" || api == "getNamesForUids" -> "single"
        else -> "scan"
    }

    private class Rec(
        val ts: Long,
        val caller: String,
        val uid: Int,
        val api: String,
        val target: String,
        val act: String,
        var n: Int,
        val kind: String,
        /** 0.7.2：`list`＝撞保护名单，`rom`＝撞 ROM 默认隐藏层，`allow`＝全量采集里没撞。 */
        val why: String = PkgPolicy.REASON_LIST,
    )

    private fun writeEvents(ctx: Ctx, recs: List<Rec>) {
        if (recs.isEmpty()) return
        val f = journal(ctx)
        trimAcked(ctx, f)
        val text = buildString {
            for (r in recs) {
                append("ts=").append(r.ts)
                append(" pkg=").append(r.caller)
                append(" uid=").append(r.uid)
                append(" pid=").append(android.os.Process.myPid())
                append(" api=").append(r.api)
                append(" target=").append(r.target.replace('\n', ' '))
                append(" act=").append(r.act)
                append(" n=").append(r.n)
                append(" kind=").append(r.kind)
                append(" why=").append(r.why)
                append(" module=").append(BuildConfig.VERSION_NAME)
                append('\n')
            }
        }
        f.appendText(text)
        if (f.length() > MAX_EVENT_BYTES) {
            val tail = f.readLines().takeLast(KEEP_EVENT_LINES)
            f.writeText(tail.joinToString("\n", postfix = "\n"))
        }
    }

    /**
     * 事件落点：目标应用自己的 `cache/.tmp_journal`。
     *
     * 为什么不放 `files/`：`cache/` 是每个应用都有、系统随时会清、里面本来就有各种 `.tmp_*`
     * 的目录，放一个中性名文件不值得单独怀疑；`files/` 里出现一个陌生名字反而显眼。
     *
     * 为什么截断由钩子自己做（而不是 App 用 su 去删）：真机实测 KernelSU 的 `su -M`
     * 能给 root 读别人的文件，**写不进去**（`touch` 直接 Permission denied，SELinux
     * 拦在 `ksu:s0`）。钩子本身跑在目标应用 uid 里，改自己的文件是合法操作。
     */
    private fun journal(ctx: Ctx): File {
        val dir = File(ctx.dataDir, D_CACHE)
        try {
            if (!dir.exists()) dir.mkdirs()
        } catch (t: Throwable) {
            // 建不出来就让 appendText 自己失败，由调用方吞掉
        }
        return File(dir, F_JOURNAL)
    }

    /**
     * App 归集完会在模块 prefs 里写 `ack=<读的时刻>`；这里只保留 `ts > ack` 的行。
     *
     * 用"时间戳水位"而不是"整份清空"：App 读完到 ack 落地之间有新事件进来时，
     * 那些行的时间戳必然大于 ack，不会被误删。
     */
    private fun trimAcked(ctx: Ctx, f: File) {
        try {
            val ack = ctx.source.ack()
            if (ack <= 0L || ack == lastAck) return
            if (!f.exists() || f.length() == 0L) {
                lastAck = ack
                return
            }
            val kept = f.readLines().filter { line ->
                val ts = tsOf(line)
                ts == null || ts > ack
            }
            f.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n"))
            lastAck = ack
        } catch (t: Throwable) {
            // 截断失败不影响本行事件写入；下次 ack 变了会再试
        }
    }

    private fun tsOf(line: String): Long? {
        if (!line.startsWith("ts=")) return null
        val end = line.indexOf(' ')
        val v = if (end < 0) line.substring(3) else line.substring(3, end)
        return v.toLongOrNull()
    }

    /**
     * 全量模式下的事件缓冲：按 (api,target,act) 去重计数，避免每个进程每秒几百行 I/O。
     * 只在全量模式使用；"只记命中"是即时写（命中本来就少）。
     */
    private object AllBuf {
        private val map = LinkedHashMap<String, Rec>()
        private var lastFlush = System.currentTimeMillis()

        @Synchronized
        fun add(caller: String, uid: Int, api: String, target: String, act: String, kind: String, why: String): List<Rec>? {
            val key = "$caller|$api|$target|$act|$why"
            val old = map[key]
            if (old != null) {
                old.n++
                return null
            }
            map[key] = Rec(System.currentTimeMillis(), caller, uid, api, target, act, 1, kind, why)
            return if (map.size >= 64) drain() else null
        }

        @Synchronized
        fun drain(): List<Rec> {
            if (map.isEmpty()) return emptyList()
            val out = map.values.toList()
            map.clear()
            lastFlush = System.currentTimeMillis()
            return out
        }

        @Synchronized
        fun due(): Boolean = map.isNotEmpty() && System.currentTimeMillis() - lastFlush >= 5_000
    }

    private fun startFlusher(ctx: Ctx) {
        Thread {
            while (true) {
                try {
                    Thread.sleep(5_000)
                    if (AllBuf.due()) writeEvents(ctx, AllBuf.drain())
                } catch (t: Throwable) {
                    // 被中断/写失败都不影响钩子本体的可用性
                }
            }
        }.apply {
            isDaemon = true
            name = "watchcat-p2-flush"
        }.start()
    }

    /**
     * 探针：只给 debug 包用（联调核对注入是否成功），正式包一行都不写。
     *
     * 它原来写在 `files/watchcat.p2.marker`——名字自带项目名、位置在长期存储，
     * 等于把"这台机器装了 WatchCat"写在目标应用自己家里。0.7.1 起改成
     * `cache/.tmp_probe` 且 `BuildConfig.DEBUG` 才写。
     */
    private fun writeMarker(ctx: Ctx, body: String) {
        if (!BuildConfig.DEBUG) return
        val content = body +
            "\napp=" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")" +
            "\npid=" + android.os.Process.myPid() +
            "\ntimeMs=" + System.currentTimeMillis() + "\n"
        try {
            val dir = File(ctx.dataDir, D_CACHE)
            if (!dir.exists()) dir.mkdirs()
            File(dir, F_PROBE).writeText(content)
        } catch (t: Throwable) {
            // 同上：证据失败不重试
        }
    }

    private fun openPrefs(api: XposedInterface): SharedPreferences? = try {
        api.getRemotePreferences(GROUP)
    } catch (t: Throwable) {
        null
    }

    private fun readBootId(): String = try {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    } catch (t: Throwable) {
        "unknown"
    }

    private fun brief(t: Throwable): String =
        (t.javaClass.simpleName + ":" + (t.message ?: ""))
            .replace('\n', ' ')
            .replace('\r', ' ')
            .take(120)

    private fun arity(m: Method): String = try {
        m.parameterCount.toString()
    } catch (t: Throwable) {
        "?"
    }

    private class Ctx(
        val selfPkg: String,
        val selfUid: Int,
        val dataDir: String,
        val bootId: String,
        val source: Source,
    )

    /**
     * 策略来源：**只有 remote preferences**（框架托管的模块 prefs，落点在模块自己那边，
     * 目标应用看不见；目标应用也写不进来）。
     *
     * 0.7.0 曾留了一条"目标应用私有目录里的 `watchcat.p2.policy`"回退通道给联调，0.7.1 删掉：
     * 那条通道等于在每个被注入应用的私有目录里留一个带 `watchcat` 字样的文件，
     * 应用自己 `ls` 一下就能确认这台机器装了这套东西——比任何接口层检测都便宜。
     *
     * 0.7.0 只认 `hideList` 一个键；`policy.<目标包>` 那套每目标文本已经由迁移并进 `hideList`，
     * 不再读它——读它会让"页面改了名单、某个目标还按旧文本跑"这种最难查的不一致回来。
     */
    private class Source(private val prefs: SharedPreferences?) {
        @Volatile
        private var lastText: String? = null

        @Volatile
        private var snap: PkgPolicy.Snapshot = PkgPolicy.Snapshot()

        fun present(): Boolean = lastText != null

        fun current(): PkgPolicy.Snapshot {
            val text = read() ?: run {
                lastText = null
                snap = PkgPolicy.Snapshot()
                return snap
            }
            if (text == lastText) return snap
            val parsed = PkgPolicy.parse(text)
            lastText = text
            snap = parsed
            return parsed
        }

        /** 采集级别：每次查询现读（prefs 是内存 map，无 I/O），不缓存，改设置当场生效。 */
        fun collect(): String = try {
            prefs?.getString(KEY_COLLECT, null)?.takeIf {
                it == "off" || it == "hit" || it == "all"
            } ?: "hit"
        } catch (t: Throwable) {
            "hit"
        }

        /** App 归集完成的水位；没写过 / 读不到一律 0（等于"没人搬过，别裁"）。 */
        fun ack(): Long = try {
            prefs?.getString(KEY_ACK, null)?.toLongOrNull() ?: 0L
        } catch (t: Throwable) {
            0L
        }

        private fun read(): String? = try {
            prefs?.getString(KEY_LIST, null)?.takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            null
        }
    }
}
