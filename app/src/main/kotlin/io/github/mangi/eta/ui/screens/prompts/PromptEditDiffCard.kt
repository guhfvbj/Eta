package io.github.mangi.eta.ui.screens.prompts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun EditDiffCard(diff: PromptEditDiff) {
    EtaPreferenceGroup(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.padding(16.dp)) {
            if (diff.changedSegments.isEmpty()) {
                Text(stringResource(R.string.prompt_edit_diff_same), style = MiuixTheme.textStyles.footnote2)
            }
            diff.changedSegments.forEach { change ->
                Text(
                    stringResource(
                        R.string.prompt_edit_diff_segment,
                        editableSegmentLabel(change.segment),
                        change.beforeChars,
                        change.afterChars,
                    ),
                    style = MiuixTheme.textStyles.footnote2,
                )
            }
        }
    }
}
