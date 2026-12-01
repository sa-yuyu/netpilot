package io.github.netpilot.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.netpilot.AutoVpnApp
import io.github.netpilot.root.RootAvailability
import io.github.netpilot.service.BootReceiver

class MainActivity : ComponentActivity() {
    private lateinit var app: AutoVpnApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        app = application as AutoVpnApp
        BootReceiver.recordCurrentBootCount(this)

        setContent {
            AutoVpnTheme {
                AutoVpnRootScreen(app)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.rootBridge.bindForUi()
    }

    override fun onStop() {
        app.rootBridge.unbindForUi(
            stopDaemonIfIdle = !app.configRepository.config.value.automationEnabled,
        )
        super.onStop()
    }
}

private enum class ScreenRoute {
    DASHBOARD,
    RULES,
    SETTINGS,
    LOGS,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutoVpnRootScreen(app: AutoVpnApp) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showLogsPage by rememberSaveable { mutableStateOf(false) }
    var showCreateRuleDialog by rememberSaveable { mutableStateOf(false) }

    val state by app.rootBridge.reconcilerState.collectAsStateWithLifecycle()
    val config by app.configRepository.config.collectAsStateWithLifecycle()
    val logs by app.rootBridge.logs.collectAsStateWithLifecycle()
    val rootAvailability by app.rootBridge.availability.collectAsStateWithLifecycle()

    val inLogsSubpage = selectedTab == 2 && showLogsPage
    val currentRoute = when {
        inLogsSubpage -> ScreenRoute.LOGS
        selectedTab == 0 -> ScreenRoute.DASHBOARD
        selectedTab == 1 -> ScreenRoute.RULES
        else -> ScreenRoute.SETTINGS
    }

    BackHandler(enabled = inLogsSubpage || selectedTab != 0) {
        if (inLogsSubpage) {
            showLogsPage = false
        } else {
            selectedTab = 0
        }
    }

    val tabs = listOf(
        "概览" to Icons.Rounded.Dashboard,
        "规则" to Icons.AutoMirrored.Rounded.Rule,
        "设置" to Icons.Rounded.Settings,
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                ),
                navigationIcon = {
                    AnimatedVisibility(
                        visible = inLogsSubpage,
                        enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.85f, animationSpec = tween(180)),
                        exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f, animationSpec = tween(120)),
                    ) {
                        IconButton(onClick = { showLogsPage = false }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                title = {
                    AnimatedContent(
                        targetState = currentRoute,
                        transitionSpec = {
                            fadeIn(tween(200)) togetherWith fadeOut(tween(140))
                        },
                        label = "topBarTitle",
                    ) { route ->
                        val title = when (route) {
                            ScreenRoute.DASHBOARD -> "NetPilot"
                            ScreenRoute.RULES -> "规则"
                            ScreenRoute.SETTINGS -> "设置"
                            ScreenRoute.LOGS -> "决策日志"
                        }
                        Text(
                            text = title,
                            fontWeight = if (route == ScreenRoute.DASHBOARD) FontWeight.Bold else FontWeight.SemiBold,
                        )
                    }
                },
                actions = {
                    AnimatedContent(
                        targetState = currentRoute,
                        transitionSpec = {
                            fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                        },
                        label = "topBarActions",
                    ) { route ->
                        when (route) {
                            ScreenRoute.DASHBOARD -> {
                                val chipColor by animateColorAsState(
                                    targetValue = when (rootAvailability) {
                                        RootAvailability.Connected -> MaterialTheme.colorScheme.primaryContainer
                                        RootAvailability.RootDenied -> MaterialTheme.colorScheme.errorContainer
                                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    label = "rootChipColor",
                                )
                                val chipText = when (rootAvailability) {
                                    RootAvailability.Connected -> "Root"
                                    RootAvailability.Checking -> "检测中"
                                    RootAvailability.RootDenied -> "无 Root"
                                    RootAvailability.Disconnected -> "未连接"
                                }
                                androidx.compose.foundation.layout.Row(
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = chipColor,
                                    ) {
                                        Text(
                                            text = chipText,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                    IconButton(onClick = { app.rootBridge.requestRefresh() }) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态")
                                    }
                                }
                            }
                            ScreenRoute.RULES -> {
                                IconButton(onClick = { showCreateRuleDialog = true }) {
                                    Icon(Icons.Rounded.Add, contentDescription = "新建规则")
                                }
                            }
                            ScreenRoute.LOGS -> {
                                IconButton(
                                    onClick = { app.rootBridge.clearLogs() },
                                    enabled = logs.isNotEmpty(),
                                ) {
                                    Icon(Icons.Rounded.DeleteSweep, contentDescription = "清空日志")
                                }
                            }
                            else -> Unit
                        }
                    }
                },
            )
        },
        bottomBar = {
            AnimatedVisibility(
                visible = !inLogsSubpage,
                enter = slideInVertically(tween(220)) { it } + fadeIn(tween(200)),
                exit = slideOutVertically(tween(180)) { it } + fadeOut(tween(150)),
            ) {
                NavigationBar {
                    tabs.forEachIndexed { index, (label, icon) ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = {
                                selectedTab = index
                                if (index != 2) showLogsPage = false
                            },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            AnimatedContent(
                targetState = currentRoute,
                transitionSpec = {
                    when {
                        initialState == ScreenRoute.SETTINGS && targetState == ScreenRoute.LOGS -> {
                            (slideInHorizontally(tween(240)) { it / 5 } + fadeIn(tween(240))) togetherWith
                                (slideOutHorizontally(tween(180)) { -it / 6 } + fadeOut(tween(160)))
                        }
                        initialState == ScreenRoute.LOGS && targetState == ScreenRoute.SETTINGS -> {
                            (slideInHorizontally(tween(220)) { -it / 6 } + fadeIn(tween(220))) togetherWith
                                (slideOutHorizontally(tween(200)) { it / 5 } + fadeOut(tween(180)))
                        }
                        else -> {
                            (fadeIn(tween(220, delayMillis = 50)) + scaleIn(
                                initialScale = 0.96f,
                                animationSpec = tween(220, delayMillis = 50),
                            )) togetherWith fadeOut(tween(120))
                        }
                    }
                },
                label = "mainRoute",
            ) { route ->
                when (route) {
                    ScreenRoute.DASHBOARD -> DashboardScreen(
                        app = app,
                        state = state,
                        config = config,
                        rootAvailability = rootAvailability,
                        latestLog = logs.firstOrNull(),
                        onToggleAutomation = { app.toggleAutomation() },
                        onOpenRules = { selectedTab = 1 },
                        onOpenLogs = {
                            selectedTab = 2
                            showLogsPage = true
                        },
                    )
                    ScreenRoute.RULES -> RulesScreen(
                        app = app,
                        config = config,
                        currentSsid = state.snapshot?.ssid,
                        showCreateDialog = showCreateRuleDialog,
                        onDismissCreateDialog = { showCreateRuleDialog = false },
                    )
                    ScreenRoute.LOGS -> LogsScreen(logs = logs)
                    ScreenRoute.SETTINGS -> SettingsScreen(
                        app = app,
                        config = config,
                        rootAvailability = rootAvailability,
                        logCount = logs.size,
                        onOpenLogs = { showLogsPage = true },
                    )
                }
            }
        }
    }
}
