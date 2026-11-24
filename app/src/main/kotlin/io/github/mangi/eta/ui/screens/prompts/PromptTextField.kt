package io.github.mangi.eta.ui.screens.prompts

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentTokenEstimator
import io.github.mangi.eta.ui.components.EtaTextButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PromptTextField(
    label: String,
    subtitle: String?,
    value: String,
    editable: Boolean,
    hasOverride: Boolean,
    onValueChange: (String) -> Unit,
    onReset: () -> Unit,
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val paste = {
        val text = readClipboard(context)
        if (text.isEmpty()) toast(context, context.getString(R.string.prompt_field_paste_empty))
        else onValueChange(text)
    }

    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        Text(label, style = MiuixTheme.textStyles.body2, modifier = Modifier.padding(bottom = 8.dp))
        if (subtitle != null) {
            Text(
                subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        PromptInput(label, value, editable, onValueChange, Modifier.height(180.dp))
        PromptFieldActions(value, editable, hasOverride, { expanded = true }, paste, { onValueChange("") }, onReset)
    }

    if (expanded) {
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(
                Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.9f).imePadding()
                    .background(MiuixTheme.colorScheme.surfaceContainer, RoundedCornerShape(20.dp))
                    .padding(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = MiuixTheme.textStyles.body1, modifier = Modifier.weight(1f))
                    EtaTextButton(stringResource(R.string.action_done), { expanded = false })
                }
                PromptInput(label, value, editable, onValueChange, Modifier.weight(1f))
                PromptFieldActions(value, editable, hasOverride, null, paste, { onValueChange("") }, onReset)
            }
        }
    }
}

@Composable
private fun PromptInput(
    label: String,
    value: String,
    editable: Boolean,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
) {
    val colors = MiuixTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        readOnly = !editable,
        textStyle = MiuixTheme.textStyles.body2.copy(
            color = if (editable) colors.onSurface else colors.onSurfaceVariantSummary,
        ),
        cursorBrush = SolidColor(colors.primary),
        modifier = modifier.fillMaxWidth()
            .semantics { contentDescription = label }
            .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .padding(12.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PromptFieldActions(
    value: String,
    editable: Boolean,
    modified: Boolean,
    onExpand: (() -> Unit)?,
    onPaste: () -> Unit,
    onClear: () -> Unit,
    onReset: () -> Unit,
) {
    val tokens = remember(value) { AgentTokenEstimator.text(value) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.prompt_field_stats, value.length, tokens),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(1f),
        )
        FlowRow(modifier = Modifier.weight(2.5f), horizontalArrangement = Arrangement.End) {
            if (onExpand != null) PromptFieldAction(R.string.prompt_field_expand, true, onExpand)
            PromptFieldAction(R.string.prompt_field_paste, editable, onPaste)
            PromptFieldAction(R.string.prompt_field_clear, editable && (!modified || value.isNotEmpty()), onClear)
            PromptFieldAction(R.string.prompt_field_reset, editable && modified, onReset)
        }
    }
}

@Composable
private fun PromptFieldAction(label: Int, enabled: Boolean, action: () -> Unit) {
    EtaTextButton(
        text = stringResource(label),
        onClick = action,
        enabled = enabled,
        minWidth = 0.dp,
        minHeight = 44.dp,
        insideMargin = PaddingValues(horizontal = 5.dp),
        textStyle = MiuixTheme.textStyles.footnote2,
    )
}

private fun readClipboard(context: Context): String {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return ""
    val clip = clipboard.primaryClip ?: return ""
    return if (clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
}
