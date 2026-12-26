package dev.redstar.phoneasaudio.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// Keep raw input (including an empty field) even if a group is collapsed or the
// display rotates. No number is rounded or corrected as a side effect of editing.
@Composable
internal fun rememberNumber(initial: Int) = rememberSaveable { mutableStateOf(initial.toString()) }

internal val MutableState<String>.number: Int get() = value.toIntOrNull() ?: -1

@Composable
internal fun TuningHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun FieldTitle(title: String, resetLabel: String, changed: Boolean, reset: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold)
        if (changed) {
            TextButton(onClick = reset, contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.semantics { contentDescription = "$title，恢复默认值：$resetLabel" }) {
                Text("恢复 $resetLabel")
            }
        }
    }
}

@Composable
internal fun NumberControl(
    title: String, input: MutableState<String>, range: IntRange, unit: String, default: Int,
    auto: Boolean = false, resolved: Int? = null, conflict: String? = null,
) {
    val number = input.number
    val focus = LocalFocusManager.current
    val bounds = if (range.first == range.last) "${range.first} $unit" else "${range.first}–${range.last} $unit"
    val rule = if (auto) "$bounds，或 0（自动）" else bounds
    val automatic = auto && number == 0
    val problem = when {
        input.value.isEmpty() -> "请输入数值：$rule"
        !automatic && number !in range -> "请输入$rule"
        else -> conflict
    }
    val resetLabel = if (auto) "自动" else "$default $unit"
    val update = { newValue: Int ->
        focus.clearFocus()
        input.value = newValue.toString()
    }
    // In auto-capable fields, jump across the invalid gap between 0 and the
    // smallest manual value. The raw 0, not the resolved value, is saved.
    val minus = when {
        number > range.last -> range.last
        number > range.first -> number - 1
        auto && number > 0 -> 0
        else -> null
    }
    val plus = when {
        number < range.first -> range.first
        number < range.last -> number + 1
        else -> null
    }
    Column(Modifier.fillMaxWidth()) {
        FieldTitle(title, resetLabel, input.value != default.toString()) { update(default) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            StepButton("−", "减少$title", minus) { update(it) }
            OutlinedTextField(
                value = input.value,
                onValueChange = { text ->
                    if (text.length <= 8 && text.all { it in '0'..'9' }) input.value = text
                },
                modifier = Modifier.weight(1f).semantics {
                    contentDescription = "$title，$rule"
                    if (problem != null) error(problem)
                },
                singleLine = true, isError = problem != null,
                shape = RoundedCornerShape(16.dp),
                textStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            )
            StepButton("+", "增加$title", plus) { update(it) }
        }
        val hint = when {
            automatic && resolved != null -> "$bounds，或 0（自动：$resolved $unit）"
            else -> rule
        }
        Text(problem ?: hint, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium,
            color = if (problem == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun StepButton(text: String, description: String, target: Int?, choose: (Int) -> Unit) {
    FilledTonalIconButton(onClick = { target?.let(choose) }, enabled = target != null,
        modifier = Modifier.size(48.dp).semantics { contentDescription = description }) {
        Text(text, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
internal fun LatencySwitch(checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChecked)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("请求低延迟", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            TuningHint("默认关闭。Android 可能忽略此请求。")
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
internal fun Options(
    title: String, values: List<Int>, current: Int, default: Int, label: (Int) -> String,
    enabled: (Int) -> Boolean = { true }, choose: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column {
        FieldTitle(title, label(default), current != default) { choose(default) }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val minWidth = 64.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val columns = ((maxWidth + 8.dp) / (minWidth + 8.dp)).toInt().coerceIn(1, minOf(3, values.size))
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                values.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { value ->
                            val selected = current == value
                            val available = enabled(value)
                            Surface(
                                selected = selected, enabled = available, onClick = { choose(value) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { role = Role.RadioButton },
                                shape = RoundedCornerShape(if (selected) 14.dp else 28.dp),
                                color = if (selected) colors.primary else colors.surfaceContainerLowest,
                                contentColor = when {
                                    !available -> colors.onSurface.copy(alpha = 0.38f)
                                    selected -> colors.onPrimary
                                    else -> colors.onSurface
                                },
                                border = if (selected) null else BorderStroke(1.dp, colors.outlineVariant),
                            ) {
                                Box(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                                    Text(label(value), textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                                }
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}
