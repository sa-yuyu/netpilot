package io.github.netpilot.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.netpilot.AutoVpnApp
import io.github.netpilot.engine.ActiveVpn
import io.github.netpilot.engine.AutomationConfig
import io.github.netpilot.engine.DecisionLogEntry
import io.github.netpilot.engine.EngineState
import io.github.netpilot.engine.ReconcilerState
import io.github.netpilot.engine.VpnTarget
import io.github.netpilot.root.RootAvailability
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    app: AutoVpnApp,
    state: ReconcilerState,
    config: AutomationConfig,
    rootAvailability: RootAvailability,
    latestLog: DecisionLogEntry?,
    onToggleAutomation: () -> Unit,
    onOpenRules: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var testFeedback by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AnimatedVisibility(
            visible = rootAvailability != RootAvailability.Connected,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            RootAlertCard(
                availability = rootAvailability,
                onRetryRoot = { app.rootBridge.bindForUi(forceRecheckRoot = true) },
            )
        }

        HeroStatusCard(
            state = state,
            config = config,
            onToggleAutomation = onToggleAutomation,
            onResumeOverride = { app.rootBridge.resumeFromOverride() },
            onRetryNow = { app.rootBridge.retryNow() },
        )

        // Row 2: Wi-Fi & VPN 2-column metric grid (FlClash style)
        val snapshot = state.snapshot
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val wifiIcon = if (snapshot?.wifiEnabled == true) Icons.Rounded.Wifi else Icons.Rounded.WifiOff
            val wifiPrimary = when {
                snapshot == null -> "待读取"
                !snapshot.wifiEnabled -> "已关闭"
                snapshot.wifiConnected && !snapshot.ssid.isNullOrBlank() -> snapshot.ssid!!
                else -> "未连接"
            }
            val wifiSub = when {
                snapshot == null -> "等待 Root 服务"
                !snapshot.wifiEnabled -> "无线局域网关闭"
                snapshot.wifiConnected -> "已连接 Wi-Fi"
                else -> "Wi-Fi 已开启"
            }
            MetricGridCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                icon = wifiIcon,
                iconContainerColor = if (snapshot?.wifiConnected == true) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                iconTint = if (snapshot?.wifiConnected == true) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                title = "Wi-Fi",
                value = wifiPrimary,
                subtitle = wifiSub,
            )

            val activeVpn = snapshot?.activeVpn
            val vpnConnected = activeVpn is ActiveVpn.Known || activeVpn is ActiveVpn.Unknown
            val vpnPrimary = when (activeVpn) {
                null -> "待读取"
                ActiveVpn.None -> "未连接"
                is ActiveVpn.Known -> "sing-box"
                is ActiveVpn.Unknown -> "未知 VPN"
            }
            val vpnSub = when (activeVpn) {
                null -> "等待 Root 服务"
                ActiveVpn.None -> "TUN 未激活"
                is ActiveVpn.Known -> activeVpn.interfaceName ?: "已连接"
                is ActiveVpn.Unknown -> activeVpn.packageName
            }
            MetricGridCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                icon = Icons.Rounded.Security,
                iconContainerColor = when (activeVpn) {
                    is ActiveVpn.Known -> MaterialTheme.colorScheme.primaryContainer
                    is ActiveVpn.Unknown -> MaterialTheme.colorScheme.tertiaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerHighest
                },
                iconTint = when (activeVpn) {
                    is ActiveVpn.Known -> MaterialTheme.colorScheme.onPrimaryContainer
                    is ActiveVpn.Unknown -> MaterialTheme.colorScheme.onTertiaryContainer
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                title = "VPN",
                value = vpnPrimary,
                subtitle = vpnSub,
            )
        }

        // Row 3: Rules Summary & Logs/Root 2-column grid
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val enabledRules = config.rules.count { it.enabled }
            MetricGridCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                icon = Icons.AutoMirrored.Rounded.Rule,
                iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                title = "自动化规则",
                value = "$enabledRules / ${config.rules.size} 条",
                subtitle = "默认: ${formatTarget(config.defaultTarget)}",
                onClick = onOpenRules,
            )

            val rootLabel = when (rootAvailability) {
                RootAvailability.Connected -> "Root 正常"
                RootAvailability.Checking -> "检测中"
                RootAvailability.RootDenied -> "未授权"
                RootAvailability.Disconnected -> "未连接"
            }
            MetricGridCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                icon = Icons.Rounded.Terminal,
                iconContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                title = "运行记录",
                value = latestLog?.outcome ?: "暂无切换",
                subtitle = rootLabel,
                onClick = onOpenLogs,
            )
        }

        // Row 4: Quick manual SFA control card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoMode,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "sing-box 手动控制",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "独立测试 SFA 服务启停，不影响自动模式开关",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                testFeedback = "正在启动 sing-box..."
                                val res = app.rootBridge.startSfa()
                                testFeedback = if (res.isSuccess) "启动命令已发送" else "启动失败: ${res.exceptionOrNull()?.message}"
                                delay(400)
                                app.rootBridge.requestRefresh()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("启动 sing-box")
                    }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                testFeedback = "正在停止 sing-box..."
                                val res = app.rootBridge.stopSfa()
                                testFeedback = if (res.isSuccess) "停止命令已发送" else "停止失败: ${res.exceptionOrNull()?.message}"
                                delay(300)
                                app.rootBridge.requestRefresh()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("停止 sing-box")
                    }
                }

                AnimatedVisibility(
                    visible = testFeedback != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Text(
                        text = testFeedback.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun HeroStatusCard(
    state: ReconcilerState,
    config: AutomationConfig,
    onToggleAutomation: () -> Unit,
    onResumeOverride: () -> Unit,
    onRetryNow: () -> Unit,
) {
    val engineState = state.engineState
    val isRunning = config.automationEnabled
    val targetBg = when {
        !isRunning -> MaterialTheme.colorScheme.surfaceContainerLow
        engineState is EngineState.Error -> MaterialTheme.colorScheme.errorContainer
        engineState is EngineState.Overridden || engineState is EngineState.Backoff ->
            MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val containerColor by animateColorAsState(targetValue = targetBg, label = "heroBg")
    val targetContentColor = when {
        !isRunning -> MaterialTheme.colorScheme.onSurface
        engineState is EngineState.Error -> MaterialTheme.colorScheme.onErrorContainer
        engineState is EngineState.Overridden || engineState is EngineState.Backoff ->
            MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    val contentColor by animateColorAsState(targetValue = targetContentColor, label = "heroFg")

    val targetDotColor = when {
        !isRunning -> MaterialTheme.colorScheme.outline
        engineState is EngineState.Error -> MaterialTheme.colorScheme.error
        engineState is EngineState.Overridden || engineState is EngineState.Backoff ->
            MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val dotColor by animateColorAsState(targetValue = targetDotColor, label = "heroDot")

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor, contentColor = contentColor),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatEngineTitle(engineState, isRunning),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val toggleCorner by animateDpAsState(
                    targetValue = if (isRunning) 16.dp else 26.dp,
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "toggleCorner",
                )
                val toggleBg by animateColorAsState(
                    targetValue = MaterialTheme.colorScheme.primary,
                    label = "toggleBg",
                )
                val toggleFg by animateColorAsState(
                    targetValue = MaterialTheme.colorScheme.onPrimary,
                    label = "toggleFg",
                )
                Surface(
                    onClick = onToggleAutomation,
                    shape = RoundedCornerShape(toggleCorner),
                    color = toggleBg,
                    contentColor = toggleFg,
                    modifier = Modifier.size(52.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        AnimatedContent(
                            targetState = isRunning,
                            transitionSpec = {
                                (fadeIn(tween(180)) + scaleIn(initialScale = 0.72f)) togetherWith
                                    (fadeOut(tween(120)) + scaleOut(targetScale = 0.72f))
                            },
                            label = "heroToggleIcon",
                        ) { running ->
                            Icon(
                                imageVector = if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                contentDescription = if (running) "停止自动化" else "启动自动化",
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                }
            }

            if (!isRunning) {
                Text(
                    text = "点击右侧按钮启动，在后台常驻运行。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val decision = state.decision
                Text(
                    text = if (decision != null) {
                        "当前命中：${decision.matchedRuleName}  →  ${formatTarget(decision.target)}"
                    } else {
                        "正在等待环境状态同步..."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            if (state.yieldingToUnknownVpn != null) {
                Text(
                    text = "检测到其他 VPN (${state.yieldingToUnknownVpn})，已按设置保持让路。",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (isRunning && engineState is EngineState.Overridden) {
                Text(
                    text = "检测到你手动更改了 VPN 状态，自动切换已让路，将在命中规则变化时恢复。",
                    style = MaterialTheme.typography.bodySmall,
                )
                FilledTonalButton(onClick = onResumeOverride) {
                    Text("立即恢复自动控制")
                }
            } else if (isRunning && engineState is EngineState.Error) {
                Text(
                    text = "原因：${engineState.message}",
                    style = MaterialTheme.typography.bodySmall,
                )
                FilledTonalButton(onClick = onRetryNow) {
                    Text("立即重试")
                }
            } else if (isRunning && engineState is EngineState.Backoff) {
                Text(
                    text = "最近失败：${engineState.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                )
                FilledTonalButton(onClick = onRetryNow) {
                    Text("立即重试")
                }
            }
        }
    }
}

@Composable
private fun MetricGridCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    iconContainerColor: Color,
    iconTint: Color,
    title: String,
    value: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
) {
    val animatedIconBg by animateColorAsState(targetValue = iconContainerColor, label = "metricBg")
    val animatedIconTint by animateColorAsState(targetValue = iconTint, label = "metricTint")
    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(animatedIconBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = animatedIconTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    if (onClick != null) {
        Card(
            onClick = onClick,
            modifier = modifier,
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) { content() }
    } else {
        Card(
            modifier = modifier,
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) { content() }
    }
}

@Composable
private fun RootAlertCard(
    availability: RootAvailability,
    onRetryRoot: () -> Unit,
) {
    when (availability) {
        RootAvailability.Connected -> Unit
        RootAvailability.Checking -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Text(
                    text = "正在检查并连接 Root 服务...",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        RootAvailability.RootDenied -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "未获得 Root 权限",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "请在 KernelSU / Magisk 中为 NetPilot 授予 Root 权限，然后点击重新检测。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = onRetryRoot) {
                        Text("重新检测 Root")
                    }
                }
            }
        }
        RootAvailability.Disconnected -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Root 服务未连接", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = onRetryRoot) {
                        Text("连接")
                    }
                }
            }
        }
    }
}

private fun formatEngineTitle(engineState: EngineState, automationEnabled: Boolean): String {
    if (!automationEnabled) return "未启动"
    return when (engineState) {
        EngineState.Idle -> "运行中"
        is EngineState.Debouncing -> "防抖等待 (${engineState.decision.debounceMs / 1000}s)"
        is EngineState.Applying -> "正在切换"
        is EngineState.Overridden -> "手动接管暂停中"
        EngineState.Paused -> "已暂停"
        is EngineState.Backoff -> "退避重试 (${engineState.attempt})"
        is EngineState.Error -> "切换失败"
    }
}

fun formatTarget(target: VpnTarget): String = when (target) {
    VpnTarget.None -> "关闭 VPN"
    is VpnTarget.Vpn -> "开启 sing-box"
    VpnTarget.Keep -> "保持现状"
}
