package dev.wristkit.ui

import kotlin.time.Duration.Companion.minutes
import dev.wristkit.PlatformProfile
import dev.wristkit.wristlive.SourceSettings as Source

private val processNames = setOf(
    "com.huawei.health", "com.huawei.health:PhoneService", "com.huawei.health:DaemonService",
    "com.android.deskclock", "com.miui.notification", "com.android.calendar",
    "com.coloros.alarmclock", "com.oplus.alarmclock"
)

internal data class DiagnosticProcess(val name: String, val pid: Int)
internal data class DiagnosticEvent(val time: Long, val code: String, val pid: Int, val detail: String)

internal class DiagnosticSnapshot(
    val hookFile: String,
    val processes: List<DiagnosticProcess>,
    val events: List<DiagnosticEvent>,
    val traceFiles: List<String> = emptyList(),
    val collector: String = "OK"
) {
    private val hookValues = Regex("""^(\d+) (ready|partial|failed|paused)$""").matchEntire(hookFile)
    val hookPid = hookValues?.groupValues?.get(1)?.toIntOrNull()
    val hookStatus = hookValues?.groupValues?.get(2)
    val mainPids = processes.filter { it.name == "com.huawei.health" }.map { it.pid }

    val hookFinding: String
        get() = when {
            collector != "OK" -> "无法读取宿主证据。请核对 Root 授权或进程内入口。"
            hookFile == "MISSING" -> "缺少挂载状态文件。请核对作用域和用户空间，重新打开运动健康。"
            hookFile == "UNREADABLE" -> "挂载状态文件读取失败。请核对数据目录和权限。"
            hookPid == null -> "挂载状态文件格式无效。请重启运动健康后重试。"
            mainPids.isEmpty() -> "运动健康主进程当前未运行。请打开运动健康后立即复测。"
            hookPid !in mainPids -> "挂载状态记录属于旧 PID。请重启运动健康后复测。"
            hookStatus == "failed" -> "当前主进程初始化失败。请查看精简组件事件。"
            hookStatus == "partial" -> "当前主进程部分组件初始化失败。请查看精简组件事件。"
            hookStatus == "paused" -> "当前主进程已挂载，启动时精简处于暂停状态。"
            else -> "当前主进程已确认挂载。"
        }

    fun recentEvents(now: Long): List<DiagnosticEvent> {
        val cutoff = now - 15.minutes.inWholeMilliseconds
        val activePids = processes.mapTo(mutableSetOf()) { it.pid }
        return events.filter { it.time in cutoff..now && it.pid in activePids }
    }
}

private val eventPattern = Regex(
    """^(\d{10,15}) ([A-Z][A-Za-z0-9_]{2,100})((?: error=[A-Za-z0-9_]{1,100})?(?: at=dev\.wristkit\.[A-Za-z0-9_$.<>: -]{1,160})?) pid=(\d+)$"""
)

internal fun diagnosticSnapshot(raw: String?): DiagnosticSnapshot {
    if (raw == null) return DiagnosticSnapshot("UNKNOWN", emptyList(), emptyList(), collector = "UNAVAILABLE")
    val hook = raw.lineSequence().firstOrNull { it.startsWith("H:") }?.substring(2) ?: "UNKNOWN"
    val files = raw.lineSequence().filter { it.startsWith("F:") }.map { it.substring(2) }
        .filter { it.matches(Regex("""trace-[a-zA-Z0-9._-]{1,110} (read|missing|unreadable|empty)""")) }
        .toList()
    val processes = raw.lineSequence().filter { it.startsWith("P:") }.mapNotNull { line ->
        val parts = line.substring(2).trim().split(Regex("""\s+"""), limit = 2)
        val pid = parts.firstOrNull()?.toIntOrNull()
        val name = parts.getOrNull(1)
        if (pid == null || name !in processNames) null else DiagnosticProcess(name!!, pid)
    }.toList()
    val events = raw.lineSequence().mapNotNull { line ->
        val found = eventPattern.matchEntire(line) ?: return@mapNotNull null
        val (time, code, detail, pid) = found.destructured
        DiagnosticEvent(time.toLong(), code, pid.toIntOrNull() ?: return@mapNotNull null, detail)
    }.distinct().sortedBy { it.time }.toList()
    return DiagnosticSnapshot(hook, processes, events, files)
}

internal fun latestDiagnosticStage(
    evidence: List<DiagnosticEvent>,
    stages: Map<String, String>,
    noEvent: String,
    since: Long = Long.MIN_VALUE
): String = evidence.findLast { it.time >= since && it.code in stages }
    ?.let { stages.getValue(it.code) } ?: noEvent

private val clockStages = mapOf(
    "CLOCK_CAPTURED" to "已捕获响铃，尚无宿主提交证据。检查 PhoneService 与联动总开关。",
    "CLOCK_RECEIVED" to "宿主收到闹钟事件，尚无提交证据。查看桥接错误。",
    "CLOCK_LINKAGE_BLOCKED" to "宿主收到响铃，但总开关关闭或设置通道不可用。重新检查联动设置。",
    "CLOCK_CAPTURE_FAILED" to "时钟捕获失败。检查时钟版本。",
    "CLOCK_RELAY_FAILED" to "运动健康闹钟桥接失败。查看异常位置。",
    "CLOCK_WATCH_ACTION_APPLIED" to "已收到手表的闹钟操作并应用到手机。",
    "CLOCK_WATCH_ACTION_FAILED" to "处理手表闹钟操作失败。查看异常位置。",
    "CLOCK_SUBMITTED" to "宿主已提交闹钟请求，尚无手表执行回执。"
)

private val calendarStages = mapOf(
    "CALENDAR_CAPTURED" to "捕获日历响铃，尚未观察到宿主接收。检查 PhoneService 和日历作用域。",
    "CALENDAR_BROADCAST_FAILED" to "日历事件转发失败。查看异常位置。",
    "CALENDAR_RECEIVED" to "宿主已接收日历事件，尚无提交证据。",
    "CALENDAR_SESSION_BUSY" to "上一个闹钟仍在处理。结束后重新响铃测试。",
    "CALENDAR_DISABLED" to "宿主未启用日历闹钟，或未读到该设置。",
    "CALENDAR_RELAY_FAILED" to "宿主处理日历闹钟失败。查看异常位置。",
    "CALENDAR_SUBMIT_UNCONFIRMED" to "宿主处理了事件，但未建立闹钟会话。",
    "CALENDAR_SUBMITTED" to "宿主已提交日历闹钟，尚无手表执行回执。"
)

private val dndStages = mapOf(
    "DND_WATCH_REPORTED" to "收到手表勿扰，尚无手机执行结果。检查权限和设置通道。",
    "DND_DEVICE_MISMATCH" to "手表事件与宿主当前连接设备不匹配。检查佩戴设备连接。",
    "DND_REPORT_FAILED" to "解析手表勿扰事件失败。查看异常位置。",
    "DND_SETTINGS_UNAVAILABLE" to "勿扰设置通道调用失败。检查助手授权及运行环境。",
    "DND_APPLY_SKIPPED" to "收到状态，但手机尚未应用。核对权限、方向和设置通道。",
    "DND_APPLY_FAILED" to "手机切换勿扰失败。查看异常位置和系统权限。",
    "DND_PHONE_NOT_CONFIRMED" to "已请求切换，手机系统尚未确认。",
    "DND_PHONE_APPLIED" to "本次手表事件已同步；已核对手机系统勿扰状态。",
    "DND_ALREADY_MATCHED" to "收到手表事件时，手机已经是相同的勿扰状态。"
)

private val liveStages = mapOf(
    "LIVE_SOURCE_OBSERVED" to "捕获候选通知，尚无转发结果。检查对应来源和白名单。",
    "LIVE_SETTINGS_UNAVAILABLE" to "读取实况窗设置失败。检查助手运行环境。",
    "LIVE_PROVIDER_UNAVAILABLE" to "宿主进程拿不到设置通道（Provider 句柄为空）。多为系统限制跨应用访问，或被 hook 的进程未获放行。",
    "LIVE_SETTINGS_CACHED" to "系统拦截了本模块的跨应用启动，已改用上次成功的配置继续工作。建议在系统「应用启动管理」中允许本模块自启动/关联启动。",
    "LIVE_DISABLED" to "当前事件因实况窗开关关闭而跳过。",
    "LIVE_SOURCE_FILTERED" to "候选来源未通过设置筛选。检查来源开关和类别。",
    "LIVE_SOURCE_EMPTY" to "候选通知未解析到实况内容。当前源格式可能未适配。",
    "LIVE_SUBMIT_FAILED" to "运动健康转发实况窗失败。查看异常位置。",
    "LIVE_CREATED" to "宿主已提交创建请求，尚无手表执行回执。",
    "LIVE_NAVIGATION_SENT" to "导航类实况已提交。若手表无反应，说明手表端可能不认识 NAVIGATION 事件类型。",
    "LIVE_UPDATED" to "宿主已提交更新请求，尚无手表执行回执。",
    "LIVE_ENDED" to "宿主已提交结束请求，尚无手表执行回执。"
)

internal fun formatDiagnosticReport(
    context: android.content.Context,
    state: UnifiedConfigState,
    snapshot: DiagnosticSnapshot,
    now: Long
): String {
    return formatReportWithSettings(
        context, state, snapshot, now,
        supported = Source.isSupportedPhone(),
        // 内置补丁版（inProcessMode）同样是在宿主进程内跑完整链路，配置读写与开关
        // 都走宿主自己的 SharedPreferences，所以不能再整体当成「关闭」。
        linkageEnabled = Source.isLinkageEnabled(context),
        calendarEnabled = Source.isCalendarAlarmEnabled(context),
        dndEnabled = Source.getDndMode(context) != Source.DND_OFF,
        liveEnabled = Source.isLiveEnabled(context),
        sdk = android.os.Build.VERSION.SDK_INT,
        brand = android.os.Build.BRAND,
        userId = android.os.Process.myUid() / 100000
    )
}

private fun formatReportWithSettings(
    context: android.content.Context,
    state: UnifiedConfigState,
    snapshot: DiagnosticSnapshot,
    now: Long,
    supported: Boolean,
    linkageEnabled: Boolean,
    calendarEnabled: Boolean,
    dndEnabled: Boolean,
    liveEnabled: Boolean,
    sdk: Int,
    brand: String,
    userId: Int
): String = buildString {
    val current = snapshot.recentEvents(now)
    val activePids = snapshot.processes.mapTo(mutableSetOf()) { it.pid }
    val processEvents = snapshot.events.filter { it.pid in activePids && it.time <= now }
    val trimEvents = processEvents.filter { it.pid in snapshot.mainPids }
    val trimEnabled = state.layoutSwitches["enabled"] ?: true
    val clockEnabled = state.layoutSwitches["watchlink.enabled"] ?: true
    val clockCapture = current.lastOrNull {
        it.code in setOf("CLOCK_CAPTURED", "CLOCK_RECEIVED", "CLOCK_CAPTURE_FAILED", "CLOCK_LINKAGE_BLOCKED")
    }
    val linksUsable = supported && linkageEnabled && (state.inProcessMode || state.rootAvailable)
    val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    fun has(code: String) = processEvents.any { it.code == code }
    // 平台措辞：小米=超级岛/通知管理，ColorOS=流体云/系统界面。
    val liveName = if (PlatformProfile.hasSourceCatalog()) "超级岛" else "流体云"
    val sourceScopeName = if (PlatformProfile.hasSourceCatalog()) "通知管理" else "系统界面"

    appendLine("WristTrim Diagnostic Report · 腕刻诊断")
    appendLine("格式 3 | 腕刻 v${ConfigStore.APP_VERSION_NAME} (${ConfigStore.APP_VERSION_CODE}) | ${dateFormat.format(java.util.Date(now))}")
    appendLine()
    appendLine("【定位结果】")
    appendLine("界面精简 · " + when {
        !state.inProcessMode && !state.rootAvailable -> "无法读取状态，请先授予助手 Root 权限。"
        !state.hostInstalled -> "当前用户未检测到华为运动健康。"
        !trimEnabled -> "配置中已暂停精简，可在助手首页开启。"
        !state.inProcessMode && state.lsposed.state in setOf(
            LsposedState.MODULE_MISSING, LsposedState.MODULE_DISABLED, LsposedState.TARGET_NOT_SCOPED
        ) -> state.lsposed.headline + "。检查 LSPosed 后重启运动健康。"
        else -> snapshot.hookFinding
    })
    val configFailure = trimEvents.lastOrNull { it.code.startsWith("TRIM_CONFIG_") }
    if (configFailure?.code in setOf("TRIM_CONFIG_READ_FAILED", "TRIM_CONFIG_TOO_LARGE", "TRIM_CONFIG_UNSUPPORTED_SCHEMA")) {
        appendLine("  规则配置未正常加载（${configFailure?.code}）。检查配置后重新保存。")
    }
    val trimFailures = trimEvents.filter {
        it.code.startsWith("TRIM_HOOK_FAILED_") || it.code.startsWith("TRIM_COMPONENT_FAILED_")
    }.map { it.code }.distinct()
    if (trimFailures.isNotEmpty()) appendLine("  当前进程有规则接口失败 · ${trimFailures.joinToString()}")
    val hits = current.filter { it.code.startsWith("TRIM_RULE_APPLIED_") }
        .map { it.code.removePrefix("TRIM_RULE_APPLIED_") }.distinct()
    appendLine("  近 15 分钟规则命中 · ${hits.joinToString().ifBlank { "未观察到；打开失效页面后复测" }}")

    when {
        state.inProcessMode && InAppMiuixHost.isLsposedHost() ->
            appendLine("手表联动 · 当前在宿主内设置，请打开独立腕刻导出完整报告。")
        !supported -> appendLine("手表联动 · 系统上报品牌和厂商不在小米联动范围。")
        !linkageEnabled -> appendLine("手表联动 · 总开关关闭，进入联动页开启。")
        !linksUsable -> appendLine("手表联动 · 助手缺少 Root，无法核实联动进程及作用域。")
        else -> {
            // 作用域只对 LSPosed 有意义：内置补丁版被注入宿主的全部进程，没有「勾选作用域」
            // 这回事。内置模式下 state.lsposed 是构造出来的 ACTIVE 占位，若仍按 scopeKnown
            // 判定，会把「未勾选时钟/通知管理作用域」这类不存在的故障写进报告。
            val scopeKnown = state.lsposed.state == LsposedState.ACTIVE && !state.inProcessMode
            val phoneRunning = snapshot.processes.any { it.name == "com.huawei.health:PhoneService" }
            val daemonRunning = snapshot.processes.any { it.name == "com.huawei.health:DaemonService" }
            appendLine("系统时钟 · " + when {
                !PlatformProfile.supportsAlarmLinkage() -> "本平台不提供闹钟联动（仅小米系）。"
                !clockEnabled -> "系统闹钟联动规则关闭。"
                sdk < 34 -> "需要 Android 14 或以上。"
                !state.deskClockInstalled -> "当前用户未检测到系统时钟。"
                scopeKnown && !state.lsposed.scopedClock -> "未勾选时钟作用域，勾选后重启时钟。"
                has("CLOCK_HOST_IDENTITY_REJECTED") -> "已拦截签名不匹配的宿主。检查官方运动健康和系统时钟。"
                has("CLOCK_ENGINE_FAILED") -> "系统闹钟引擎未启动。查看异常位置。"
                !phoneRunning -> "运动健康 PhoneService 当前未运行。打开运动健康并确认手表连接。"
                else -> latestDiagnosticStage(current, clockStages,
                    if (has("CLOCK_READY")) "时钟挂钩就绪，当前窗口未观察到响铃。"
                    else "尚无时钟挂钩就绪证据。打开时钟，设置短闹钟复测。",
                    clockCapture?.time ?: Long.MAX_VALUE)
            })
            appendLine("日历闹钟 · " + when {
                !PlatformProfile.supportsAlarmLinkage() -> "本平台不提供日历闹钟联动（仅小米系）。"
                !calendarEnabled -> "日历闹钟开关关闭。"
                sdk < 34 -> "需要 Android 14 或以上。"
                scopeKnown && !state.lsposed.scopedCalendar -> "未勾选小米日历作用域，勾选后重启日历。"
                has("CALENDAR_HOOK_FAILED") -> "日历挂钩启动失败。检查日历版本。"
                has("CALENDAR_RECEIVER_FAILED") -> "宿主日历接收器初始化失败。查看异常位置。"
                !phoneRunning -> "运动健康 PhoneService 当前未运行。"
                else -> latestDiagnosticStage(current, calendarStages,
                    if (has("CALENDAR_READY") && has("CALENDAR_RECEIVER_READY"))
                        "两端组件就绪，当前窗口未观察到日历响铃。"
                    else "尚未确认两端组件就绪。打开日历和运动健康后复测。")
            })
            appendLine("手表 → 手机勿扰 · " + when {
                !PlatformProfile.supportsDndLinkage() -> "本平台不提供勿扰联动（仅小米系）。"
                !dndEnabled -> "勿扰联动关闭。"
                !state.dndPolicyGranted -> "助手缺少勿扰控制权限。"
                has("DND_HOOK_FAILED") -> "勿扰桥接初始化失败。查看异常位置。"
                !phoneRunning -> "运动健康 PhoneService 当前未运行。"
                else -> latestDiagnosticStage(current, dndStages,
                    if (has("DND_READY")) "观察器已安装，当前窗口未收到可确认的手表状态。"
                    else "尚无手表勿扰观察器就绪证据。")
            })
            appendLine("$liveName → 手表实况窗 · " + when {
                !liveEnabled -> "实况窗开关关闭。"
                sdk < 33 -> "需要 Android 13 或以上。"
                !state.healthNotificationListenerEnabled -> "华为运动健康缺少通知使用权。"
                !daemonRunning -> "运动健康 DaemonService 当前未运行，检查通知使用权并重启运动健康。"
                // 版本适配类失败优先报：这是唯一会随宿主发版失效的环节，
                // 含糊地说「初始化失败」会让人一直怀疑通知使用权。
                has("LIVE_HANDLER_MISSING") ->
                    "宿主版本未适配（内部转发句柄 不存在）。当前宿主 ${state.hostVersionName}，需更新腕刻。"
                has("LIVE_LISTENER_MISSING") ->
                    "宿主版本未适配（通知监听类 不存在）。当前宿主 ${state.hostVersionName}，需更新腕刻。"
                has("LIVE_HOOK_FAILED") -> "实况窗桥接初始化失败。查看异常位置。"
                !has("LIVE_SETTINGS_LOCAL") && !has("LIVE_SETTINGS_PUSHED") && !has("LIVE_SETTINGS_CACHED") ->
                    "读不到腕刻配置，实况来源无法判定。在腕刻里改一次开关后重试。"
                else -> latestDiagnosticStage(current, liveStages,
                    if (has("LIVE_LISTENER_CONNECTED")) "通知监听已连接，当前窗口未观察到可转发事件。"
                    else "尚无通知监听已连接证据。")
            })
            if (liveEnabled && scopeKnown && !state.lsposed.scopedNotification) {
                if (PlatformProfile.hasSourceCatalog()) {
                    appendLine("  超级岛来源列表 · 未勾选通知管理作用域，系统来源列表采集可能不全。")
                } else {
                    appendLine("  流体云来源采集 · 未勾选系统界面作用域，卡片解码探针无法工作。")
                }
            }
        }
    }
    appendLine("手表连接、型号、固件及闹钟／实况窗实际响应由用户观察补充。")
    appendLine()
    appendLine("【检测快照】")
    val mode = when {
        !state.inProcessMode -> "LSPosed"
        InAppMiuixHost.isLsposedHost() -> "LSPosed 宿主内设置"
        else -> "补丁内置（${dev.wristkit.DiagLogger.framework()}）"
    }
    appendLine("运行形态=$mode Root=${state.rootAvailable} 用户空间=$userId SDK=$sdk 品牌=$brand")
    appendLine("宿主版本=${state.hostVersionName} 精确适配=${state.hostVersionMatched} 挂载记录=${snapshot.hookPid?.let { "$it ${snapshot.hookStatus}" } ?: "无有效记录"}")
    appendLine("LSPosed=${state.lsposed.state} 运动健康=${state.lsposed.scopedHealth} 时钟=${state.lsposed.scopedClock} $sourceScopeName=${state.lsposed.scopedNotification} 日历=${state.lsposed.scopedCalendar}")
    appendLine("精简=$trimEnabled 已有规则配置=${state.trimConfigExists} 已有内页配置=${state.detailPrefsExists}")
    appendLine("联动=$linkageEnabled 时钟=$clockEnabled 日历=$calendarEnabled 勿扰=$dndEnabled 实况窗=$liveEnabled")
    appendLine("运动健康通知使用权=${state.healthNotificationListenerEnabled} 助手勿扰权限=${state.dndPolicyGranted}")
    // 来源名单快照：手工添加是否真的落盘、自动发现有没有闭合，一眼可查。
    // 只列包名（不含应用名）避免报告过长，够定位就行。
    appendLine("【来源名单】" + runCatching {
        val all = dev.wristkit.wristlive.SourceSettings.list(context)
        val enabled = all.keys.filter { dev.wristkit.wristlive.SourceSettings.enabled(context, it) }
        "共 ${all.size} 个 · 已勾选 ${enabled.size} 个 · 全部应用模式=${dev.wristkit.wristlive.SourceSettings.isSyncAllFocus(context)}" +
            "\n  已勾选 · " + enabled.sorted().joinToString().ifBlank { "无" } +
            "\n  未勾选 · " + all.keys.filter { it !in enabled }.sorted().joinToString().ifBlank { "无" }
    }.getOrElse { "读取失败（${it.javaClass.simpleName}）" })
    appendLine("【场景代发暂存】" + runCatching {
        val raw = context.getSharedPreferences("wristkit_pending", android.content.Context.MODE_PRIVATE)
            .getString("observed", null)
        if (raw.isNullOrEmpty()) "暂无（宿主还没学到任何场景代发来源）" else raw
    }.getOrElse { "读取失败（${it.javaClass.simpleName}）" })
    for ((label, switches) in listOf("界面" to state.layoutSwitches, "运动" to state.sportItems, "内页" to state.detailSwitches)) {
        appendLine("$label 开启项 · " + switches.filterValues { it }.keys.sorted()
            .filter { it.matches(Regex("""[A-Za-z0-9_.-]{1,100}""")) }.joinToString().ifBlank { "无" })
    }
    appendLine("运行进程 · " + snapshot.processes.joinToString { "${it.name}=${it.pid}" }.ifBlank { "无证据" })
    snapshot.traceFiles.forEach { appendLine(it) }
    appendLine()
    appendLine("【事件时间线】* 为近 15 分钟的当前进程事件。不同时间的事件可能来自不同操作。")
    val recent = current.toSet()
    if (snapshot.events.isEmpty()) appendLine("暂无结构化事件。更新模块后需重启对应进程。")
    snapshot.events.takeLast(240).forEach { event ->
        val mark = if (event in recent) "*" else " "
        appendLine("$mark ${dateFormat.format(java.util.Date(event.time))} pid=${event.pid} ${event.code}${event.detail}")
    }
}
