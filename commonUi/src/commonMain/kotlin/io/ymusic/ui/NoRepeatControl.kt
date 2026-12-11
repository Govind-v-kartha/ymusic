package io.ymusic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ymusic.settings.AppSettings
import io.ymusic.settings.flow
import io.ymusic.settings.put
import io.ymusic.ui.resources.Res
import io.ymusic.ui.resources.dialog_cancel
import io.ymusic.ui.resources.no_repeat_chip
import io.ymusic.ui.resources.settings_no_repeat_12h
import io.ymusic.ui.resources.settings_no_repeat_1d
import io.ymusic.ui.resources.settings_no_repeat_1h
import io.ymusic.ui.resources.settings_no_repeat_24h
import io.ymusic.ui.resources.settings_no_repeat_2h
import io.ymusic.ui.resources.settings_no_repeat_30d
import io.ymusic.ui.resources.settings_no_repeat_3h
import io.ymusic.ui.resources.settings_no_repeat_48h
import io.ymusic.ui.resources.settings_no_repeat_4h
import io.ymusic.ui.resources.settings_no_repeat_7d
import io.ymusic.ui.resources.settings_no_repeat_8h
import io.ymusic.ui.resources.settings_no_repeat_custom
import io.ymusic.ui.resources.settings_no_repeat_custom_apply
import io.ymusic.ui.resources.settings_no_repeat_custom_hint
import io.ymusic.ui.resources.settings_no_repeat_custom_title
import io.ymusic.ui.resources.settings_no_repeat_hours
import io.ymusic.ui.resources.settings_no_repeat_hours_helper
import io.ymusic.ui.resources.settings_no_repeat_n_days
import io.ymusic.ui.resources.settings_no_repeat_n_hours
import io.ymusic.ui.resources.settings_no_repeat_off
import io.ymusic.ui.resources.settings_no_repeat_unit_days
import io.ymusic.ui.resources.settings_no_repeat_unit_hours
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

val NoRepeatOptions: List<Pair<Int, StringResource>> = listOf(
    0 to Res.string.settings_no_repeat_off,
    1 to Res.string.settings_no_repeat_1h,
    2 to Res.string.settings_no_repeat_2h,
    4 to Res.string.settings_no_repeat_4h,
    8 to Res.string.settings_no_repeat_8h,
    24 to Res.string.settings_no_repeat_24h,
    48 to Res.string.settings_no_repeat_48h,
    168 to Res.string.settings_no_repeat_7d,
    720 to Res.string.settings_no_repeat_30d,
)

val RestOptions: List<Pair<Long, StringResource>> = listOf(
    1L * 3600 * 1000 to Res.string.settings_no_repeat_1h,
    3L * 3600 * 1000 to Res.string.settings_no_repeat_3h,
    12L * 3600 * 1000 to Res.string.settings_no_repeat_12h,
    24L * 3600 * 1000 to Res.string.settings_no_repeat_24h,
)

private const val MIN_CUSTOM_HOURS = 1
private const val MAX_CUSTOM_DAYS = 365
private const val MAX_CUSTOM_HOURS = MAX_CUSTOM_DAYS * 24

@Composable
fun noRepeatLabel(hours: Int): String {
    if (hours <= 0) return stringResource(Res.string.settings_no_repeat_off)
    NoRepeatOptions.firstOrNull { it.first == hours }?.let { return stringResource(it.second) }
    if (hours >= 24 && hours % 24 == 0) {
        val days = hours / 24
        return if (days == 1) stringResource(Res.string.settings_no_repeat_1d)
        else stringResource(Res.string.settings_no_repeat_n_days, days)
    }
    return if (hours == 1) stringResource(Res.string.settings_no_repeat_1h)
    else stringResource(Res.string.settings_no_repeat_n_hours, hours)
}

@Composable
fun NoRepeatDropdownMenu(
    expanded: Boolean,
    currentHours: Int,
    onDismissRequest: () -> Unit,
    onSelect: (Int) -> Unit,
    onCustomClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val isPreset = NoRepeatOptions.any { it.first == currentHours }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest, modifier = modifier) {
        NoRepeatOptions.forEach { (value, labelRes) ->
            val selected = value == currentHours
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(labelRes),
                        color = if (selected) DesignColors.Accent else DesignColors.Ink,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                },
                trailingIcon = {
                    if (selected) {
                        Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = DesignColors.Accent)
                    }
                },
                onClick = {
                    onDismissRequest()
                    onSelect(value)
                },
            )
        }
        if (onCustomClick != null) {
            val customSelected = !isPreset && currentHours > 0
            DropdownMenuItem(
                text = {
                    val text = if (customSelected) {
                        "${stringResource(Res.string.settings_no_repeat_custom)} (${noRepeatLabel(currentHours)})"
                    } else {
                        stringResource(Res.string.settings_no_repeat_custom)
                    }
                    Text(
                        text,
                        color = if (customSelected) DesignColors.Accent else DesignColors.Ink,
                        fontWeight = if (customSelected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                },
                trailingIcon = {
                    if (customSelected) {
                        Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = DesignColors.Accent)
                    }
                },
                onClick = {
                    onDismissRequest()
                    onCustomClick()
                },
            )
        }
    }
}

@Composable
fun CustomNoRepeatDialog(
    initialHours: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var useDays by remember { mutableStateOf(initialHours >= 24 && initialHours % 24 == 0) }
    var text by remember {
        val initialValue = when {
            initialHours <= 0 -> 24
            useDays -> (initialHours / 24).coerceIn(1, MAX_CUSTOM_DAYS)
            else -> initialHours.coerceIn(MIN_CUSTOM_HOURS, MAX_CUSTOM_HOURS)
        }
        mutableStateOf(initialValue.toString())
    }
    val parsed = text.toIntOrNull()
    val maxForUnit = if (useDays) MAX_CUSTOM_DAYS else MAX_CUSTOM_HOURS
    val valid = parsed != null && parsed in 1..maxForUnit

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.settings_no_repeat_custom_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(Res.string.settings_no_repeat_custom_hint),
                    style = TextStyle(fontSize = 12.sp, color = DesignColors.InkSecondary),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !useDays,
                        onClick = { useDays = false },
                        label = { Text(stringResource(Res.string.settings_no_repeat_unit_hours)) },
                    )
                    FilterChip(
                        selected = useDays,
                        onClick = { useDays = true },
                        label = { Text(stringResource(Res.string.settings_no_repeat_unit_days)) },
                    )
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { raw -> text = raw.filter { it in '0'..'9' }.take(4) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = text.isNotEmpty() && !valid,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    val value = parsed ?: return@TextButton
                    onConfirm((if (useDays) value * 24 else value).coerceIn(MIN_CUSTOM_HOURS, MAX_CUSTOM_HOURS))
                },
            ) { Text(stringResource(Res.string.settings_no_repeat_custom_apply)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.dialog_cancel)) }
        },
    )
}

@Composable
fun NoRepeatRow(graph: AppGraph) {
    val scope = rememberCoroutineScope()
    val current by remember(graph) { graph.settings.flow(AppSettings.noRepeatHours) }.collectAsState()
    var open by remember { mutableStateOf(false) }
    var customOpen by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .padding(horizontal = DesignSpacing.SettingsRowHorizontal, vertical = DesignSpacing.SettingsRowVertical),
        ) {
            Text(
                stringResource(Res.string.settings_no_repeat_hours),
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DesignColors.Ink),
            )
            Text(
                noRepeatLabel(current),
                style = TextStyle(fontSize = 12.sp, color = DesignColors.InkSecondary),
                modifier = Modifier.padding(top = DesignSpacing.Space2),
            )
            Text(
                stringResource(Res.string.settings_no_repeat_hours_helper),
                style = TextStyle(fontSize = 11.sp, color = DesignColors.InkSecondary),
                modifier = Modifier.padding(top = DesignSpacing.Space2),
            )
        }
        NoRepeatDropdownMenu(
            expanded = open,
            currentHours = current,
            onDismissRequest = { open = false },
            onSelect = { scope.launch { graph.settings.put(AppSettings.noRepeatHours, it) } },
            onCustomClick = { customOpen = true },
        )
    }
    if (customOpen) {
        CustomNoRepeatDialog(
            initialHours = current,
            onDismiss = { customOpen = false },
            onConfirm = { hours ->
                customOpen = false
                scope.launch { graph.settings.put(AppSettings.noRepeatHours, hours) }
            },
        )
    }
}

@Composable
fun NoRepeatChip(graph: AppGraph, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val current by remember(graph) { graph.settings.flow(AppSettings.noRepeatHours) }.collectAsState()
    var open by remember { mutableStateOf(false) }
    var customOpen by remember { mutableStateOf(false) }
    val label = stringResource(Res.string.no_repeat_chip, noRepeatLabel(current))
    Box(modifier) {
        ChipTapArea({ open = true }) { indication ->
            Row(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .then(indication)
                    .chipPadding(leadingIcon = true),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.History,
                    null,
                    Modifier.size(16.dp).spokenAs(label),
                    tint = DesignColors.InkSoft,
                )
                Text(
                    label,
                    style = TextStyle(fontSize = ChipTextSize, fontWeight = FontWeight.Medium, color = DesignColors.Ink),
                    maxLines = 1,
                )
            }
        }
        NoRepeatDropdownMenu(
            expanded = open,
            currentHours = current,
            onDismissRequest = { open = false },
            onSelect = { scope.launch { graph.settings.put(AppSettings.noRepeatHours, it) } },
            onCustomClick = { customOpen = true },
        )
    }
    if (customOpen) {
        CustomNoRepeatDialog(
            initialHours = current,
            onDismiss = { customOpen = false },
            onConfirm = { hours ->
                customOpen = false
                scope.launch { graph.settings.put(AppSettings.noRepeatHours, hours) }
            },
        )
    }
}
