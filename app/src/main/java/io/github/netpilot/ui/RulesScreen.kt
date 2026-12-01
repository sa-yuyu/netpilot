package io.github.netpilot.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.netpilot.AutoVpnApp
import io.github.netpilot.engine.AutomationConfig
import io.github.netpilot.engine.Rule
import io.github.netpilot.engine.VpnTarget
import io.github.netpilot.engine.WifiCondition
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun RulesScreen(
    app: AutoVpnApp,
    config: AutomationConfig,
    currentSsid: String?,
    showCreateDialog: Boolean,
    onDismissCreateDialog: () -> Unit,
) {
    var editingRule by remember { mutableStateOf<Rule?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (config.rules.isEmpty()) {
            item(key = "empty_hint") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Text(
                        text = "还没有自定义规则，点击右上角 + 添加 Wi-Fi 规则。\n规则按列表顺序从上往下匹配，未命中时执行下方默认规则。",
                        modifier = Modifier.padding(18.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        itemsIndexed(config.rules, key = { _, item -> item.id }) { index, rule ->
            RuleCard(
                modifier = Modifier.animateItem(),
                index = index,
                total = config.rules.size,
                rule = rule,
                onMoveUp = { app.configRepository.moveRule(rule.id, -1) },
                onMoveDown = { app.configRepository.moveRule(rule.id, +1) },
                onToggle = { app.configRepository.toggleRuleEnabled(rule.id, it) },
                onEdit = { editingRule = rule },
                onDelete = { app.configRepository.deleteRule(rule.id) },
            )
        }

        item(key = "default_rule") {
            DefaultRuleCard(
                modifier = Modifier.animateItem(),
                defaultTarget = config.defaultTarget,
                defaultDebounceSeconds = config.defaultDebounceSeconds,
                onSelectTarget = { app.configRepository.setDefaultTarget(it) },
                onSelectDebounceSeconds = { app.configRepository.setDefaultDebounceSeconds(it) },
            )
        }
    }

    val draftCreateRule = remember(showCreateDialog) {
        if (showCreateDialog) {
            Rule(
                id = UUID.randomUUID().toString(),
                name = "",
                enabled = true,
                condition = WifiCondition.SsidIn(emptyList()),
                target = VpnTarget.None,
                debounceSeconds = 3,
            )
        } else {
            null
        }
    }
    val activeEditorRule: Rule? = if (showCreateDialog) draftCreateRule else editingRule

    if (activeEditorRule != null) {
        RuleEditorDialog(
            app = app,
            initial = activeEditorRule,
            isNew = showCreateDialog,
            currentSsid = currentSsid,
            onDismiss = {
                if (showCreateDialog) onDismissCreateDialog() else editingRule = null
            },
            onSave = { saved ->
                app.configRepository.upsertRule(saved)
                if (showCreateDialog) onDismissCreateDialog() else editingRule = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(
    modifier: Modifier = Modifier,
    index: Int,
    total: Int,
    rule: Rule,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${index + 1}. ${rule.name}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = onToggle,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AssistChip(onClick = onEdit, label = { Text(formatCondition(rule.condition)) })
                AssistChip(onClick = onEdit, label = { Text(formatTarget(rule.target)) })
                AssistChip(onClick = onEdit, label = { Text("防抖 ${rule.debounceSeconds}s") })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onMoveUp, enabled = index > 0) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移")
                }
                IconButton(onClick = onMoveDown, enabled = index < total - 1) {
                    Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = "编辑")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultRuleCard(
    modifier: Modifier = Modifier,
    defaultTarget: VpnTarget,
    defaultDebounceSeconds: Int,
    onSelectTarget: (VpnTarget) -> Unit,
    onSelectDebounceSeconds: (Int) -> Unit,
) {
    val options = listOf(
        VpnTarget.Vpn("sfa") to "开启",
        VpnTarget.None to "关闭",
        VpnTarget.Keep to "保持",
    )
    val presetDebounces = listOf(0, 2, 3, 5, 10)
    val isCustomDebounce = defaultDebounceSeconds !in presetDebounces
    var showCustomDebounceDialog by remember { mutableStateOf(false) }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "默认规则",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = "未命中上方规则时的 sing-box 默认动作",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val textMeasurer = rememberTextMeasurer()
                val textStyle = MaterialTheme.typography.labelLarge
                val density = LocalDensity.current

                val totalTextWidth = remember(options, textStyle, density) {
                    options.sumOf { (_, label) ->
                        textMeasurer.measure(label, textStyle).size.width
                    }
                }
                val buttonPadding = with(density) { (44.dp * options.size).roundToPx() }
                val estimatedWidth = totalTextWidth + buttonPadding
                val availableWidth = with(density) { maxWidth.roundToPx() }

                if (estimatedWidth > availableWidth) {
                    DefaultTargetDropdown(
                        options = options,
                        selectedTarget = defaultTarget,
                        onSelectTarget = onSelectTarget,
                    )
                } else {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        options.forEachIndexed { index, (target, label) ->
                            SegmentedButton(
                                selected = defaultTarget == target,
                                onClick = { onSelectTarget(target) },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                            ) {
                                Text(label, maxLines = 1)
                            }
                        }
                    }
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "防抖延迟",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    presetDebounces.forEach { sec ->
                        FilterChip(
                            selected = defaultDebounceSeconds == sec,
                            onClick = { onSelectDebounceSeconds(sec) },
                            label = { Text("${sec}s") },
                        )
                    }
                    FilterChip(
                        selected = isCustomDebounce,
                        onClick = { showCustomDebounceDialog = true },
                        label = {
                            Text(if (isCustomDebounce) "自定义 ${defaultDebounceSeconds}s" else "自定义")
                        },
                    )
                }
            }
        }
    }

    if (showCustomDebounceDialog) {
        var inputText by remember(defaultDebounceSeconds) {
            mutableStateOf(defaultDebounceSeconds.toString())
        }
        AlertDialog(
            onDismissRequest = { showCustomDebounceDialog = false },
            title = { Text("默认规则防抖延迟") },
            text = {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { input -> inputText = input.filter { it.isDigit() } },
                    label = { Text("秒数（>= 0）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val sec = (inputText.toIntOrNull() ?: defaultDebounceSeconds).coerceAtLeast(0)
                        onSelectDebounceSeconds(sec)
                        showCustomDebounceDialog = false
                    },
                ) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDebounceDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun DefaultTargetDropdown(
    options: List<Pair<VpnTarget, String>>,
    selectedTarget: VpnTarget,
    onSelectTarget: (VpnTarget) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selectedTarget }?.second ?: "开启"

    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            onClick = { expanded = true },
            shape = RoundedCornerShape(12.dp),
            color = if (isSystemInDarkTheme()) {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surfaceDim
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = selectedLabel,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.Rounded.UnfoldMore,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (target, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        onSelectTarget(target)
                        expanded = false
                    },
                    leadingIcon = {
                        if (target == selectedTarget) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                )
            }
        }
    }
}

private enum class ConditionKind {
    SSID_IN,
    ANY_WIFI,
    NO_WIFI,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleEditorDialog(
    app: AutoVpnApp,
    initial: Rule,
    isNew: Boolean,
    currentSsid: String?,
    onDismiss: () -> Unit,
    onSave: (Rule) -> Unit,
) {
    val scope = rememberCoroutineScope()

    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var condKind by remember(initial.id) {
        mutableStateOf(
            when (initial.condition) {
                is WifiCondition.SsidIn -> ConditionKind.SSID_IN
                WifiCondition.AnyWifi -> ConditionKind.ANY_WIFI
                WifiCondition.NoWifi -> ConditionKind.NO_WIFI
            },
        )
    }
    var ssids by remember(initial.id) {
        mutableStateOf(
            (initial.condition as? WifiCondition.SsidIn)?.ssids.orEmpty(),
        )
    }
    var newSsidText by remember(initial.id) { mutableStateOf("") }
    var target by remember(initial.id) { mutableStateOf(initial.target) }
    var debounceText by remember(initial.id) { mutableStateOf(initial.debounceSeconds.toString()) }

    var savedWifiList by remember(initial.id) { mutableStateOf<List<String>?>(null) }
    var savedWifiError by remember(initial.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建规则" else "编辑规则") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称") },
                    placeholder = { Text("例如：家里 Wi-Fi 关闭 VPN") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("触发条件", style = MaterialTheme.typography.labelLarge)
                Column {
                    listOf(
                        ConditionKind.SSID_IN to "指定 Wi-Fi (SSID)",
                        ConditionKind.ANY_WIFI to "任意其他 Wi-Fi",
                        ConditionKind.NO_WIFI to "无 Wi-Fi（关闭或断开）",
                    ).forEach { (kind, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            RadioButton(
                                selected = condKind == kind,
                                onClick = { condKind = kind },
                            )
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                AnimatedVisibility(
                    visible = condKind == ConditionKind.SSID_IN,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (ssids.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                ssids.forEach { ssid ->
                                    InputChip(
                                        selected = true,
                                        onClick = { ssids = ssids - ssid },
                                        label = { Text(ssid) },
                                        trailingIcon = {
                                            Icon(Icons.Rounded.Close, contentDescription = "移除")
                                        },
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = newSsidText,
                                onValueChange = { newSsidText = it },
                                label = { Text("输入 SSID") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    val trimmed = newSsidText.trim()
                                    if (trimmed.isNotEmpty() && trimmed !in ssids) {
                                        ssids = ssids + trimmed
                                    }
                                    newSsidText = ""
                                },
                            ) {
                                Text("添加")
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                enabled = !currentSsid.isNullOrBlank(),
                                onClick = {
                                    val cur = currentSsid?.trim()
                                    if (!cur.isNullOrEmpty() && cur !in ssids) {
                                        ssids = ssids + cur
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = if (!currentSsid.isNullOrBlank()) "当前: $currentSsid" else "无当前 Wi-Fi",
                                    maxLines = 1,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val res = app.rootBridge.getSavedWifiSsids()
                                        if (res.isSuccess) {
                                            savedWifiError = null
                                            savedWifiList = res.getOrDefault(emptyList())
                                        } else {
                                            savedWifiError = res.exceptionOrNull()?.message ?: "读取失败"
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("从已保存选取", maxLines = 1)
                            }
                        }

                        if (savedWifiError != null) {
                            Text(
                                text = "无法读取已保存 Wi-Fi: $savedWifiError",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                Text("执行动作", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        VpnTarget.Vpn("sfa") to "开启 sing-box",
                        VpnTarget.None to "关闭 VPN",
                        VpnTarget.Keep to "保持现状",
                    ).forEach { (candidate, label) ->
                        FilterChip(
                            selected = target == candidate,
                            onClick = { target = candidate },
                            label = { Text(label) },
                        )
                    }
                }

                Text("防抖延迟（秒）", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0, 2, 3, 5, 10).forEach { sec ->
                        FilterChip(
                            selected = debounceText == sec.toString(),
                            onClick = { debounceText = sec.toString() },
                            label = { Text("${sec}s") },
                        )
                    }
                }
                OutlinedTextField(
                    value = debounceText,
                    onValueChange = { input -> debounceText = input.filter { it.isDigit() } },
                    label = { Text("自定义秒数") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            val canSave = condKind != ConditionKind.SSID_IN || ssids.isNotEmpty()
            TextButton(
                enabled = canSave,
                onClick = {
                    val condition = when (condKind) {
                        ConditionKind.SSID_IN -> WifiCondition.SsidIn(ssids)
                        ConditionKind.ANY_WIFI -> WifiCondition.AnyWifi
                        ConditionKind.NO_WIFI -> WifiCondition.NoWifi
                    }
                    val finalName = name.trim().ifEmpty { formatCondition(condition) }
                    val sec = (debounceText.toIntOrNull() ?: 3).coerceAtLeast(0)
                    onSave(
                        initial.copy(
                            name = finalName,
                            condition = condition,
                            target = target,
                            debounceSeconds = sec,
                        ),
                    )
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )

    val pickerList = savedWifiList
    if (pickerList != null) {
        SavedWifiPickerDialog(
            available = pickerList,
            alreadySelected = ssids,
            onDismiss = { savedWifiList = null },
            onConfirm = { picked ->
                ssids = (ssids + picked).distinct()
                savedWifiList = null
            },
        )
    }
}

@Composable
private fun SavedWifiPickerDialog(
    available: List<String>,
    alreadySelected: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    var selected by remember { mutableStateOf(alreadySelected.toSet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择已保存的 Wi-Fi") },
        text = {
            if (available.isEmpty()) {
                Text("未读取到已保存的 Wi-Fi 列表")
            } else {
                Box(modifier = Modifier.heightIn(max = 360.dp)) {
                    LazyColumn {
                        items(available) { ssid ->
                            val checked = ssid in selected
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selected = if (it) selected + ssid else selected - ssid
                                    },
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(ssid, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected.toList()) }) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

private fun formatCondition(condition: WifiCondition): String = when (condition) {
    is WifiCondition.SsidIn -> "指定 Wi-Fi: ${condition.ssids.joinToString(", ")}"
    WifiCondition.AnyWifi -> "任意其他 Wi-Fi"
    WifiCondition.NoWifi -> "无 Wi-Fi"
}
