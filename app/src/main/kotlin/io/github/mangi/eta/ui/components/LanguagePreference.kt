package io.github.mangi.eta.ui.components

import android.os.LocaleList
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.data.repository.LanguageSettingsRepository
import io.github.mangi.eta.ui.app.LocalUiStyle
import io.github.mangi.eta.ui.components.coui.CouiDropdownPreference
import io.github.mangi.eta.ui.components.coui.CouiSettingsIcon
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LanguagePreference(
    iconTint: Color = MiuixTheme.colorScheme.onBackground,
    startAction: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    var localeState by remember(appContext) { mutableStateOf<Pair<LanguageSettingsRepository, java.util.Locale?>?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, appContext, configuration) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val currentRepository = localeState?.first
            localeState = withContext(Dispatchers.IO) {
                val repository = currentRepository ?: LanguageSettingsRepository(appContext)
                repository to repository.selectedLocale()
            }
        }
    }
    val (repository, selectedLocale) = localeState ?: return
    val locales = repository.supportedLocales
    val labels = listOf(stringResource(R.string.settings_language_system)) +
        locales.map { it.getDisplayName(it) }
    val selectedIndex = selectedLocale?.let { selected ->
        locales.indexOfFirst { LocaleList.matchesLanguageAndScript(it, selected) } + 1
    } ?: 0
    val onSelect: (Int) -> Unit = { index ->
        if (index in labels.indices) {
            scope.launch {
                val locale = if (index == 0) null else locales[index - 1]
                localeState = withContext(Dispatchers.IO) {
                    repository.selectLocale(locale)
                    repository to repository.selectedLocale()
                }
            }
        }
    }

    when (LocalUiStyle.current) {
        AppearanceUiStyle.COUI -> {
            CouiDropdownPreference(
                title = stringResource(R.string.settings_language),
                items = labels,
                selectedIndex = selectedIndex,
                icon = if (startAction != null) {
                    { CouiSettingsIcon(icon = Icons.Rounded.Language, tint = iconTint) }
                } else {
                    null
                },
                onSelectedIndexChange = onSelect,
            )
        }
        AppearanceUiStyle.MIUIX -> {
            OverlayDropdownPreference(
                title = stringResource(R.string.settings_language),
                items = labels,
                selectedIndex = selectedIndex,
                startAction = startAction,
                onSelectedIndexChange = onSelect,
            )
        }
    }
}
