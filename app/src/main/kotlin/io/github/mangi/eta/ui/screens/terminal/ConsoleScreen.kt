package io.github.mangi.eta.ui.screens.terminal

import androidx.compose.animation.core.updateTransition
import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.TerminalKey
import io.github.mangi.eta.agent.terminal.TerminalModifiers
import io.github.mangi.eta.ui.state.ConsoleStore
import io.github.mangi.eta.ui.state.ConsoleUiState
import io.github.mangi.eta.ui.state.UserTerminalStore
import io.github.mangi.eta.ui.components.EtaMonospace
import io.github.mangi.eta.ui.components.captureGlassBackdrop
import io.github.mangi.eta.ui.components.rememberGlassBackdrop
import io.github.mangi.eta.ui.layout.horizontalCutoutPadding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 终端入口：PTY 可用时默认进入交互式控制台，块式终端作为“跑一条命令看结果”的简洁模式。 */
@Composable
internal fun TerminalEntryScreen(
    terminalStore: UserTerminalStore,
    consoleStore: ConsoleStore,
    onOpenEnvironment: () -> Unit,
) {
    val consoleState by consoleStore.uiState.collectAsStateWithLifecycle()
    var consoleMode by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        terminalStore.refreshLinuxReady()
        consoleStore.refreshLinuxEnvironment()
        consoleStore.probePtySupport()
    }
    when {
        // 探测只检查随包组件，结果几乎立即返回；期间留白，避免先闪出块式终端再切换。
        consoleState.ptySupported == null -> Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MiuixTheme.colorScheme.surface),
        )
        consoleMode && consoleState.ptySupported == true -> ConsoleScreen(
            store = consoleStore,
            terminalStore = terminalStore,
            onExitConsole = { consoleMode = false },
            onOpenEnvironment = onOpenEnvironment,
        )
        else -> UserTerminalScreen(
            store = terminalStore,
            onOpenEnvironment = onOpenEnvironment,
            onOpenConsole = if (consoleState.ptySupported == true) {
                { consoleMode = true }
            } else {
                null
            },
        )
    }
}

/**
 * 控制台：PTY 全屏视图，面向 TUI 与交互式 CLI。
 * 网格区域本身是输入目标，输入法与硬件键盘的输入直接编码为终端字节；键条补齐软键盘没有的按键。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConsoleScreen(
    store: ConsoleStore,
    terminalStore: UserTerminalStore,
    onExitConsole: () -> Unit,
    onOpenEnvironment: () -> Unit,
) {
    val state by store.uiState.collectAsStateWithLifecycle()
    val terminalState by terminalStore.uiState.collectAsStateWithLifecycle()
    var showTasks by remember { mutableStateOf(false) }
    var showSessions by remember { mutableStateOf(false) }
    var composing by remember(state.activeSessionId) { mutableStateOf("") }
    var followTrigger by remember(state.activeSessionId) { mutableIntStateOf(0) }
    var selection by remember(state.activeSessionId) { mutableStateOf<ConsoleGridSelection?>(null) }
    val modifierKeys = remember { ConsoleModifierKeys() }
    val keyboard = remember { ConsoleKeyboardController() }
    val keyboardVisible = WindowInsets.isImeVisible
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val inputSink = remember(store, modifierKeys, state.activeSessionId) {
        object : ConsoleInputSink {
            override fun onText(text: String, modifiers: TerminalModifiers) {
                if (selection != null || text.isEmpty()) return
                followTrigger += 1
                store.sendText(text, modifierKeys.consume(modifiers))
            }

            override fun onKey(key: TerminalKey, modifiers: TerminalModifiers) {
                if (selection != null) return
                followTrigger += 1
                store.sendKey(key, modifierKeys.consume(modifiers))
            }

            override fun onComposingChange(text: String) {
                composing = text
            }
        }
    }
    BackHandler(enabled = selection != null) { selection = null }
    LaunchedEffect(keyboard) { keyboard.show() }
    val themeForeground = MiuixTheme.colorScheme.onSurface
    val themeBackground = MiuixTheme.colorScheme.surface
    LaunchedEffect(themeForeground, themeBackground) {
        store.setThemeColors(themeForeground.toArgb().toLong() and 0xFFFFFFFFL, themeBackground.toArgb().toLong() and 0xFFFFFFFFL)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MiuixTheme.colorScheme.surface)
            .horizontalCutoutPadding()
            .imePadding()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
    ) {
        TerminalToolbar(
            environment = state.environment,
            linuxEnvironment = state.linuxEnvironment,
            onSwitchEnvironment = store::switchEnvironment,
            sessionCount = state.sessions.size,
            daemonRunning = terminalState.daemonTasks.any { it.running },
            onOpenSessions = { showSessions = true },
            onOpenTasks = {
                terminalStore.refreshDaemonTasks()
                showTasks = true
            },
            modeTarget = TerminalModeTarget.BLOCKS,
            onSwitchMode = onExitConsole,
        )
        ConsoleGrid(
            state = state,
            composing = composing,
            followTrigger = followTrigger,
            selection = selection,
            onStartSelection = {
                selection = it
                composing = ""
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                keyboard.hide()
            },
            onMoveSelection = { range -> selection = selection?.copy(range = range) },
            onDismissSelection = { selection = null },
            onTap = keyboard::show,
            onScroll = store::sendScroll,
            onGridSize = { cols, rows -> store.open(state.environment, cols, rows) },
            onReconnect = store::reconnect,
            onOpenEnvironment = onOpenEnvironment,
            modifier = Modifier
                .weight(1f)
                .consoleTextInput(inputSink, keyboard),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(MiuixTheme.colorScheme.dividerLine),
        )
        val selected = selection
        if (selected != null) {
            ConsoleSelectionBar(
                onCopy = {
                    val text = selected.range.text(selected.frame.lines)
                    selection = null
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, text)))
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    }
                },
                onSelectAll = { selection = selected.copy(range = ConsoleSelectionRange.all(selected.frame.lines)) },
                onCancel = { selection = null },
            )
        } else {
            ConsoleKeyBar(
                modifierKeys = modifierKeys,
                keyboardVisible = keyboardVisible,
                onKey = { inputSink.onKey(it, TerminalModifiers.NONE) },
                onText = { inputSink.onText(it, TerminalModifiers.NONE) },
                onPaste = {
                    val sessionId = state.activeSessionId
                    scope.launch {
                        val clip = clipboard.getClipEntry()?.clipData ?: return@launch
                        val text = (0 until clip.itemCount)
                            .joinToString("") { clip.getItemAt(it).coerceToText(context) }
                        if (text.isNotEmpty() && selection == null && store.uiState.value.activeSessionId == sessionId) {
                            followTrigger += 1
                            store.paste(text)
                        }
                    }
                },
                onToggleKeyboard = { if (keyboardVisible) keyboard.hide() else keyboard.show() },
            )
        }
    }

    DaemonTasksDialog(
        show = showTasks,
        tasks = terminalState.daemonTasks,
        onDismiss = { showTasks = false },
        onStop = terminalStore::stopDaemonTask,
        onLoadLogs = terminalStore::daemonLogs,
    )

    SessionListDialog(
        show = showSessions,
        rows = state.sessions.map { session ->
            SessionDialogRow(
                id = session.id,
                environment = session.environment,
                subtitle = "",
                active = session.id == state.activeSessionId,
                running = !session.exited,
                alive = !session.exited,
            )
        },
        onDismiss = { showSessions = false },
        onSelect = store::switchSession,
        onRestart = store::restartSession,
        onClose = store::closeSession,
        onNew = store::newSession,
    )
}

private val GRID_HORIZONTAL_PADDING = 8.dp

/** 软键盘动画期间网格高度逐帧变化；停稳后再同步尺寸，避免程序被连续的 SIGWINCH 反复重绘。 */
private const val RESIZE_SETTLE_MS = 120L

@Composable
private fun ConsoleGrid(
    state: ConsoleUiState,
    composing: String,
    followTrigger: Int,
    selection: ConsoleGridSelection?,
    onStartSelection: (ConsoleGridSelection) -> Unit,
    onMoveSelection: (ConsoleSelectionRange) -> Unit,
    onDismissSelection: () -> Unit,
    onTap: () -> Unit,
    onScroll: (up: Boolean, col: Int, row: Int, steps: Int) -> Unit,
    onGridSize: (cols: Int, rows: Int) -> Unit,
    onReconnect: () -> Unit,
    onOpenEnvironment: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val cellStyle = MiuixTheme.textStyles.footnote1.copy(fontFamily = EtaMonospace)
    val glyphs = remember(textMeasurer, cellStyle) { ConsoleGlyphCache(textMeasurer, cellStyle) }
    val metrics = remember(glyphs) { glyphs.metrics() }
    val colors = MiuixTheme.colorScheme
    val palette = remember(colors.onSurface, colors.surface, colors.primary) {
        ConsolePalette(
            foreground = colors.onSurface,
            background = colors.surface,
            composing = colors.primary,
            selection = colors.primary.copy(alpha = 0.28f),
        )
    }
    val currentOnGridSize by rememberUpdatedState(onGridSize)
    val hasSession by rememberUpdatedState(state.activeSessionId != null)
    val selecting = selection != null
    val frame = selection?.frame ?: state.frame

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val cols = with(density) { ((maxWidth - GRID_HORIZONTAL_PADDING * 2).toPx() / metrics.width).toInt() }
        val rows = with(density) { (maxHeight.toPx() / metrics.height).toInt() }
        LaunchedEffect(cols, rows, state.environment, selecting) {
            // Hiding the IME for selection should not resize the live TUI mid-gesture.
            if (cols <= 0 || rows <= 0 || selecting) return@LaunchedEffect
            if (hasSession) delay(RESIZE_SETTLE_MS)
            currentOnGridSize(cols, rows)
        }

        val disconnected = state.exited || state.failMessage != null
        key(state.activeSessionId) {
            // The alternate buffer is a separate viewport. Leave the main scrollback anchored as it was.
            val mainListState = rememberLazyListState(
                initialFirstVisibleItemIndex = if (frame.altScreenActive) 0 else frame.lines.lastIndex.coerceAtLeast(0),
            )
            val altListState = rememberLazyListState()
            val listState = if (frame.altScreenActive) altListState else mainListState
            val autoFollow = rememberTerminalAutoFollow(
                listState = mainListState,
                contentKey = frame.takeUnless { it.altScreenActive },
            )
            val bottomPadding = if (selection != null && !frame.altScreenActive) {
                (maxHeight - selection.viewportHeight).coerceAtLeast(0.dp)
            } else {
                0.dp
            }
            LaunchedEffect(followTrigger) {
                if (followTrigger > 0 && !frame.altScreenActive && !selecting) {
                    autoFollow.snapToBottom()
                }
            }
            val listBackdrop = rememberGlassBackdrop()
            val scrollButtonTransition = updateTransition(
                targetState = autoFollow.showScrollToBottom && !disconnected && !selecting && !frame.altScreenActive,
                label = "consoleGridScrollToBottom",
            )
            val buttonActive = scrollButtonTransition.currentState || scrollButtonTransition.targetState
            val cursorLineIndex = frame.lines.size - frame.screenRows + frame.cursorRow
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (frame.altScreenActive) Modifier else Modifier.nestedScroll(autoFollow.nestedScrollConnection))
                    .consoleGridGestures(
                        listState = listState,
                        metrics = metrics,
                        horizontalPadding = GRID_HORIZONTAL_PADDING,
                        viewportHeight = maxHeight,
                        frame = frame,
                        selection = selection,
                        onStartSelection = onStartSelection,
                        onMoveSelection = onMoveSelection,
                        onDismissSelection = onDismissSelection,
                        onTap = onTap,
                        onScroll = onScroll,
                    )
                    .captureGlassBackdrop(if (buttonActive) listBackdrop else null),
                contentPadding = PaddingValues(
                    start = GRID_HORIZONTAL_PADDING,
                    end = GRID_HORIZONTAL_PADDING,
                    bottom = bottomPadding,
                ),
                userScrollEnabled = !frame.altScreenActive && (selecting || !frame.mouseTrackingActive),
            ) {
                itemsIndexed(
                    items = frame.lines,
                    key = { _, line -> line.id },
                    contentType = { _, _ -> "console-line" },
                ) { index, line ->
                    val onCursorLine = !selecting && state.connected && index == cursorLineIndex
                    ConsoleGridLine(
                        line = line,
                        cursorCol = if (onCursorLine && frame.cursorVisible) frame.cursorCol else null,
                        composing = if (onCursorLine) composing else "",
                        composingCol = frame.cursorCol,
                        palette = palette,
                        metrics = metrics,
                        glyphs = glyphs,
                        selectedColumns = selection?.range?.columnsIn(index, line.cells),
                        startHandleCol = selection?.range?.start?.takeIf { it.lineIndex == index }?.col,
                        endHandleCol = selection?.range?.end?.takeIf { it.lineIndex == index }?.col,
                    )
                }
            }
            TerminalScrollToBottomButton(
                transition = scrollButtonTransition,
                backdrop = listBackdrop,
                onClick = { autoFollow.scrollToBottom(animate = true) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            )
        }

        if (!selecting && disconnected) {
            TerminalPlaceholder(
                icon = MiuixIcons.Symbol.Computer,
                message = state.failMessage ?: stringResource(R.string.terminal_session_closed),
                actionText = stringResource(R.string.terminal_reconnect),
                onAction = onReconnect,
                secondaryActionText = state.failMessage?.let { stringResource(R.string.terminal_open_environment) },
                onSecondaryAction = onOpenEnvironment,
                modifier = Modifier.background(colors.surface),
            )
        }
    }
}

@Composable
private fun ConsoleSelectionBar(onCopy: () -> Unit, onSelectAll: () -> Unit, onCancel: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val margin = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
        TextButton(
            text = stringResource(R.string.terminal_selection_copy),
            onClick = onCopy,
            colors = ButtonDefaults.textButtonColorsPrimary(),
            minWidth = 0.dp,
            minHeight = 36.dp,
            insideMargin = margin,
        )
        TextButton(
            text = stringResource(R.string.terminal_selection_select_all),
            onClick = onSelectAll,
            minWidth = 0.dp,
            minHeight = 36.dp,
            insideMargin = margin,
        )
        TextButton(
            text = stringResource(R.string.action_cancel),
            onClick = onCancel,
            minWidth = 0.dp,
            minHeight = 36.dp,
            insideMargin = margin,
        )
    }
}
