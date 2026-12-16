package dev.wristkit.ui

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Base64
import dev.wristkit.PlatformProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader

enum class AppThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色")
}

sealed class SwitchTarget {
    data class Layout(val key: String, val defaultEnabled: Boolean = false) : SwitchTarget()
    data class MultiLayout(val keys: List<String>, val defaultEnabled: Boolean = false) : SwitchTarget()
    data class SportItem(
        val itemKey: String,
        val legacyLayoutKey: String? = null,
        val defaultEnabled: Boolean = false
    ) : SwitchTarget()
    data class Detail(val key: String, val defaultEnabled: Boolean = true) : SwitchTarget()
}

data class ChildSwitchSpec(
    val label: String,
    val target: SwitchTarget,
    val summary: String? = null
)

sealed class SettingBlock {
    data class Single(
        val label: String,
        val target: SwitchTarget,
        val summary: String? = null
    ) : SettingBlock()

    data class ContainerGroup(
        val id: String,
        val parentLabel: String,
        val parentTarget: SwitchTarget,
        val parentSummary: String? = null,
        val defaultExpanded: Boolean = false,
        val children: List<ChildSwitchSpec>
    ) : SettingBlock()

    data class AggregateGroup(
        val id: String,
        val masterLabel: String,
        val masterSummary: String? = null,
        val defaultExpanded: Boolean = false,
        val children: List<ChildSwitchSpec>
    ) : SettingBlock()
}

data class SectionSpec(
    val title: String,
    val blocks: List<SettingBlock>
)

data class SportCategorySpec(
    val pageId: Int,
    val title: String,
    val tabKey: String,
    val isCommon: Boolean = false,
    val sections: List<SectionSpec>
)

data class UnifiedConfigState(
    val loading: Boolean = false,
    val inProcessMode: Boolean = false,
    val rootAvailable: Boolean = false,
    val hostInstalled: Boolean = false,
    val hostVersionName: String = "未检测到",
    val hostVersionMatched: Boolean = false,
    val deskClockInstalled: Boolean = true,
    val hostDataRoot: String = "/data/user/0/com.huawei.health",
    val trimConfigExists: Boolean = false,
    val detailPrefsExists: Boolean = false,
    val trimRawJson: JSONObject = JSONObject(),
    val layoutSwitches: Map<String, Boolean> = emptyMap(),
    val sportItems: Map<String, Boolean> = emptyMap(),
    val detailSwitches: Map<String, Boolean> = emptyMap(),
    val statusMessage: String = "",
    val hookStatus: String = "",
    val notificationGranted: Boolean = true,
    val dndPolicyGranted: Boolean = false,
    val healthNotificationListenerEnabled: Boolean = false,
    val miuiNotificationInstalled: Boolean = false,
    val lsposed: LsposedCheckResult = LsposedCheckResult()
) {
    val canWrite: Boolean get() = inProcessMode || rootAvailable
}

object ConfigStore {
    const val APP_VERSION_NAME = dev.wristkit.BuildConfig.VERSION_NAME
    const val APP_VERSION_CODE = dev.wristkit.BuildConfig.VERSION_CODE
    const val TARGET_HOST_VERSION = "17.0.10.330"
    const val GITHUB_URL = "https://github.com/huyj26/WristTrim"
    private const val TARGET_HOST_CODE = "1700010330"
    private const val HOST_PKG = "com.huawei.health"

    @Volatile
    private var cachedSuCommand: List<String>? = null

    val todaySections: List<SectionSpec> = listOf(
        SectionSpec(
            "顶部与看板（开启即隐藏）",
            listOf(
                SettingBlock.Single("右上角搜索", SwitchTarget.Layout("hide.health.search")),
                SettingBlock.Single("快捷入口", SwitchTarget.Layout("hide.health.quick_entries")),
                SettingBlock.Single("底部编辑卡片按钮", SwitchTarget.Layout("hide.health.edit_cards")),
                SettingBlock.ContainerGroup(
                    id = "today_rings",
                    parentLabel = "活动三环卡片",
                    parentTarget = SwitchTarget.Layout("hide.health.activity_rings"),
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("三环右侧按钮", SwitchTarget.Detail("HOME_RING_BUTTONS", defaultEnabled = true)),
                        ChildSwitchSpec("三环挑战", SwitchTarget.Detail("RINGS_CHALLENGE", defaultEnabled = true)),
                        ChildSwitchSpec("动一动点亮三环", SwitchTarget.Detail("RINGS_MOVE", defaultEnabled = true))
                    )
                )
            )
        ),
        SectionSpec(
            "推荐与资讯",
            listOf(
                SettingBlock.AggregateGroup(
                    id = "today_feed",
                    masterLabel = "首页推荐与资讯",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("今日推荐", SwitchTarget.Layout("hide.health.today_recommendation")),
                        ChildSwitchSpec("健康洞察", SwitchTarget.Layout("hide.health.insights")),
                        ChildSwitchSpec("健康头条", SwitchTarget.Layout("hide.health.headlines")),
                        ChildSwitchSpec("提示卡", SwitchTarget.Layout("hide.health.tips")),
                        ChildSwitchSpec("穿插推广卡", SwitchTarget.Layout("hide.health.promotion"))
                    )
                )
            )
        ),
        SectionSpec(
            "指标内页",
            listOf(
                SettingBlock.AggregateGroup(
                    id = "detail_sleep",
                    masterLabel = "睡眠",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("分析与音乐切换栏", SwitchTarget.Detail("SLEEP_TAB")),
                        ChildSwitchSpec("记录与午休操作栏", SwitchTarget.Detail("SLEEP_ACTIONS")),
                        ChildSwitchSpec("睡眠类型卡片", SwitchTarget.Detail("SLEEP_TYPE")),
                        ChildSwitchSpec("今日推荐", SwitchTarget.Detail("SLEEP_RECOMMENDED")),
                        ChildSwitchSpec("声景与小憩入口", SwitchTarget.Detail("SLEEP_AUDIO_ROW")),
                        ChildSwitchSpec("最新上线", SwitchTarget.Detail("SLEEP_NEW_RELEASES")),
                        ChildSwitchSpec("助眠音乐与白噪音", SwitchTarget.Detail("SLEEP_PERSONAL_MUSIC"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "detail_heart",
                    masterLabel = "心脏健康",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("心脏健康指南", SwitchTarget.Detail("HEART_GUIDE")),
                        ChildSwitchSpec("调息舒压护心", SwitchTarget.Detail("HEART_BREATH")),
                        ChildSwitchSpec("远程守护家人", SwitchTarget.Detail("HEART_GUARD")),
                        ChildSwitchSpec("其他推广卡", SwitchTarget.Detail("HEART_OTHER"))
                    )
                ),
                SettingBlock.Single("情绪健康：正念冥想及下方卡片", SwitchTarget.Detail("MOOD_TAIL")),
                SettingBlock.Single("血氧：血氧小知识", SwitchTarget.Detail("OXYGEN_KNOWLEDGE")),
                SettingBlock.Single("体重：今日食谱及下方卡片", SwitchTarget.Detail("WEIGHT_TAIL")),
                SettingBlock.AggregateGroup(
                    id = "detail_research",
                    masterLabel = "健康研究入口",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("睡眠健康研究", SwitchTarget.Detail("SLEEP_RESEARCH", defaultEnabled = false)),
                        ChildSwitchSpec("心脏健康研究", SwitchTarget.Detail("HEART_RESEARCH", defaultEnabled = false)),
                        ChildSwitchSpec("情绪创新研究", SwitchTarget.Detail("MOOD_RESEARCH", defaultEnabled = false)),
                        ChildSwitchSpec("血氧健康研究", SwitchTarget.Detail("OXYGEN_RESEARCH", defaultEnabled = false)),
                        ChildSwitchSpec("体温健康研究", SwitchTarget.Detail("TEMP_RESEARCH", defaultEnabled = false))
                    )
                )
            )
        )
    )

    val sportTopSection = SectionSpec(
        "顶部栏（开启即隐藏）",
        listOf(
            SettingBlock.AggregateGroup(
                id = "sport_top_bar",
                masterLabel = "运动页顶栏",
                defaultExpanded = false,
                children = listOf(
                    ChildSwitchSpec("分类切换栏", SwitchTarget.Layout("hide.sport.category_bar")),
                    ChildSwitchSpec("搜索框", SwitchTarget.Layout("hide.sport.search")),
                    ChildSwitchSpec("更多菜单", SwitchTarget.Layout("hide.sport.more_menu"))
                )
            )
        )
    )

    val sportCategories: List<SportCategorySpec> = listOf(
        SportCategorySpec(
            pageId = 258,
            title = "户外跑步",
            tabKey = "tab/258",
            isCommon = true,
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("跑量挑战横幅", SwitchTarget.SportItem("258/fixed/hide.sport.banner", defaultEnabled = true)),
                        SettingBlock.ContainerGroup(
                            id = "run_258_core",
                            parentLabel = "累计跑步主卡",
                            parentTarget = SwitchTarget.SportItem("258/fixed/hide.sport.run.summary", "hide.sport.run.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("路线", SwitchTarget.SportItem("258/fixed/hide.sport.run.route", "hide.sport.run.route")),
                                ChildSwitchSpec("设置目标", SwitchTarget.SportItem("258/fixed/goal")),
                                ChildSwitchSpec("热身", SwitchTarget.SportItem("258/fixed/hide.sport.run.warmup", "hide.sport.run.warmup")),
                                ChildSwitchSpec("开始", SwitchTarget.SportItem("258/fixed/hide.sport.run.begin", "hide.sport.run.begin")),
                                ChildSwitchSpec("音乐跑", SwitchTarget.SportItem("258/fixed/hide.sport.run.music", "hide.sport.run.music"))
                            )
                        ),
                        SettingBlock.Single("跑步必练", SwitchTarget.SportItem("258/fixed/hide.sport.run.training", "hide.sport.run.training")),
                        SettingBlock.ContainerGroup(
                            id = "run_258_quick",
                            parentLabel = "快捷入口",
                            parentTarget = SwitchTarget.SportItem("258/fixed/hide.sport.quick_entries"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("全部跑步课", SwitchTarget.SportItem("258/fixed/all_running")),
                                ChildSwitchSpec("跑步拉伸", SwitchTarget.SportItem("258/fixed/running_stretch")),
                                ChildSwitchSpec("智能训练", SwitchTarget.SportItem("258/fixed/smart_training")),
                                ChildSwitchSpec("跑步燃脂", SwitchTarget.SportItem("258/fixed/running_burn")),
                                ChildSwitchSpec("损伤防护", SwitchTarget.SportItem("258/fixed/injury_prevention"))
                            )
                        ),
                        SettingBlock.Single("热门跑步计划及以下卡片", SwitchTarget.SportItem("258/fixed/tail.hot_plans", defaultEnabled = true))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 264,
            title = "室内跑步",
            tabKey = "tab/264",
            isCommon = true,
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("跑量挑战横幅", SwitchTarget.SportItem("264/fixed/hide.sport.banner", defaultEnabled = true)),
                        SettingBlock.ContainerGroup(
                            id = "run_264_core",
                            parentLabel = "累计跑步主卡",
                            parentTarget = SwitchTarget.SportItem("264/fixed/hide.sport.run.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("设置目标", SwitchTarget.SportItem("264/fixed/goal")),
                                ChildSwitchSpec("热身", SwitchTarget.SportItem("264/fixed/hide.sport.run.warmup")),
                                ChildSwitchSpec("开始", SwitchTarget.SportItem("264/fixed/hide.sport.run.begin"))
                            )
                        ),
                        SettingBlock.Single("跑者室内训练及以下卡片", SwitchTarget.SportItem("264/fixed/tail.indoor_training", defaultEnabled = true))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 257,
            title = "步行",
            tabKey = "tab/257",
            isCommon = true,
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("月度健走横幅", SwitchTarget.SportItem("257/fixed/hide.sport.banner", defaultEnabled = true)),
                        SettingBlock.ContainerGroup(
                            id = "walk_257_core",
                            parentLabel = "累计步行主卡",
                            parentTarget = SwitchTarget.SportItem("257/fixed/hide.sport.run.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("设置目标", SwitchTarget.SportItem("257/fixed/goal")),
                                ChildSwitchSpec("热身", SwitchTarget.SportItem("257/fixed/hide.sport.run.warmup")),
                                ChildSwitchSpec("开始", SwitchTarget.SportItem("257/fixed/hide.sport.run.begin"))
                            )
                        ),
                        SettingBlock.ContainerGroup(
                            id = "walk_257_tail",
                            parentLabel = "推荐好课及以下卡片",
                            parentTarget = SwitchTarget.SportItem("257/fixed/tail.recommended", defaultEnabled = true),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("热身拉伸专区", SwitchTarget.SportItem("257/fixed/warmup_stretch"))
                            )
                        )
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 259,
            title = "骑行",
            tabKey = "tab/259",
            isCommon = true,
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.ContainerGroup(
                            id = "cycle_259_core",
                            parentLabel = "累计骑行主卡",
                            parentTarget = SwitchTarget.SportItem("259/fixed/hide.sport.run.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("路线", SwitchTarget.SportItem("259/fixed/hide.sport.run.route")),
                                ChildSwitchSpec("设置目标", SwitchTarget.SportItem("259/fixed/goal")),
                                ChildSwitchSpec("热身", SwitchTarget.SportItem("259/fixed/hide.sport.run.warmup")),
                                ChildSwitchSpec("开始", SwitchTarget.SportItem("259/fixed/hide.sport.run.begin"))
                            )
                        ),
                        SettingBlock.ContainerGroup(
                            id = "cycle_259_tail",
                            parentLabel = "骑行必备及以下卡片",
                            parentTarget = SwitchTarget.SportItem("259/fixed/tail.cycling_essentials", defaultEnabled = true),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("骑行必备", SwitchTarget.SportItem("259/fixed/cycling_essentials")),
                                ChildSwitchSpec("进阶专区", SwitchTarget.SportItem("259/fixed/advanced"))
                            )
                        )
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 500001,
            title = "推荐",
            tabKey = "tab/500001",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("活动横幅", SwitchTarget.SportItem("500001/fixed/hide.sport.banner", "hide.sport.banner")),
                        SettingBlock.ContainerGroup(
                            id = "rec_500001_quick",
                            parentLabel = "快捷入口",
                            parentTarget = SwitchTarget.SportItem("500001/fixed/hide.sport.quick_entries", "hide.sport.quick_entries"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("高尔夫课", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.golf", "hide.sport.entry.golf")),
                                ChildSwitchSpec("有氧跳绳", SwitchTarget.SportItem("500001/fixed/aerobic_rope")),
                                ChildSwitchSpec("达标自测", SwitchTarget.SportItem("500001/fixed/fitness_test")),
                                ChildSwitchSpec("跑步健走", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.walk_run", "hide.sport.entry.walk_run")),
                                ChildSwitchSpec("古法养生", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.traditional", "hide.sport.entry.traditional")),
                                ChildSwitchSpec("增肌塑形", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.muscle", "hide.sport.entry.muscle")),
                                ChildSwitchSpec("燃脂瘦身", SwitchTarget.SportItem("500001/fixed/fat_burning")),
                                ChildSwitchSpec("大师瑜伽", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.master_yoga", "hide.sport.entry.master_yoga")),
                                ChildSwitchSpec("热汗舞蹈", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.dance", "hide.sport.entry.dance")),
                                ChildSwitchSpec("泰拳搏击", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.muay_thai", "hide.sport.entry.muay_thai")),
                                ChildSwitchSpec("普拉提课", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.pilates", "hide.sport.entry.pilates")),
                                ChildSwitchSpec("拉伸放松", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.stretch", "hide.sport.entry.stretch")),
                                ChildSwitchSpec("骑行课程", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.cycling", "hide.sport.entry.cycling")),
                                ChildSwitchSpec("蓝星环游", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.blue_star", "hide.sport.entry.blue_star")),
                                ChildSwitchSpec("跑力提升", SwitchTarget.SportItem("500001/fixed/hide.sport.entry.run_power", "hide.sport.entry.run_power"))
                            )
                        ),
                        SettingBlock.Single("最新上线", SwitchTarget.SportItem("500001/fixed/hide.sport.latest", "hide.sport.latest")),
                        SettingBlock.Single("今日动一动", SwitchTarget.SportItem("500001/fixed/hide.sport.today", "hide.sport.today")),
                        SettingBlock.Single("更多好课", SwitchTarget.SportItem("500001/fixed/hide.sport.more_courses", "hide.sport.more_courses")),
                        SettingBlock.Single("明星教练", SwitchTarget.SportItem("500001/fixed/hide.sport.coaches", "hide.sport.coaches"))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 2,
            title = "计划",
            tabKey = "tab/2",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.ContainerGroup(
                            id = "plan_2_cards",
                            parentLabel = "计划卡片",
                            parentTarget = SwitchTarget.SportItem("2/fixed/hide.sport.plan.cards", "hide.sport.plan.cards"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("智能体重管理", SwitchTarget.SportItem("2/fixed/hide.sport.plan.weight", "hide.sport.plan.weight")),
                                ChildSwitchSpec("智能训练计划", SwitchTarget.SportItem("2/fixed/hide.sport.plan.training", "hide.sport.plan.training"))
                            )
                        )
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 137,
            title = "瑜伽",
            tabKey = "tab/137",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.ContainerGroup(
                            id = "yoga_137_my",
                            parentLabel = "我的瑜伽课程",
                            parentTarget = SwitchTarget.SportItem("137/fixed/my_yoga"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("去选课按钮", SwitchTarget.SportItem("137/fixed/choose_course"))
                            )
                        ),
                        SettingBlock.Single("即刻舒缓放松", SwitchTarget.SportItem("137/fixed/relax")),
                        SettingBlock.Single("唤醒身体活力", SwitchTarget.SportItem("137/fixed/awaken")),
                        SettingBlock.Single("练完睡个好觉", SwitchTarget.SportItem("137/fixed/sleep")),
                        SettingBlock.Single("塑形气质提升", SwitchTarget.SportItem("137/fixed/shape")),
                        SettingBlock.Single("热辣高效瘦身", SwitchTarget.SportItem("137/fixed/burn"))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 10001,
            title = "健身",
            tabKey = "tab/10001",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("活动横幅", SwitchTarget.SportItem("10001/fixed/hide.sport.banner", "hide.sport.banner")),
                        SettingBlock.ContainerGroup(
                            id = "fit_10001_sum",
                            parentLabel = "运动时长概览",
                            parentTarget = SwitchTarget.SportItem("10001/fixed/hide.sport.fitness.summary", "hide.sport.fitness.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("全部课程按钮", SwitchTarget.SportItem("10001/fixed/all_courses"))
                            )
                        ),
                        SettingBlock.ContainerGroup(
                            id = "fit_10001_my",
                            parentLabel = "我的健身课程",
                            parentTarget = SwitchTarget.SportItem("10001/fixed/hide.sport.fitness.my_courses", "hide.sport.fitness.my_courses"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("去选课按钮", SwitchTarget.SportItem("10001/fixed/choose_course"))
                            )
                        ),
                        SettingBlock.Single("一周五练计划", SwitchTarget.SportItem("10001/fixed/hide.sport.fitness.weekly_plan", "hide.sport.fitness.weekly_plan")),
                        SettingBlock.Single("热门减脂计划", SwitchTarget.SportItem("10001/fixed/fat_loss_plans")),
                        SettingBlock.Single("推荐好课", SwitchTarget.SportItem("10001/fixed/recommended")),
                        SettingBlock.Single("健身计划", SwitchTarget.SportItem("10001/fixed/fitness_plans")),
                        SettingBlock.Single("动作库", SwitchTarget.SportItem("10001/fixed/exercise_library"))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 286,
            title = "高尔夫",
            tabKey = "tab/286",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.Single("球场地图", SwitchTarget.SportItem("286/fixed/course_map")),
                        SettingBlock.Single("球场模式指南", SwitchTarget.SportItem("286/fixed/guide")),
                        SettingBlock.Single("职业球手秘籍", SwitchTarget.SportItem("286/fixed/pro_tips"))
                    )
                )
            )
        ),
        SportCategorySpec(
            pageId = 283,
            title = "跳绳",
            tabKey = "tab/283",
            sections = listOf(
                SectionSpec(
                    "模块",
                    listOf(
                        SettingBlock.ContainerGroup(
                            id = "rope_283_core",
                            parentLabel = "累计跳绳主卡",
                            parentTarget = SwitchTarget.SportItem("283/fixed/hide.sport.run.summary"),
                            defaultExpanded = false,
                            children = listOf(
                                ChildSwitchSpec("自由跳", SwitchTarget.SportItem("283/fixed/goal")),
                                ChildSwitchSpec("热身", SwitchTarget.SportItem("283/fixed/hide.sport.run.warmup")),
                                ChildSwitchSpec("开始", SwitchTarget.SportItem("283/fixed/hide.sport.run.begin"))
                            )
                        ),
                        SettingBlock.Single("跳绳必备", SwitchTarget.SportItem("283/fixed/rope_essentials")),
                        SettingBlock.Single("跳绳挑战", SwitchTarget.SportItem("283/fixed/rope_challenges"))
                    )
                )
            )
        )
    )

    val deviceSections: List<SectionSpec> = listOf(
        SectionSpec(
            "顶部与商城（开启即隐藏）",
            listOf(
                SettingBlock.Single("右上角搜索", SwitchTarget.Layout("hide.device.search")),
                SettingBlock.Single("更多菜单", SwitchTarget.Layout("hide.device.menu")),
                SettingBlock.ContainerGroup(
                    id = "dev_store_group",
                    parentLabel = "内置商城与顶部切换栏",
                    parentTarget = SwitchTarget.MultiLayout(listOf("hide.device.tab_switcher", "hide.device.store")),
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("商城标签", SwitchTarget.Layout("hide.device.tab.store")),
                        ChildSwitchSpec("设备标签", SwitchTarget.Layout("hide.device.tab.device"))
                    )
                )
            )
        ),
        SectionSpec(
            "我的设备",
            listOf(
                SettingBlock.ContainerGroup(
                    id = "dev_primary_card",
                    parentLabel = "当前设备主卡",
                    parentTarget = SwitchTarget.Layout("hide.device.primary_card"),
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("添加设备占位卡", SwitchTarget.Layout("hide.device.add_device"))
                    )
                ),
                SettingBlock.Single("全部设备列表", SwitchTarget.Layout("hide.device.device_list")),
                SettingBlock.Single("我的手表", SwitchTarget.Layout("hide.device.my_watch")),
                SettingBlock.Single("表盘市场", SwitchTarget.Layout("hide.device.watch_faces")),
                SettingBlock.Single("常用功能", SwitchTarget.Layout("hide.device.functions")),
                SettingBlock.Single("特色功能", SwitchTarget.Layout("hide.device.features")),
                SettingBlock.ContainerGroup(
                    id = "dev_tips_group",
                    parentLabel = "底部提示与设置",
                    parentTarget = SwitchTarget.Layout("hide.device.tips"),
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("通用设置", SwitchTarget.Layout("hide.device.general_settings")),
                        ChildSwitchSpec("手表防断连保护", SwitchTarget.Layout("hide.device.disconnect_protection"))
                    )
                )
            )
        ),
        SectionSpec(
            "提示与推广",
            listOf(
                SettingBlock.AggregateGroup(
                    id = "dev_prompts",
                    masterLabel = "顶部状态提示条",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("自动升级提示", SwitchTarget.Layout("hide.device.auto_upgrade_prompt")),
                        ChildSwitchSpec("附近设备权限提示", SwitchTarget.Layout("hide.device.nearby_permission_prompt")),
                        ChildSwitchSpec("自动切换提示", SwitchTarget.Layout("hide.device.auto_switch_prompt")),
                        ChildSwitchSpec("共享设备提示", SwitchTarget.Layout("hide.device.shared_prompt"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "dev_promo",
                    masterLabel = "底部推荐与活动",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("推荐设备", SwitchTarget.Layout("hide.device.recommended")),
                        ChildSwitchSpec("活动横幅", SwitchTarget.Layout("hide.device.marketing"))
                    )
                )
            )
        )
    )

    val mineSections: List<SectionSpec> = listOf(
        SectionSpec(
            "页面模块（开启即隐藏）",
            listOf(
                SettingBlock.Single("我的页红点与角标", SwitchTarget.Layout("hide.mine.badges")),
                SettingBlock.AggregateGroup(
                    id = "mine_header",
                    masterLabel = "账号与会员",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("消息图标", SwitchTarget.Layout("hide.mine.messages")),
                        ChildSwitchSpec("头像与资料", SwitchTarget.Layout("hide.mine.account")),
                        ChildSwitchSpec("会员横幅", SwitchTarget.Layout("hide.mine.vip"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "mine_grid",
                    masterLabel = "中部四宫格",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("我的群组", SwitchTarget.Layout("hide.mine.group")),
                        ChildSwitchSpec("家庭空间", SwitchTarget.Layout("hide.mine.family")),
                        ChildSwitchSpec("年度目标", SwitchTarget.Layout("hide.mine.annual_goal")),
                        ChildSwitchSpec("周月年报", SwitchTarget.Layout("hide.mine.reports"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "mine_medals",
                    masterLabel = "勋章与活动",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("我的勋章", SwitchTarget.Layout("hide.mine.medals")),
                        ChildSwitchSpec("中部活动横幅", SwitchTarget.Layout("hide.mine.marketing"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "mine_data",
                    masterLabel = "数据与记录",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("我的成就", SwitchTarget.Layout("hide.mine.achievements")),
                        ChildSwitchSpec("我的数据", SwitchTarget.Layout("hide.mine.data")),
                        ChildSwitchSpec("课程与计划", SwitchTarget.Layout("hide.mine.courses_plans")),
                        ChildSwitchSpec("我的活动", SwitchTarget.Layout("hide.mine.activities")),
                        ChildSwitchSpec("我的路线", SwitchTarget.Layout("hide.mine.routes")),
                        ChildSwitchSpec("个人资料", SwitchTarget.Layout("hide.mine.profile"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "mine_orders",
                    masterLabel = "订单与服务",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("我的订单", SwitchTarget.Layout("hide.mine.orders")),
                        ChildSwitchSpec("我的资产", SwitchTarget.Layout("hide.mine.assets_rewards")),
                        ChildSwitchSpec("创新研究实验室", SwitchTarget.Layout("hide.mine.ihealth_labs"))
                    )
                ),
                SettingBlock.AggregateGroup(
                    id = "mine_system",
                    masterLabel = "系统菜单",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("设置", SwitchTarget.Layout("hide.mine.settings")),
                        ChildSwitchSpec("隐私管理", SwitchTarget.Layout("hide.mine.privacy")),
                        ChildSwitchSpec("帮助与客服", SwitchTarget.Layout("hide.mine.help")),
                        ChildSwitchSpec("问题与建议", SwitchTarget.Layout("hide.mine.feedback")),
                        ChildSwitchSpec("检查更新", SwitchTarget.Layout("hide.mine.update")),
                        ChildSwitchSpec("关于", SwitchTarget.Layout("hide.mine.about"))
                    )
                )
            )
        )
    )

    val bottomNavSections: List<SectionSpec> = listOf(
        SectionSpec(
            "红点与角标（开启即隐藏）",
            listOf(
                SettingBlock.AggregateGroup(
                    id = "global_badges",
                    masterLabel = "全软件红点与角标",
                    defaultExpanded = false,
                    children = listOf(
                        ChildSwitchSpec("底栏红点与角标", SwitchTarget.Layout("hide.bottom.badges")),
                        ChildSwitchSpec("我的页红点与角标", SwitchTarget.Layout("hide.mine.badges"))
                    )
                )
            )
        ),
        SectionSpec(
            "底部导航栏",
            listOf(
                SettingBlock.Single("今日", SwitchTarget.Layout("hide.bottom.health")),
                SettingBlock.Single("运动", SwitchTarget.Layout("hide.bottom.sport")),
                SettingBlock.Single("会员", SwitchTarget.Layout("hide.bottom.member")),
                SettingBlock.Single("设备", SwitchTarget.Layout("hide.bottom.device")),
                SettingBlock.Single("我的", SwitchTarget.Layout("hide.bottom.mine"))
            )
        )
    )

    private val allDetailDefaults: Map<String, Boolean> = mapOf(
        "HOME_RING_BUTTONS" to true,
        "RINGS_CHALLENGE" to true,
        "RINGS_MOVE" to true,
        "SLEEP_TAB" to true,
        "SLEEP_ACTIONS" to true,
        "SLEEP_TYPE" to true,
        "SLEEP_RECOMMENDED" to true,
        "SLEEP_RESEARCH" to false,
        "SLEEP_AUDIO_ROW" to true,
        "SLEEP_NEW_RELEASES" to true,
        "SLEEP_PERSONAL_MUSIC" to true,
        "HEART_GUIDE" to true,
        "HEART_BREATH" to true,
        "HEART_GUARD" to true,
        "HEART_RESEARCH" to false,
        "HEART_OTHER" to true,
        "MOOD_TAIL" to true,
        "MOOD_RESEARCH" to false,
        "OXYGEN_KNOWLEDGE" to true,
        "OXYGEN_RESEARCH" to false,
        "TEMP_RESEARCH" to false,
        "WEIGHT_TAIL" to true
    )

    fun isTargetChecked(state: UnifiedConfigState, target: SwitchTarget): Boolean {
        return when (target) {
            is SwitchTarget.Layout -> state.layoutSwitches[target.key] ?: target.defaultEnabled
            is SwitchTarget.MultiLayout -> target.keys.all { state.layoutSwitches[it] ?: target.defaultEnabled }
            is SwitchTarget.SportItem -> {
                state.sportItems[target.itemKey]?.let { return it }
                target.legacyLayoutKey?.let { lk -> state.layoutSwitches[lk]?.let { return it } }
                target.defaultEnabled
            }
            is SwitchTarget.Detail -> state.detailSwitches[target.key] ?: target.defaultEnabled
        }
    }

    suspend fun setTargets(
        context: Context,
        state: UnifiedConfigState,
        targets: List<SwitchTarget>,
        value: Boolean
    ): UnifiedConfigState = withContext(Dispatchers.IO) {
        var needWriteTrim = false
        var needWriteDetail = false
        val doc = buildMergedTrimJson(state)
        val layoutObj = doc.getJSONObject("layout")
        val sportItemsObj = doc.getJSONObject("sport").getJSONObject("items")

        val nextLayout = state.layoutSwitches.toMutableMap()
        val nextSport = state.sportItems.toMutableMap()
        val nextDetail = state.detailSwitches.toMutableMap()

        for (t in targets) {
            when (t) {
                is SwitchTarget.Layout -> {
                    layoutObj.put(t.key, value)
                    nextLayout[t.key] = value
                    needWriteTrim = true
                }
                is SwitchTarget.MultiLayout -> {
                    for (k in t.keys) {
                        layoutObj.put(k, value)
                        nextLayout[k] = value
                    }
                    needWriteTrim = true
                }
                is SwitchTarget.SportItem -> {
                    sportItemsObj.put(t.itemKey, value)
                    nextSport[t.itemKey] = value
                    if (t.legacyLayoutKey != null) {
                        layoutObj.put(t.legacyLayoutKey, value)
                        nextLayout[t.legacyLayoutKey] = value
                    }
                    needWriteTrim = true
                }
                is SwitchTarget.Detail -> {
                    nextDetail[t.key] = value
                    needWriteDetail = true
                }
            }
        }

        val ok = persistFiles(
            context = context,
            state = state,
            trimJson = if (needWriteTrim) doc.toString() else null,
            detailXml = if (needWriteDetail) buildSharedPrefsXml(nextDetail) else null
        )

        val activeCount = nextLayout.values.count { it } + nextSport.values.count { it }
        state.copy(
            trimConfigExists = state.trimConfigExists || needWriteTrim,
            detailPrefsExists = state.detailPrefsExists || needWriteDetail,
            trimRawJson = doc,
            layoutSwitches = nextLayout,
            sportItems = nextSport,
            detailSwitches = nextDetail,
            statusMessage = if (ok) "已启用 $activeCount 项规则" else "写入失败"
        )
    }

    suspend fun saveAll(context: Context, state: UnifiedConfigState): Pair<Boolean, UnifiedConfigState> =
        withContext(Dispatchers.IO) {
            if (!state.canWrite) return@withContext false to state
            val doc = buildMergedTrimJson(state)
            val detailXml = buildSharedPrefsXml(state.detailSwitches)
            val ok = persistFiles(context, state, doc.toString(), detailXml)
            val activeCount = state.layoutSwitches.values.count { it } + state.sportItems.values.count { it }
            ok to state.copy(
                trimConfigExists = state.trimConfigExists || ok,
                detailPrefsExists = state.detailPrefsExists || ok,
                trimRawJson = doc,
                statusMessage = if (ok) "已保存（启用 $activeCount 项规则）" else "保存失败"
            )
        }

    fun exportBackupJson(state: UnifiedConfigState, themeMode: AppThemeMode): String {
        val trimJson = buildMergedTrimJson(state)
        val detailJson = JSONObject()
        for ((k, defVal) in allDetailDefaults) {
            detailJson.put(k, state.detailSwitches[k] ?: defVal)
        }
        for ((k, v) in state.detailSwitches) {
            if (!detailJson.has(k)) detailJson.put(k, v)
        }
        return JSONObject().apply {
            put("backup_format", "huawei_health_assistant_backup")
            put("backup_version", 2)
            put("app_version", APP_VERSION_NAME)
            put("theme_mode", themeMode.name)
            put("trim_config", trimJson)
            put("detail_switches", detailJson)
        }.toString(2)
    }

    fun exportFullBackupJson(context: Context, state: UnifiedConfigState, themeMode: AppThemeMode): String {
        val root = JSONObject(exportBackupJson(state, themeMode))
        val linkageObj = JSONObject().apply {
            put("live_enabled", dev.wristkit.wristlive.SourceSettings.isLiveEnabled(context))
            put("sync_all_focus", dev.wristkit.wristlive.SourceSettings.isSyncAllFocus(context))
            put("sync_media", dev.wristkit.wristlive.SourceSettings.isSyncMedia(context))
            put("sync_call", dev.wristkit.wristlive.SourceSettings.isSyncCall(context))
            put("calendar_alarm_enabled", dev.wristkit.wristlive.SourceSettings.isCalendarAlarmEnabled(context))
            put("dnd_mode", dev.wristkit.wristlive.SourceSettings.getDndPreference(context))
            val enabledPkgs = org.json.JSONArray()
            dev.wristkit.wristlive.SourceSettings.list(context).keys.forEach { pkg ->
                if (dev.wristkit.wristlive.SourceSettings.enabled(context, pkg)) {
                    enabledPkgs.put(pkg)
                }
            }
            put("enabled_sources", enabledPkgs)
        }
        root.put("linkage", linkageObj)
        return root.toString(2)
    }

    suspend fun importBackupJson(
        context: Context,
        current: UnifiedConfigState,
        rawText: String
    ): Triple<Boolean, UnifiedConfigState, AppThemeMode?> = withContext(Dispatchers.IO) {
        if (!current.canWrite) return@withContext Triple(false, current, null)
        try {
            val parsed = JSONObject(rawText.trim())
            val isWrapped = parsed.has("trim_config") ||
                parsed.optString("backup_format") == "huawei_health_assistant_backup"
            val trimDoc = if (isWrapped) {
                parsed.optJSONObject("trim_config") ?: JSONObject()
            } else {
                parsed
            }
            if (!trimDoc.has("schema_version")) trimDoc.put("schema_version", 4)
            if (!trimDoc.has("layout")) trimDoc.put("layout", JSONObject().put("enabled", true))

            val nextDetails = LinkedHashMap<String, Boolean>()
            for ((k, defVal) in allDetailDefaults) {
                nextDetails[k] = current.detailSwitches[k] ?: defVal
            }
            if (isWrapped) {
                val detailObj = parsed.optJSONObject("detail_switches")
                if (detailObj != null) {
                    val keys = detailObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (detailObj.opt(k) is Boolean) {
                            nextDetails[k] = detailObj.optBoolean(k)
                        }
                    }
                }
            }

            val restoredTheme = if (isWrapped && parsed.has("theme_mode")) {
                runCatching { AppThemeMode.valueOf(parsed.getString("theme_mode")) }.getOrNull()
            } else null

            if (isWrapped) {
                parsed.optJSONObject("linkage")?.let { link ->
                    if (link.has("live_enabled")) {
                        dev.wristkit.wristlive.SourceSettings.setLiveEnabled(context, link.optBoolean("live_enabled", true))
                    }
                    if (link.has("sync_all_focus")) {
                        dev.wristkit.wristlive.SourceSettings.setSyncAllFocus(context, link.optBoolean("sync_all_focus", false))
                    }
                    if (link.has("sync_media")) {
                        dev.wristkit.wristlive.SourceSettings.setSyncMedia(context, link.optBoolean("sync_media", false))
                    }
                    if (link.has("sync_call")) {
                        dev.wristkit.wristlive.SourceSettings.setSyncCall(context, link.optBoolean("sync_call", false))
                    }
                    if (link.has("dnd_mode")) {
                        dev.wristkit.wristlive.SourceSettings.setDndMode(context, link.optInt("dnd_mode", 0))
                    }
                    if (link.has("calendar_alarm_enabled")) {
                        dev.wristkit.wristlive.SourceSettings.setCalendarAlarmEnabled(
                            context, link.optBoolean("calendar_alarm_enabled")
                        )
                    }
                    link.optJSONArray("enabled_sources")?.let { arr ->
                        val selected = mutableSetOf<String>()
                        for (i in 0 until arr.length()) {
                            arr.optString(i)?.takeIf { it.isNotBlank() }?.let { selected.add(it) }
                        }
                        dev.wristkit.wristlive.SourceSettings.list(context).keys.forEach { pkg ->
                            dev.wristkit.wristlive.SourceSettings.setEnabled(context, pkg, selected.contains(pkg))
                        }
                    }
                }
            }

            val ok = persistFiles(context, current, trimDoc.toString(), buildSharedPrefsXml(nextDetails))
            if (!ok) return@withContext Triple(false, current, null)
            val reloaded = load(context)
            Triple(true, reloaded, restoredTheme)
        } catch (_: Throwable) {
            Triple(false, current, null)
        }
    }

    suspend fun load(context: Context): UnifiedConfigState = withContext(Dispatchers.IO) {
        // 先拉宿主暂存的「场景代发来源发现」：ColorOS 禁止宿主冷启动本模块进程，
        // 入册数据在宿主侧等着，用户打开界面这一刻才能交接（见 ObservedReceiver）。
        //
        // 内置补丁版：ObservedReceiver 是模块 APK 清单里的静态接收器，补丁框架只注入
        // dex/assets、不合并清单，所以它不存在，ACTION_PULL 拉取会白等满 1200ms。
        // 但暂存本身是有的——宿主 :DaemonService 与界面同包名同 UID，直接读盘即可，
        // 场景代发来源（京东/美团这类）照样能自动入册。
        if (context.packageName != HOST_PKG) {
            pullPendingObserved(context)
        } else {
            dev.wristkit.wristlive.SourceSettings.consumePendingObserved(context)
        }
        if (context.packageName == HOST_PKG) {
            return@withContext loadInProcess(context)
        }
        loadViaRoot(context)
    }

    /**
     * 有序广播拉取宿主暂存的发现列表并落盘 OBSERVED 分组。
     *
     * <p>宿主收到 {@link dev.wristkit.wristlive.ObservedReceiver#ACTION_PULL} 后
     * 把暂存 JSON 填进结果包，这里逐条 {@code markObservedLocal}。等不到结果
     * （监听器未连接等）就跳过，下次打开再拉。
     */
    private fun pullPendingObserved(context: Context) {
        val latch = java.util.concurrent.CountDownLatch(1)
        val pull = Intent(dev.wristkit.wristlive.ObservedReceiver.ACTION_PULL)
            .setPackage(dev.wristkit.wristlive.ObservedReceiver.HOST_PACKAGE)
        try {
            context.sendOrderedBroadcast(pull, null, object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        val raw = getResultExtras(true)
                            ?.getString(dev.wristkit.wristlive.ObservedReceiver.EXTRA_ENTRIES)
                        if (!raw.isNullOrEmpty()) {
                            val map = JSONObject(raw)
                            val keys = map.keys()
                            while (keys.hasNext()) {
                                val pkg = keys.next()
                                dev.wristkit.wristlive.SourceSettings.markObservedLocal(
                                    context, pkg, map.optString(pkg))
                            }
                        }
                    } catch (_: Throwable) {
                        // 解析失败不影响界面加载。
                    }
                    latch.countDown()
                }
            }, null, 0, null, null)
        } catch (_: Throwable) {
            latch.countDown()
            return
        }
        latch.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /**
     * Direct zero-Root file I/O when running inside com.huawei.health (LSPatch or In-App Miuix host).
     */
    private fun loadInProcess(hostCtx: Context): UnifiedConfigState {
        val trimFile = File(hostCtx.noBackupFilesDir, "huawei_trim/config.json")
        val detailFile = File(File(hostCtx.dataDir, "shared_prefs"), "codex_health_detail_trim.xml")
        val rawTrim = runCatching { if (trimFile.isFile) trimFile.readText(Charsets.UTF_8) else null }.getOrNull()
        val rawDetail = runCatching { if (detailFile.isFile) detailFile.readText(Charsets.UTF_8) else null }.getOrNull()

        var vName = "未知版本"
        var vCode = ""
        runCatching {
            val info = hostCtx.packageManager.getPackageInfo(HOST_PKG, 0)
            if (info != null) {
                vName = info.versionName ?: vName
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
                vCode = code.toString()
            }
        }
        val clockInstalled = runCatching {
            // 系统时钟包名随厂商变化，交给平台档案按家族解析。
            hostCtx.packageManager.getPackageInfo(PlatformProfile.clockPackage(hostCtx), 0) != null
        }.getOrDefault(false)

        return parseIntoState(
            context = hostCtx,
            inProcess = true,
            rootAvailable = false,
            hostInstalled = true,
            vName = vName,
            vCode = vCode,
            clockInstalled = clockInstalled,
            dataRoot = hostCtx.dataDir.absolutePath,
            rawTrim = rawTrim,
            rawDetail = rawDetail
        )
    }

    private fun loadViaRoot(context: Context): UnifiedConfigState {
        val userId = android.os.Process.myUid() / 100000
        // 系统时钟包名随厂商不同（小米 com.android.deskclock / ColorOS com.coloros.alarmclock），
        // 写死会让 ColorOS 上的「系统闹钟同步」被永久判定为不可用。交给平台档案解析。
        val clockPkg = PlatformProfile.clockPackage(context)
        val probeScript = """
            echo "UID:$(id -u)"
            DATA_ROOT="/data/user/$userId/$HOST_PKG"
            if [ "$userId" = 0 ] && [ ! -d "${'$'}DATA_ROOT" ] && [ -d "/data/data/$HOST_PKG" ]; then
                DATA_ROOT="/data/data/$HOST_PKG"
            fi
            echo "ROOT_DIR:${'$'}DATA_ROOT"
            if pm path --user $userId $HOST_PKG >/dev/null 2>&1; then
                dumpsys package $HOST_PKG 2>/dev/null | grep -E 'versionCode=|versionName=' | head -n 2
            fi
            if pm path --user $userId $clockPkg >/dev/null 2>&1; then
                echo "CLOCK:1"
            else
                echo "CLOCK:0"
            fi
            hook_file="${'$'}DATA_ROOT/no_backup/huawei_trim/hook_status"
            if [ -r "${'$'}hook_file" ]; then read hook_pid hook_status < "${'$'}hook_file"; fi
            if [ -n "${'$'}hook_pid" ] &&
                ps -A -o UID,PID,NAME | awk -v user=$userId -v pid="${'$'}hook_pid" '
                    ${'$'}1 ~ /^[0-9]+$/ && int(${'$'}1 / 100000) == user && ${'$'}2 == pid && ${'$'}3 == "$HOST_PKG" { found=1 }
                    END { exit !found }
                '; then
                echo "HOOK:${'$'}hook_status"
            fi
            echo "===TRIM_B64==="
            if [ -f "${'$'}DATA_ROOT/no_backup/huawei_trim/config.json" ]; then
                base64 < "${'$'}DATA_ROOT/no_backup/huawei_trim/config.json" | tr -d '\n\r '
            fi
            echo ""
            echo "===DETAIL_B64==="
            if [ -f "${'$'}DATA_ROOT/shared_prefs/codex_health_detail_trim.xml" ]; then
                base64 < "${'$'}DATA_ROOT/shared_prefs/codex_health_detail_trim.xml" | tr -d '\n\r '
            fi
            echo ""
            echo "===END==="
        """.trimIndent()

        val out = runRoot(probeScript)
        if (out == null || !out.contains("UID:0")) {
            return UnifiedConfigState(
                rootAvailable = false,
                statusMessage = "未获取 Root 权限",
                notificationGranted = checkNotificationPermission(context),
                dndPolicyGranted = dev.wristkit.wristlive.SourceSettings.hasDndPolicyAccess(context),
                healthNotificationListenerEnabled = checkHealthNotificationListener(context, false),
                miuiNotificationInstalled = runCatching {
                    context.packageManager.getPackageInfo("com.miui.notification", 0); true
                }.getOrDefault(false)
            )
        }

        val dataRoot = Regex("ROOT_DIR:([^\\r\\n]+)").find(out)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "/data/user/0/$HOST_PKG"
        val vName = Regex("versionName=([^\\s]+)").find(out)?.groupValues?.get(1) ?: ""
        val vCode = Regex("versionCode=(\\d+)").find(out)?.groupValues?.get(1) ?: ""
        val hostInstalled = vName.isNotEmpty() || vCode.isNotEmpty()
        val clockInstalled = out.contains("CLOCK:1")

        val trimB64 = out.substringAfter("===TRIM_B64===", "")
            .substringBefore("===DETAIL_B64===").trim()
        val detailB64 = out.substringAfter("===DETAIL_B64===", "")
            .substringBefore("===END===").trim()

        val rawTrim = if (trimB64.isNotEmpty()) {
            runCatching { String(Base64.decode(trimB64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
        } else null
        val rawDetail = if (detailB64.isNotEmpty()) {
            runCatching { String(Base64.decode(detailB64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
        } else null

        return parseIntoState(
            context = context,
            inProcess = false,
            rootAvailable = true,
            hostInstalled = hostInstalled,
            vName = vName,
            vCode = vCode,
            clockInstalled = clockInstalled,
            dataRoot = dataRoot,
            rawTrim = rawTrim,
            rawDetail = rawDetail
        ).copy(hookStatus = Regex("(?m)^HOOK:(ready|partial|failed|paused)$")
            .find(out)?.groupValues?.get(1).orEmpty())
    }

    private fun parseIntoState(
        context: Context,
        inProcess: Boolean,
        rootAvailable: Boolean,
        hostInstalled: Boolean,
        vName: String,
        vCode: String,
        clockInstalled: Boolean,
        dataRoot: String,
        rawTrim: String?,
        rawDetail: String?
    ): UnifiedConfigState {
        val hostMatched = vCode == TARGET_HOST_CODE || vName == TARGET_HOST_VERSION
        val trimExists = !rawTrim.isNullOrBlank()
        val trimDoc = try {
            if (trimExists) JSONObject(rawTrim!!) else JSONObject().apply {
                put("schema_version", 4)
                put("layout", JSONObject().put("enabled", true))
            }
        } catch (_: Throwable) {
            JSONObject().apply {
                put("schema_version", 4)
                put("layout", JSONObject().put("enabled", true))
            }
        }

        val layoutObj = trimDoc.optJSONObject("layout") ?: JSONObject().also { trimDoc.put("layout", it) }
        val layoutMap = LinkedHashMap<String, Boolean>()
        val layoutKeys = layoutObj.keys()
        while (layoutKeys.hasNext()) {
            val k = layoutKeys.next()
            if (layoutObj.opt(k) is Boolean) {
                layoutMap[k] = layoutObj.optBoolean(k)
            }
        }
        if (!layoutMap.containsKey("watchlink.enabled")) {
            layoutMap["watchlink.enabled"] = true
        }

        val sportObj = trimDoc.optJSONObject("sport")
        val sportItemsObj = sportObj?.optJSONObject("items")
        val sportMap = LinkedHashMap<String, Boolean>()
        if (sportItemsObj != null) {
            val sKeys = sportItemsObj.keys()
            while (sKeys.hasNext()) {
                val k = sKeys.next()
                if (sportItemsObj.opt(k) is Boolean) {
                    sportMap[k] = sportItemsObj.optBoolean(k)
                }
            }
        }

        val detailExists = !rawDetail.isNullOrBlank()
        val detailOverrides = if (detailExists) parseSharedPrefsXml(rawDetail!!) else emptyMap()
        val detailMap = LinkedHashMap<String, Boolean>()
        for ((k, defVal) in allDetailDefaults) {
            detailMap[k] = detailOverrides[k] ?: defVal
        }

        val activeCount = layoutMap.values.count { it } + sportMap.values.count { it }
        return UnifiedConfigState(
            inProcessMode = inProcess,
            rootAvailable = rootAvailable,
            hostInstalled = hostInstalled,
            hostVersionName = if (hostInstalled) vName else "未安装",
            hostVersionMatched = hostMatched,
            deskClockInstalled = clockInstalled,
            hostDataRoot = dataRoot,
            trimConfigExists = trimExists,
            detailPrefsExists = detailExists,
            trimRawJson = trimDoc,
            layoutSwitches = layoutMap,
            sportItems = sportMap,
            detailSwitches = detailMap,
            statusMessage = if (hostInstalled) "已启用 $activeCount 项规则" else "未安装华为运动健康",
            notificationGranted = checkNotificationPermission(context),
            dndPolicyGranted = dev.wristkit.wristlive.SourceSettings.hasDndPolicyAccess(context),
            healthNotificationListenerEnabled = checkHealthNotificationListener(context, rootAvailable),
            miuiNotificationInstalled = runCatching {
                context.packageManager.getPackageInfo("com.miui.notification", 0); true
            }.getOrDefault(false),
            lsposed = if (inProcess) {
                LsposedCheckResult(
                    state = LsposedState.ACTIVE,
                    moduleEnabled = true,
                    scopedHealth = true,
                    headline = "当前处于宿主内置直连模式",
                    detail = "已直接挂载在华为运动健康进程内运行"
                )
            } else {
                LsposedProbe.check(context, rootAvailable, ::runRootBytes, ::runRoot)
            }
        )
    }

    suspend fun resetDefaultRules(context: Context, state: UnifiedConfigState): Pair<Boolean, UnifiedConfigState> =
        withContext(Dispatchers.IO) {
            if (!state.canWrite) return@withContext false to state
            val defaultTrim = JSONObject().apply {
                put("schema_version", 4)
                put("layout", JSONObject().apply {
                    put("enabled", true)
                    put("watchlink.enabled", true)
                })
                put("sport", JSONObject().put("items", JSONObject()))
            }
            val defaultDetailXml = buildSharedPrefsXml(allDetailDefaults)
            val ok = persistFiles(context, state, defaultTrim.toString(), defaultDetailXml)
            if (!ok) return@withContext false to state
            true to load(context)
        }

    suspend fun repairAllPermissionsViaRoot(context: Context): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val cmd = """
            pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
            cmd notification allow_dnd $pkg >/dev/null 2>&1 || true
            cmd notification allow_listener $HOST_PKG/com.huawei.bone.ui.setting.NotificationPushListener >/dev/null 2>&1 || true
            echo DONE
        """.trimIndent()
        runRoot(cmd)?.contains("DONE") == true
    }

    suspend fun enableHealthNotificationListenerViaRoot(context: Context): Boolean = withContext(Dispatchers.IO) {
        runRoot("cmd notification allow_listener $HOST_PKG/com.huawei.bone.ui.setting.NotificationPushListener >/dev/null 2>&1 && echo OK")
            ?.contains("OK") == true && checkHealthNotificationListener(context, true)
    }

    suspend fun restartHealthWithDetail(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (context.packageName == HOST_PKG) {
            val intent = Intent.makeRestartActivityTask(
                ComponentName(context, "$HOST_PKG.MainActivity")
            )
            context.startActivity(intent)
            Process.killProcess(Process.myPid())
            return@withContext true to "正在重启运动健康…"
        }
        val script = """
            P=${'$'}(pidof $HOST_PKG 2>/dev/null)
            am force-stop $HOST_PKG >/dev/null 2>&1
            monkey -p $HOST_PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || am start -n $HOST_PKG/.MainActivity >/dev/null 2>&1
            if [ -n "${'$'}P" ]; then echo "RESTARTED"; else echo "STARTED"; fi
        """.trimIndent()
        val out = runRoot(script)
        when {
            out == null -> false to "未取得 Root 权限，请手动强行停止并重开华为运动健康"
            out.contains("RESTARTED") -> true to "已重启华为运动健康，界面与联动配置已生效"
            else -> true to "运动健康此前未在后台运行，已启动并加载最新配置"
        }
    }

    suspend fun restartDeskClockWithDetail(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val out = runRoot("P=\$(pidof com.android.deskclock 2>/dev/null); am force-stop com.android.deskclock >/dev/null 2>&1 && if [ -n \"\$P\" ]; then echo KILLED; else echo NOPID; fi")
        when {
            out == null -> false to "需要 Root 权限才能重启系统时钟"
            out.contains("KILLED") -> true to "已重启系统时钟，闹钟同步桥接将在下次打开时钟时接管"
            else -> true to "系统时钟当前未在运行，下次启动时会自动生效"
        }
    }

    private fun runRootBytes(command: String): ByteArray? {
        cachedSuCommand?.let { prefix ->
            execBytesWithPrefix(prefix, command)?.let { return it }
        }
        val candidates = listOf(
            listOf("su", "-mm", "-c"),
            listOf("su", "-c"),
            listOf("su", "0", "sh", "-c")
        )
        for (prefix in candidates) {
            val out = execBytesWithPrefix(prefix, command)
            if (out != null) {
                cachedSuCommand = prefix
                return out
            }
        }
        return null
    }

    private fun execBytesWithPrefix(prefix: List<String>, command: String): ByteArray? {
        return try {
            val cmd = ArrayList<String>(prefix.size + 1).apply {
                addAll(prefix)
                add(command)
            }
            val process = ProcessBuilder(cmd).start()
            val out = process.inputStream.use { it.readBytes() }
            process.errorStream.use { it.readBytes() }
            val code = process.waitFor()
            if (code == 0) out else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun checkNotificationPermission(context: Context): Boolean {
        return try {
            val nm = context.getSystemService(android.app.NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 33) {
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED &&
                    (nm == null || nm.areNotificationsEnabled())
            } else {
                nm == null || nm.areNotificationsEnabled()
            }
        } catch (_: Throwable) {
            true
        }
    }

    private fun checkHealthNotificationListener(context: Context, rootOk: Boolean): Boolean {
        val direct = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
        }.getOrDefault("")
        if (direct.contains(HOST_PKG)) return true
        if (rootOk) {
            val viaRoot = runRoot("settings get secure enabled_notification_listeners 2>/dev/null").orEmpty()
            if (viaRoot.contains(HOST_PKG)) return true
        }
        return false
    }

    suspend fun grantDndPolicyViaRoot(context: Context): Boolean = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        runRoot("cmd notification allow_dnd $pkg 2>/dev/null")
        dev.wristkit.wristlive.SourceSettings.hasDndPolicyAccess(context)
    }

    fun triggerDndSyncNow(context: Context) {
        dev.wristkit.wristlive.SourceSettings.requestPhoneSync(context)
    }

    private fun persistFiles(
        context: Context,
        state: UnifiedConfigState,
        trimJson: String?,
        detailXml: String?
    ): Boolean {
        if (context.packageName == HOST_PKG || state.inProcessMode) {
            return runCatching {
                if (trimJson != null) {
                    val dir = File(context.noBackupFilesDir, "huawei_trim")
                    if (!dir.exists()) dir.mkdirs()
                    val tmp = File(dir, "config.json.tmp")
                    tmp.writeText(trimJson, Charsets.UTF_8)
                    tmp.renameTo(File(dir, "config.json"))
                }
                if (detailXml != null) {
                    val dir = File(context.dataDir, "shared_prefs")
                    if (!dir.exists()) dir.mkdirs()
                    val tmp = File(dir, "codex_health_detail_trim.xml.tmp")
                    tmp.writeText(detailXml, Charsets.UTF_8)
                    tmp.renameTo(File(dir, "codex_health_detail_trim.xml"))
                    // Also mirror into live SharedPreferences so in-process reads match immediately
                    val sp = context.getSharedPreferences("codex_health_detail_trim", Context.MODE_PRIVATE)
                    val editor = sp.edit()
                    parseSharedPrefsXml(detailXml).forEach { (k, v) -> editor.putBoolean(k, v) }
                    editor.apply()
                }
                true
            }.getOrDefault(false)
        }

        val dataRoot = state.hostDataRoot
        var ok = true
        if (trimJson != null) {
            ok = ok && writeRootFile(
                dataRoot,
                "$dataRoot/no_backup/huawei_trim",
                "$dataRoot/no_backup/huawei_trim/config.json",
                trimJson,
                "600"
            )
        }
        if (detailXml != null) {
            ok = ok && writeRootFile(
                dataRoot,
                "$dataRoot/shared_prefs",
                "$dataRoot/shared_prefs/codex_health_detail_trim.xml",
                detailXml,
                "660"
            )
        }
        return ok
    }

    private fun buildMergedTrimJson(state: UnifiedConfigState): JSONObject {
        val doc = try {
            JSONObject(state.trimRawJson.toString())
        } catch (_: Throwable) {
            JSONObject()
        }
        if (!doc.has("schema_version")) doc.put("schema_version", 4)
        val layoutObj = doc.optJSONObject("layout") ?: JSONObject().also { doc.put("layout", it) }
        for ((k, v) in state.layoutSwitches) {
            layoutObj.put(k, v)
        }
        val sportObj = doc.optJSONObject("sport") ?: JSONObject().also { doc.put("sport", it) }
        val sportItemsObj = sportObj.optJSONObject("items") ?: JSONObject().also { sportObj.put("items", it) }
        for ((k, v) in state.sportItems) {
            sportItemsObj.put(k, v)
        }
        return doc
    }

    fun countSectionActive(sections: List<SectionSpec>, state: UnifiedConfigState): Pair<Int, Int> {
        var active = 0
        var total = 0
        for (sec in sections) {
            for (block in sec.blocks) {
                when (block) {
                    is SettingBlock.Single -> {
                        total++
                        if (isTargetChecked(state, block.target)) active++
                    }
                    is SettingBlock.ContainerGroup -> {
                        val parentOn = isTargetChecked(state, block.parentTarget)
                        total += 1 + block.children.size
                        if (parentOn) {
                            active += 1 + block.children.size
                        } else {
                            active += block.children.count { isTargetChecked(state, it.target) }
                        }
                    }
                    is SettingBlock.AggregateGroup -> {
                        total += block.children.size
                        active += block.children.count { isTargetChecked(state, it.target) }
                    }
                }
            }
        }
        return active to total
    }

    suspend fun restartHealth(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (context.packageName == HOST_PKG) {
            val intent = Intent.makeRestartActivityTask(
                ComponentName(context, "$HOST_PKG.MainActivity")
            )
            context.startActivity(intent)
            Process.killProcess(Process.myPid())
            return@withContext true
        }
        runRoot("am force-stop $HOST_PKG && monkey -p $HOST_PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || am start -n $HOST_PKG/.MainActivity >/dev/null 2>&1") != null
    }

    suspend fun restartDeskClock(): Boolean = withContext(Dispatchers.IO) {
        runRoot("am force-stop com.android.deskclock") != null
    }

    suspend fun collectDiagnosticReport(context: Context): String = withContext(Dispatchers.IO) {
        val state = load(context)
        val snapshot = collectDiagnosticSnapshot(context, state)
        formatDiagnosticReport(context, state, snapshot, System.currentTimeMillis())
    }

    suspend fun runHealthCheckAndExport(context: Context): String? = withContext(Dispatchers.IO) {
        val report = collectDiagnosticReport(context)
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US)
            .format(java.util.Date())
        val name = "WristTrim_诊断_$stamp.txt"
        if (Build.VERSION.SDK_INT < 29) {
            return@withContext runCatching {
                val directory = File(context.filesDir, "diagnostics").apply { mkdirs() }
                val destination = File(directory, "WristTrim_诊断.txt")
                destination.writeText(report, Charsets.UTF_8)
                "腕刻应用目录。可在运行日志中复制报告"
            }.getOrNull()
        }

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
            .getOrNull() ?: return@withContext null
        val saved = runCatching {
            val stream = checkNotNull(resolver.openOutputStream(uri))
            stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
            val finished = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            check(resolver.update(uri, finished, null, null) == 1)
        }.isSuccess
        if (!saved) {
            runCatching { resolver.delete(uri, null, null) }
            return@withContext null
        }
        "下载/$name"
    }

    private fun collectDiagnosticSnapshot(context: Context, state: UnifiedConfigState): DiagnosticSnapshot {
        if (state.inProcessMode) {
            val dir = File(context.noBackupFilesDir, "huawei_trim")
            val hook = File(dir, "hook_status")
            // 内置补丁版里宿主的每个进程都写自己的 trace（同包共用 data 目录），
            // 因此这里能直接枚举出 :DaemonService / :PhoneService 是否真的跑起来了。
            // 只读主进程 trace 会让诊断永远报「DaemonService 当前未运行」，
            // 把「没重启运动健康」误判成「通知使用权没开」。
            val traces = runCatching {
                dir.listFiles { file ->
                    file.isFile && file.name.startsWith("trace-") && file.name.endsWith(".log")
                }
            }.getOrNull()?.sortedBy { it.name } ?: emptyList()
            return diagnosticSnapshot(buildString {
                appendLine("P:${android.os.Process.myPid()} $HOST_PKG")
                // 进程名 → pid 取自该进程 trace 的最后一条事件（事件行以 pid=<n> 结尾）。
                // 文件名把 ':' 换成了 '_'（见 LinkageDiagnostics.start），反解时只还原
                // 宿主包名之后的第一段，避免把包名里本来的下划线也改成冒号。
                for (file in traces) {
                    val slug = file.name.removePrefix("trace-").removeSuffix(".log")
                    val process = if (slug.startsWith(HOST_PKG)) {
                        HOST_PKG + slug.removePrefix(HOST_PKG).replaceFirst("_", ":")
                    } else {
                        slug
                    }
                    val pid = runCatching {
                        file.useLines { lines ->
                            lines.mapNotNull { line ->
                                line.substringAfterLast(" pid=", "").trim().toIntOrNull()
                            }.lastOrNull()
                        }
                    }.getOrNull() ?: continue
                    appendLine("P:$pid $process")
                }
                appendLine("H:" + when {
                    !hook.exists() -> "MISSING"
                    else -> runCatching { hook.bufferedReader().use { it.readLine() } }
                        .getOrNull()?.take(96) ?: "UNREADABLE"
                })
                for (file in traces.flatMap { listOf(File("${it.path}.prev"), it) }) {
                    val lines = runCatching {
                        file.useLines { it.fold(ArrayDeque<String>()) { tail, line ->
                            if (tail.size == 80) tail.removeFirst()
                            tail.addLast(line)
                            tail
                        } }
                    }.getOrNull()
                    appendLine("F:${file.name} " + when {
                        !file.exists() -> "missing"
                        lines == null -> "unreadable"
                        lines.isEmpty() -> "empty"
                        else -> "read"
                    })
                    lines?.forEach { appendLine(it) }
                }
            })
        }
        if (!state.rootAvailable) return diagnosticSnapshot(null)
        val user = android.os.Process.myUid() / 100000
        val defaultRoot = "/data/user/$user/$HOST_PKG"
        val hostRoot = state.hostDataRoot.takeIf {
            it == defaultRoot || (user == 0 && it == "/data/data/$HOST_PKG")
        } ?: defaultRoot
        return diagnosticSnapshot(runRoot("""
            ps -A -o UID,PID,NAME | awk -v user=$user '${'$'}1 ~ /^[0-9]+$/ && int(${'$'}1 / 100000) == user && ${'$'}3 ~ /^(com[.]huawei[.]health(:PhoneService|:DaemonService)?|com[.]android[.](deskclock|calendar)|com[.]miui[.]notification|com[.](coloros|oplus)[.]alarmclock)$/ { print "P:" ${'$'}2 " " ${'$'}3 }'
            hook='$hostRoot/no_backup/huawei_trim/hook_status'
            if [ ! -e "${'$'}hook" ]; then
                echo H:MISSING
            elif result=$(head -c 96 "${'$'}hook" 2>/dev/null); then
                printf 'H:%s\n' "${'$'}result"
            else
                echo H:UNREADABLE
            fi
            for process in com.huawei.health com.huawei.health_PhoneService com.huawei.health_DaemonService com.android.deskclock com.coloros.alarmclock com.oplus.alarmclock com.miui.notification com.android.calendar; do
                pkg=${'$'}{process%%_*}
                dir="/data/user/$user/${'$'}pkg"
                if [ "${'$'}pkg" = "$HOST_PKG" ]; then dir='$hostRoot'; fi
                for suffix in .prev ''; do
                    name="trace-${'$'}process.log${'$'}suffix"
                    file="${'$'}dir/no_backup/huawei_trim/${'$'}name"
                    if [ ! -e "${'$'}file" ]; then
                        echo "F:${'$'}name missing"
                    elif ! [ -r "${'$'}file" ]; then
                        echo "F:${'$'}name unreadable"
                    elif ! [ -s "${'$'}file" ]; then
                        echo "F:${'$'}name empty"
                    else
                        echo "F:${'$'}name read"
                        tail -n 80 "${'$'}file" 2>/dev/null
                    fi
                done
            done
        """.trimIndent()))
    }

    private fun writeRootFile(
        dataRoot: String,
        dir: String,
        path: String,
        content: String,
        mode: String
    ): Boolean {
        val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val cmd = """
            OWNER=${'$'}(stat -c '%u:%g' '$dataRoot' 2>/dev/null)
            if [ -z "${'$'}OWNER" ]; then
                OWNER=${'$'}(ls -ldn '$dataRoot' 2>/dev/null | awk '{print ${'$'}3":"${'$'}4}')
            fi
            mkdir -p '$dir'
            printf '%s' '$b64' | base64 -d > '$path.tmp'
            mv '$path.tmp' '$path'
            if [ -n "${'$'}OWNER" ]; then chown "${'$'}OWNER" '$path'; fi
            chmod $mode '$path'
            echo OK
        """.trimIndent()
        return runRoot(cmd)?.contains("OK") == true
    }

    private fun runRoot(command: String): String? {
        cachedSuCommand?.let { prefix ->
            execWithPrefix(prefix, command)?.let { return it }
        }
        val candidates = listOf(
            listOf("su", "-mm", "-c"),
            listOf("su", "-c"),
            listOf("su", "0", "sh", "-c")
        )
        for (prefix in candidates) {
            val out = execWithPrefix(prefix, command)
            if (out != null) {
                cachedSuCommand = prefix
                return out
            }
        }
        return null
    }

    private fun execWithPrefix(prefix: List<String>, command: String): String? {
        return try {
            val cmd = ArrayList<String>(prefix.size + 1).apply {
                addAll(prefix)
                add(command)
            }
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val out = process.inputStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            if (code == 0) out else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseSharedPrefsXml(xml: String): Map<String, Boolean> {
        val result = LinkedHashMap<String, Boolean>()
        try {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "boolean") {
                    val name = parser.getAttributeValue(null, "name")
                    val value = parser.getAttributeValue(null, "value")
                    if (!name.isNullOrEmpty() && value != null) {
                        result[name] = value.equals("true", ignoreCase = true)
                    }
                }
                event = parser.next()
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun buildSharedPrefsXml(values: Map<String, Boolean>): String {
        val sb = StringBuilder()
        sb.append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        for ((k, v) in values) {
            sb.append("    <boolean name=\"").append(k).append("\" value=\"").append(v).append("\" />\n")
        }
        sb.append("</map>\n")
        return sb.toString()
    }
}
