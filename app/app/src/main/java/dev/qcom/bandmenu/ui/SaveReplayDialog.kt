package dev.qcom.bandmenu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.AppTheme
import dev.qcom.bandmenu.R
import dev.qcom.bandmenu.network.ReplayCsvExporter
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.CheckboxDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** Prompt to name the exported replay log and pick save format(s) under `QBM/replay/`. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SaveReplayDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, saveNdjson: Boolean, saveCsv: Boolean, compress: Boolean) -> Unit
) {
    var name by remember(show) { mutableStateOf(ReplayCsvExporter.defaultBaseName()) }
    var saveNdjson by remember(show) { mutableStateOf(true) }
    var saveCsv by remember(show) { mutableStateOf(false) }
    var compress by remember(show) { mutableStateOf(true) }

    WindowDialog(
        show = show,
        title = stringResource(R.string.net_save_replay),
        onDismissRequest = onDismiss
    ) {
        Text(
            stringResource(R.string.net_save_replay_name),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
        Spacer(Modifier.height(6.dp))
        TextField(
            value = name,
            onValueChange = { name = it },
            label = when {
                compress -> "replay.zip"
                saveNdjson -> "replay.ndjson"
                else -> "replay.csv"
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
        )
        Spacer(Modifier.height(12.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FormatCheckbox("NDJSON", saveNdjson) { saveNdjson = !saveNdjson }
            FormatCheckbox("CSV", saveCsv) { saveCsv = !saveCsv }
            FormatCheckbox(stringResource(R.string.net_save_replay_compress), compress) { compress = !compress }
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(
                text = stringResource(R.string.common_cancel),
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                text = stringResource(R.string.common_save),
                onClick = { onSave(name, saveNdjson, saveCsv, compress) },
                enabled = saveNdjson || saveCsv,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary()
            )
        }
    }
}

@Composable
private fun FormatCheckbox(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = {
                    onToggle()
                    haptic.performHapticFeedback(
                        if (checked) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn
                    )
                }
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Checkbox(
            state = if (checked) ToggleableState.On else ToggleableState.Off,
            onClick = null,
            colors = CheckboxDefaults.checkboxColors(
                checkedBackgroundColor = if (AppTheme.light) MiuixTheme.colorScheme.primary else Color.White,
                checkedForegroundColor = if (AppTheme.light) Color.White else Color.Black
            )
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onBackground
        )
    }
}
