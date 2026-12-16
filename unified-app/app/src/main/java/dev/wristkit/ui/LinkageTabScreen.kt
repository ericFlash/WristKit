package dev.wristkit.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.wristkit.PlatformProfile
import dev.wristkit.wristlive.SourceSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun LinkageTabScreen(
    insets: PaddingValues,
    scrollModifier: Modifier,
    state: UnifiedConfigState,
    onOpenIslandSources: () -> Unit,
    onRefreshState: () -> Unit,
    onSetTargets: (List<SwitchTarget>, Boolean) -> Unit
) {
    val context = LocalContext.current
    var selectedSubTab by remember { mutableIntStateOf(0) }
    var enabled by remember { mutableStateOf(SourceSettings.isLinkageEnabled(context)) }
    var showBeta by remember { mutableStateOf(false) }
    // 内置补丁（NPatch/LSPatch 重签名宿主）场景不需要 Root，也不需要 LSPosed 作用域：
    // 模块已被注入宿主的全部进程，依赖图直接成立。只保留「宿主存在 + 平台支持」两个必要条件。
    val canEnable = !state.loading && state.hostInstalled && SourceSettings.isSupportedPhone() &&
        (state.inProcessMode || (state.rootAvailable && state.lsposed.isCoreReady))
    // 勿扰联动与闹钟联动仅小米系提供：OPPO 系实测无法可靠实现，入口直接隐藏。
    val showDnd = remember { PlatformProfile.supportsDndLinkage() }
    val showAlarm = remember { PlatformProfile.supportsAlarmLinkage() }
    val tabs = remember {
        buildList {
            add("实况窗")
            if (showDnd) add("勿扰联动")
            if (showAlarm) add("闹钟联动")
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(
                top = insets.calculateTopPadding() + 6.dp
            )
        ) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                SuperSwitch(
                    title = "手表联动总开关",
                    summary = when {
                        !SourceSettings.isSupportedPhone() -> "仅支持小米系与 ColorOS 系手机"
                        state.loading -> "正在检查运行环境"
                        state.inProcessMode -> if (!state.hostInstalled) {
                            "未检测到宿主，请先在运动健康内打开腕刻"
                        } else if (!enabled) {
                            "内置版已就绪，开启前请阅读 Beta 使用说明"
                        } else {
                            "已开启 Beta，可分别设置下方功能"
                        }
                        !state.rootAvailable -> "请授予 Root 权限"
                        !state.hostInstalled || !state.lsposed.isCoreReady -> "请安装华为运动健康并配置 LSPosed 作用域"
                        !enabled -> "默认关闭，开启前请阅读 Beta 使用说明"
                        else -> "已开启 Beta，可分别设置下方功能"
                    },
                    checked = enabled && canEnable,
                    enabled = canEnable,
                    onCheckedChange = { turnOn ->
                        if (turnOn) {
                            showBeta = true
                        } else {
                            SourceSettings.setLinkageEnabled(context, false)
                            enabled = false
                        }
                    }
                )
            }

            if (enabled && canEnable) {
                MiuixBlueTabRow(
                    tabs = tabs,
                    selectedIndex = selectedSubTab,
                    onSelected = { selectedSubTab = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                )
                val bottomPadding = insets.calculateBottomPadding()
                when (tabs[selectedSubTab]) {
                    "实况窗" -> SuperIslandLiveSubTab(scrollModifier, bottomPadding, state, onOpenIslandSources, onRefreshState)
                    "勿扰联动" -> DndSyncSubTab(scrollModifier, bottomPadding, state, onRefreshState)
                    else -> AlarmLinkageSubTab(scrollModifier, bottomPadding, state, onSetTargets)
                }
            }
        }

        LinkageBetaDialog(
            show = showBeta && canEnable,
            embeddedHint = state.inProcessMode,
            onCancel = { showBeta = false },
            onConfirm = {
                if (canEnable) {
                    SourceSettings.setLinkageEnabled(context, true)
                    enabled = true
                }
                showBeta = false
            }
        )
    }
}

@Composable
private fun LinkageBetaDialog(
    show: Boolean,
    embeddedHint: Boolean = false,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    var remaining by remember(show) { mutableIntStateOf(10) }
    LaunchedEffect(show) {
        if (!show) return@LaunchedEffect
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (remaining > 0) {
            delay(100L)
            remaining = ((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 999L)
                .div(1000L).toInt()
        }
    }
    CenteredMiuixDialogHost(show = show, onDismissRequest = onCancel) {
        Text("手表联动 Beta", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (embeddedHint) {
                "仅供尝鲜。当前为内置补丁版（腕刻已打包进华为运动健康），无需 Root、无需 LSPosed。" +
                    "当前在 FIT 5 Pro + ColorOS 上验证。\n\n" +
                    "• 需要开启华为运动健康的通知使用权（设置 → 通知与状态栏 → 通知使用权）。\n" +
                    "• 无 Root 时实况窗正文取自通知自带文案；倒计时/进度依赖 app 是否写入通知。\n" +
                    "• 勿扰联动与闹钟联动目前仅小米系提供，OPPO 系不展示对应入口。"
            } else {
                "仅供尝鲜。需要已 Root 且框架可用的小米系（HyperOS）或 ColorOS 系（OPPO / OnePlus / realme）手机，" +
                    "并通过 LSPosed 启用模块。当前在 FIT 5 Pro 上验证。\n\n" +
                    "• 需要开启华为运动健康的通知使用权。\n" +
                    "• 勿扰联动与闹钟联动目前仅小米系提供，OPPO 系不展示对应入口。"
            },
            style = MiuixTheme.textStyles.body2,
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
        )
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
            ActionButton(
                text = if (remaining == 0) "确认开启" else "确认（${remaining}s）",
                onClick = { if (remaining == 0) onConfirm() },
                enabled = remaining == 0,
                primary = true,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun AlarmLinkageSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onSetTargets: (List<SwitchTarget>, Boolean) -> Unit
) {
    val context = LocalContext.current
    val clockTarget = remember { SwitchTarget.Layout("watchlink.enabled", defaultEnabled = true) }
    var calendarAlarm by remember { mutableStateOf(SourceSettings.isCalendarAlarmEnabled(context)) }
    LazyColumn(
        modifier = scrollModifier.fillMaxSize().overScrollVertical(),
        contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 12.dp + bottomPadding)
    ) {
        item {
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(
                    title = "系统闹钟同步至手表",
                    summary = "需要在 LSPosed 中勾选${PlatformProfile.clockDisplayName()}。修改后重启华为运动健康生效",
                    checked = ConfigStore.isTargetChecked(state, clockTarget),
                    enabled = state.canWrite && state.deskClockInstalled,
                    onCheckedChange = { onSetTargets(listOf(clockTarget), it) }
                )
                // 该 Tab 仅小米系可见（supportsAlarmLinkage），日历闹钟恒可用。
                if (PlatformProfile.supportsAlarmLinkage()) {
                    SuperSwitch(
                        title = "日历闹钟同步至手表",
                        summary = "需要 Android 14+，在 LSPosed 中勾选日历，并在日程开启闹钟提醒",
                        enabled = android.os.Build.VERSION.SDK_INT >= 34 && ConfigStore.isTargetChecked(state, clockTarget),
                        checked = calendarAlarm,
                        onCheckedChange = {
                            calendarAlarm = it
                            SourceSettings.setCalendarAlarmEnabled(context, it)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SuperIslandLiveSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onOpenIslandSources: () -> Unit,
    onRefreshState: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var liveEnabled by remember { mutableStateOf(SourceSettings.isLiveEnabled(context)) }
    var syncAllFocus by remember { mutableStateOf(SourceSettings.isSyncAllFocus(context)) }
    var syncMedia by remember { mutableStateOf(SourceSettings.isSyncMedia(context)) }
    var syncCall by remember { mutableStateOf(SourceSettings.isSyncCall(context)) }

    val allSources = remember(state.loading, state.statusMessage) {
        SourceSettings.list(context).values.toList()
    }
    val checkedCount = remember(allSources, liveEnabled, syncAllFocus) {
        allSources.count { SourceSettings.enabled(context, it.pkg) }
    }
    val hasSystemCatalog = remember(allSources) { SourceSettings.hasXiaomiCatalog(context) }
    val isColoros = remember { PlatformProfile.family() == PlatformProfile.Family.COLOROS }
    // 选项按机型能力显隐，而不是摆一个永远拿不到数据的开关。
    // ColorOS 的系统电话未接入流体云，通话实况未验证且与华为健康自带的
    // 来电提醒重叠——入口按平台隐藏（小米超级岛通话卡语义契合，保留）。
    val supportsMediaLive = remember { PlatformProfile.supportsMediaLive() }
    val supportsCallLive = remember { PlatformProfile.supportsCallLive() }
    val supportsCatalog = remember { PlatformProfile.hasSourceCatalog() }
    val livePlatformName = if (isColoros) "流体云" else "超级岛"

    LazyColumn(
        modifier = scrollModifier
            .fillMaxSize()
            .overScrollVertical(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + bottomPadding)
    ) {
        if (!state.healthNotificationListenerEnabled) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    insideMargin = PaddingValues(14.dp)
                ) {
                    HomeDocksBanner(
                        title = "未开启运动健康通知使用权",
                        detail = "开启后才能拦截${livePlatformName}通知并转发至手表实况窗",
                        ok = false,
                        actionLabel = if (state.rootAvailable) "一键开启" else "去设置",
                        onAction = {
                            if (state.rootAvailable) {
                                scope.launch {
                                    val ok = ConfigStore.enableHealthNotificationListenerViaRoot(context)
                                    onRefreshState()
                                    if (!ok) openNotificationListenerSettings(context)
                                }
                            } else {
                                openNotificationListenerSettings(context)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        item { SmallTitle(text = "同步设置") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperSwitch(
                    title = "启用实况窗",
                    summary = "把${livePlatformName}卡片转译成手表实况窗",
                    checked = liveEnabled,
                    onCheckedChange = {
                        liveEnabled = it
                        SourceSettings.setLiveEnabled(context, it)
                    }
                )
                // 同步范围：二选一，比开关更直观——用户一眼知道当前生效模式。
                Text(
                    text = "同步范围",
                    style = MiuixTheme.textStyles.subtitle,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)
                )
                Spacer(Modifier.height(8.dp))
                MiuixBlueTabRow(
                    tabs = listOf("全部应用", "仅选中应用"),
                    selectedIndex = if (syncAllFocus) 0 else 1,
                    onSelected = { idx ->
                        syncAllFocus = idx == 0
                        SourceSettings.setSyncAllFocus(context, syncAllFocus)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                )
                Text(
                    text = if (syncAllFocus) {
                        "名单内的应用产生卡片即同步，无需逐个勾选；关掉某个开关 = 屏蔽该应用"
                    } else {
                        "只同步「选择应用」里勾选的应用，其余忽略"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                )
                Spacer(Modifier.height(4.dp))
                if (supportsMediaLive) {
                    SuperSwitch(
                        title = "媒体播放实况",
                        summary = if (isColoros) "转发哔哩哔哩/抖音/音乐播放卡到手表（探针采集）" else "转发媒体播放超级岛到手表",
                        checked = syncMedia,
                        enabled = liveEnabled,
                        onCheckedChange = {
                            syncMedia = it
                            SourceSettings.setSyncMedia(context, it)
                        }
                    )
                }
                if (supportsCallLive) {
                    SuperSwitch(
                        title = "通话状态实况",
                        checked = syncCall,
                        enabled = liveEnabled,
                        onCheckedChange = {
                            syncCall = it
                            SourceSettings.setSyncCall(context, it)
                        }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item { SmallTitle(text = "来源应用") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperArrow(
                    title = "选择应用",
                    summary = if (syncAllFocus) {
                        "默认同步全部，关掉某个开关 = 屏蔽该应用"
                    } else {
                        "已选 $checkedCount / ${allSources.size} 个 · 打开开关 = 转发"
                    },
                    onClick = onOpenIslandSources
                )
                if (supportsCatalog) {
                    // 超级岛来源名单是小米专属能力，ColorOS 没有对等目录可刷新。
                    SuperArrow(
                        title = "刷新系统超级岛名单",
                        summary = if (hasSystemCatalog) "已同步系统名单" else "打开小米焦点通知页自动获取",
                        onClick = { openXiaomiFocusSettings(context) }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

    }
}

@Composable
internal fun SuperIslandSourcesSubPage(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableIntStateOf(0) }
    val enabledMap = remember { mutableStateMapOf<String, Boolean>() }
    var showAddSource by remember { mutableStateOf(false) }
    // 手工添加/自动入册后要重算名单：remember 没有 key 就永远是首次那份快照。
    var listRevision by remember { mutableIntStateOf(0) }

    val allSources = remember(listRevision) {
        val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
        val list = SourceSettings.list(context).values.sortedWith { a, b ->
            collator.compare(a.title, b.title)
        }
        list.forEach { src ->
            // 显示生效态：全部应用模式下「从未设置」按开启显示（默认转发），
            // 用户关掉后才显示关闭——开关状态和实际转发行为保持一致。
            enabledMap[src.pkg] = SourceSettings.effectiveEnabled(context, src.pkg)
        }
        list
    }

    // 分类标签按平台改名：小米叫超级岛，ColorOS 叫流体云；媒体分类两个平台都可用。
    val isColoros = remember { PlatformProfile.family() == PlatformProfile.Family.COLOROS }
    // 官方模板适配全自动（后台建档+配对），不是用户可操作的选项——徽标与
    // 「官方模板」筛选都不展示；用户可感知的只有内容类型（媒体/通话）。
    val filterTabs = remember {
        listOf("全部", "已启用", "媒体")
    }
    val filteredSources = remember(allSources, searchQuery, selectedFilter, enabledMap.toMap()) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        allSources.filter { src ->
            val matchQuery = q.isEmpty()
                || src.title.lowercase(Locale.ROOT).contains(q)
                || src.pkg.lowercase(Locale.ROOT).contains(q)
            val matchFilter = when (selectedFilter) {
                1 -> enabledMap[src.pkg] == true
                2 -> (src.categories and (SourceSettings.MEDIA or SourceSettings.CALL)) != 0
                else -> true
            }
            matchQuery && matchFilter
        }
    }

    val totalChecked = enabledMap.values.count { it }

    CollapsingPage(
        title = "选择应用",
        onBack = onBack
    ) { insets, scrollModifier ->
        LazyColumn(
            modifier = scrollModifier
                .fillMaxSize()
                .consumeWindowInsets(insets)
                .overScrollVertical(),
            contentPadding = pageContentPadding(insets),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "filter_card") {
                SectionCard {
                    TextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = "搜索应用名称或包名",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    MiuixBlueTabRow(
                        tabs = filterTabs,
                        selectedIndex = selectedFilter,
                        onSelected = { selectedFilter = it },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ActionButton(
                            text = "全选（${filteredSources.size}）",
                            enabled = filteredSources.isNotEmpty(),
                            onClick = {
                                filteredSources.forEach { s ->
                                    enabledMap[s.pkg] = true
                                    SourceSettings.setEnabled(context, s.pkg, true)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            text = "清空",
                            enabled = filteredSources.isNotEmpty(),
                            onClick = {
                                filteredSources.forEach { s ->
                                    enabledMap[s.pkg] = false
                                    SourceSettings.setEnabled(context, s.pkg, false)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    // 场景代发卡（京东/美团这类）没有通知、没有 SDK 标记，宿主里也扫不到；
                    // 名单里没有的应用无法勾选，只能在这里手工指定。
                    ActionButton(
                        text = "添加来源应用",
                        onClick = { showAddSource = true },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "名单里找不到的场景代发来源（如某外卖、打车应用），点这里手工添加。",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    if (filteredSources.size < allSources.size) {
                        Text(
                            text = "按钮作用于当前筛选出的 ${filteredSources.size} 个应用",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }

            item(key = "count_title") {
                SmallTitle(
                    text = "应用列表（显示 ${filteredSources.size} · 已选 $totalChecked）",
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                )
            }

            item(key = "app_list") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    if (filteredSources.isEmpty()) {
                        BasicComponent(
                            title = "暂无匹配应用",
                            summary = if (isColoros) {
                                "请更换搜索关键词，或用上方「添加来源应用」手工指定"
                            } else {
                                "请更换搜索关键词或在上一页刷新系统超级岛名单"
                            }
                        )
                    } else {
                        filteredSources.forEach { src ->
                            // 行摘要：内容类型（媒体/通话）+ 包名。官方模板适配
                            // 全自动，不是用户可感知的信息，不展示徽标。
                            val summary = buildString {
                                val category = categoryBadge(src.categories)
                                if (category.isNotEmpty()) append(category).append(" · ")
                                append(src.pkg)
                            }
                            SuperSwitch(
                                title = src.title,
                                summary = summary,
                                checked = enabledMap[src.pkg] == true,
                                onCheckedChange = { next ->
                                    enabledMap[src.pkg] = next
                                    SourceSettings.setEnabled(context, src.pkg, next)
                                }
                            )
                        }
                    }
                }
            }
        }
        if (showAddSource) {
            AddSourceDialog(
                existing = allSources.map { it.pkg }.toSet(),
                onAdd = { pkg, label ->
                    val ok = SourceSettings.addManualSource(context, pkg, label)
                    if (ok) {
                        enabledMap[pkg] = true
                        listRevision++
                        Toast.makeText(context, "已添加并勾选：$pkg", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "包名格式不正确：$pkg", Toast.LENGTH_SHORT).show()
                    }
                    ok
                },
                onDismiss = { showAddSource = false }
            )
        }
    }
}

/**
 * 手工添加来源应用。
 *
 * <p>两条路：从已安装应用里挑（覆盖绝大多数场景），或直接输入包名
 * （包可见性挡掉的应用走这条）。已在本地的应用不给重复添加。
 */
@Composable
private fun AddSourceDialog(
    existing: Set<String>,
    onAdd: (String, String) -> Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var manualPkg by remember { mutableStateOf("") }
    var manualLabel by remember { mutableStateOf("") }
    val apps = remember {
        runCatching { SourceSettings.installedApps(context).toList() }.getOrDefault(emptyList())
    }
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) apps
        else apps.filter {
            it[1].lowercase(Locale.ROOT).contains(q) || it[0].lowercase(Locale.ROOT).contains(q)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(Modifier.padding(20.dp).fillMaxWidth().height(560.dp)) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text(text = "添加来源应用", style = MiuixTheme.textStyles.title3)
                Text(
                    text = "场景代发卡（京东/美团这类由系统流体云代发的应用）如果不在名单里，" +
                        "在这里指定它的包名。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
                Spacer(Modifier.height(8.dp))
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "搜索应用名称或包名",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f)) {
                    items(filtered.size) { index ->
                        val (pkg, label) = filtered[index]
                        val already = existing.contains(pkg)
                        SuperSwitch(
                            title = label,
                            summary = if (already) "$pkg · 已在名单" else pkg,
                            checked = already,
                            enabled = !already,
                            onCheckedChange = { if (!already) onAdd(pkg, label) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "找不到应用时直接输入包名",
                    style = MiuixTheme.textStyles.subtitle,
                    color = MiuixTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(6.dp))
                TextField(
                    value = manualPkg,
                    onValueChange = { manualPkg = it },
                    label = "包名，例如 com.jingdong.app.mall",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                TextField(
                    value = manualLabel,
                    onValueChange = { manualLabel = it },
                    label = "显示名（可留空）",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ActionButton(text = "关闭", onClick = onDismiss, modifier = Modifier.weight(1f))
                    ActionButton(
                        text = "添加",
                        enabled = manualPkg.isNotBlank(),
                        onClick = {
                            if (onAdd(manualPkg.trim(), manualLabel.trim())) {
                                manualPkg = ""
                                manualLabel = ""
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun DndSyncSubTab(
    scrollModifier: Modifier,
    bottomPadding: Dp,
    state: UnifiedConfigState,
    onRefreshState: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dndMode by remember { mutableIntStateOf(SourceSettings.getDndMode(context)) }
    var phoneDndOn by remember { mutableStateOf(SourceSettings.isPhoneDndActive(context)) }
    var policyGranted by remember { mutableStateOf(SourceSettings.hasDndPolicyAccess(context)) }
    var lastDir by remember { mutableStateOf(SourceSettings.getLastDndSyncDir(context)) }
    var lastTime by remember { mutableStateOf(SourceSettings.getLastDndSyncTime(context)) }
    var lastState by remember { mutableIntStateOf(SourceSettings.getLastDndSyncState(context)) }
    var status by remember { mutableStateOf(SourceSettings.getDndStatus(context)) }
    var passApps by remember { mutableStateOf(SourceSettings.getDndPassApps(context)) }
    var showPassPicker by remember { mutableStateOf(false) }

    val refreshLocal: () -> Unit = {
        dndMode = SourceSettings.getDndMode(context)
        phoneDndOn = SourceSettings.isPhoneDndActive(context)
        policyGranted = SourceSettings.hasDndPolicyAccess(context)
        lastDir = SourceSettings.getLastDndSyncDir(context)
        lastTime = SourceSettings.getLastDndSyncTime(context)
        lastState = SourceSettings.getLastDndSyncState(context)
        status = SourceSettings.getDndStatus(context)
    }

    val prefs = remember(context) { context.getSharedPreferences("sources", Context.MODE_PRIVATE) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key?.startsWith("dnd.") == true) refreshLocal()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val statusText = when (status) {
        "phone_permission" -> "请授予勿扰控制权限"
        "phone_failed" -> "手机系统未应用手表的勿扰状态"
        else -> ""
    }
    val lastSyncText = remember(lastDir, lastTime, lastState) {
        if (lastDir != "watch_to_phone" || lastTime <= 0L) "暂无记录"
        else {
            val stateText = if (lastState == 1) "开启" else "关闭"
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(lastTime))
            "手机已$stateText · $ts"
        }
    }
    val needsPolicyAccess = dndMode == SourceSettings.DND_WATCH_TO_PHONE

    LazyColumn(
        modifier = scrollModifier
            .fillMaxSize()
            .overScrollVertical(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + bottomPadding)
    ) {
        if (needsPolicyAccess && !policyGranted) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    insideMargin = PaddingValues(14.dp)
                ) {
                    HomeDocksBanner(
                        title = "未授予勿扰控制权限",
                        detail = "手表同步勿扰至手机需要勿扰控制权限",
                        ok = false,
                        actionLabel = if (state.rootAvailable) "一键开启" else "去设置",
                        onAction = {
                            if (state.rootAvailable) {
                                scope.launch {
                                    val ok = ConfigStore.grantDndPolicyViaRoot(context)
                                    refreshLocal()
                                    onRefreshState()
                                    if (!ok) openDndPolicySettings(context)
                                }
                            } else {
                                openDndPolicySettings(context)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        item { SmallTitle(text = "勿扰联动") }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                SuperSwitch(
                    title = "手表同步勿扰至手机",
                    summary = "在手表切换免打扰，手机跟随",
                    checked = dndMode == SourceSettings.DND_WATCH_TO_PHONE,
                    onCheckedChange = { checked ->
                        val mode = if (checked) SourceSettings.DND_WATCH_TO_PHONE else SourceSettings.DND_OFF
                        SourceSettings.setDndMode(context, mode)
                        refreshLocal()
                    }
                )
                SuperArrow(
                    title = "勿扰时仍推送到手表",
                    summary = if (passApps.isEmpty()) {
                        "未选择：勿扰期间全部拦截"
                    } else {
                        "已选 ${passApps.size} 个应用，勿扰期间照常推送"
                    },
                    onClick = { showPassPicker = true }
                )
                BasicComponent(
                    title = "手机勿扰状态",
                    endActions = {
                        Text(
                            text = if (phoneDndOn) "已开启" else "未开启",
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2
                        )
                    }
                )
                if (statusText.isNotEmpty()) {
                    BasicComponent(title = "联动状态", summary = statusText)
                }
                BasicComponent(
                    title = "最近联动记录",
                    endActions = {
                        Text(
                            text = lastSyncText,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2
                        )
                    }
                )
            }
            Spacer(Modifier.height(12.dp))
            if (showPassPicker) {
                DndPassPickerDialog(
                    selected = passApps,
                    onToggle = { pkg ->
                        val next = passApps.toMutableSet()
                        if (!next.add(pkg)) next.remove(pkg)
                        passApps = next
                        SourceSettings.setDndPassApps(context, next)
                    },
                    onDismiss = { showPassPicker = false }
                )
            }
        }

        item { SmallTitle(text = "快捷操作") }
        item {
            SectionCard(
                modifier = Modifier.padding(horizontal = 12.dp)
            ) {
                ActionButton(
                    text = "刷新当前状态",
                    onClick = {
                        refreshLocal()
                        onRefreshState()
                        Toast.makeText(context, "已刷新", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }
}

/**
 * 勿扰穿透应用选择器。
 *
 * 用 Dialog 承载而不是内嵌展开，因为宿主页面本身是 LazyColumn，
 * 嵌套一个可滚动的 LazyColumn 会触发无限高度约束。
 */
@Composable
private fun DndPassPickerDialog(
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    val apps = remember {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        runCatching {
            pm.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != context.packageName }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedWith(compareBy(Collator.getInstance(Locale.SIMPLIFIED_CHINESE)) { it.second })
        }.getOrDefault(emptyList())
    }
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter { it.second.contains(query, true) || it.first.contains(query, true) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(Modifier.padding(20.dp).fillMaxWidth().height(520.dp)) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text(text = "勿扰时仍推送到手表", style = MiuixTheme.textStyles.title3)
                Text(
                    text = "手机进入勿扰后，所选应用的通知仍会推送到手表。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
                Spacer(Modifier.height(8.dp))
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "搜索应用名称或包名",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f)) {
                    items(filtered.size) { index ->
                        val (pkg, label) = filtered[index]
                        SuperSwitch(
                            title = label,
                            summary = pkg,
                            checked = selected.contains(pkg),
                            onCheckedChange = { onToggle(pkg) }
                        )
                    }
                }
                ActionButton(text = "完成", onClick = onDismiss)
            }
        }
    }
}

/**
 * 内容类型徽标：媒体/通话。发现渠道（自动发现/系统登记）不再展示——
 * 名单准入本身已保证列表里都是有官方模板的应用，渠道信息没有用户价值。
 */
private fun categoryBadge(categories: Int): String {
    val parts = mutableListOf<String>()
    if ((categories and SourceSettings.MEDIA) != 0) parts.add("媒体")
    if ((categories and SourceSettings.CALL) != 0) parts.add("通话")
    return parts.joinToString(" · ")
}

internal fun openXiaomiFocusSettings(context: Context) {
    val ok = runCatching {
        context.startActivity(
            Intent("miui.settings.FOCUS_NOTIFICATION_SETTINGS")
                .putExtra("display_type", 5)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
    if (!ok) {
        Toast.makeText(context, "未找到小米超级岛焦点通知设置页", Toast.LENGTH_SHORT).show()
    }
}

internal fun openDndPolicySettings(context: Context) {
    val ok = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
    if (!ok) {
        Toast.makeText(context, "无法打开系统勿扰权限设置", Toast.LENGTH_SHORT).show()
    }
}

internal fun openNotificationListenerSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        Toast.makeText(context, "无法打开通知使用权设置", Toast.LENGTH_SHORT).show()
    }
}
