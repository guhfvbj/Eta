# Eta fork hooks

The fork starts from Eta v4.0.1 (`437ffbd0c`, Room schema v37, Miuix `0.9.5-rc06`).
The previous verified v4.0.0 baseline was `26e98351c` (Room v31/v32); the archived
v3.4.5 reference is `backup/fork-v345-20261124` (`e3fe5698b`). The phase sections
describe the upstream files to check after a rebase. Paths in the hook tables are
relative to `app/src/main/kotlin/io/github/mangi/eta/` unless shown in full.

> **Removed scope:** Old Phase 6 (Personal Assistant / Proactive goals & runs /
> 4-file state / approval gate) has been **permanently removed** from this fork.
> Its legacy Room tables (`proactive_runs`, `proactive_goals`), conversation rows
> (`id = 'personal-assistant'` or `kind = 'personal_assistant'`), and legacy
> columns (`kind`, `origin`, `origin_label`, `proactive_meta_json`) are cleaned up
> automatically during the dual-track v37 upgrade in `ForkSchemaMigration.kt`.

## Phase 1 · OpenViking 0.5.4, Room v37 dual-track migration, console/GitHub hooks and Windows test gate

### Fork-owned code

- `agent/memory/openviking/` owns the API client, opening directory and persona
  files, recall and URI limits, context epochs, capture provenance, encrypted
  outbox, and sync job. `OpenVikingMemoryRun` adapts a main run to these services.
  `OpenVikingPrompt` builds the system-prompt suffix.
- `agent/model/AgentRequestContext.kt` is the provider-loop seam (typed
  `MutableList<AgentMessage>`). `agent/model/catalog/AgentOpenVikingToolCatalog.kt`
  declares the eight tools. `agent/runtime/AgentRuntimeMemoryLifecycle.kt` observes
  committed compactions.
- `data/db/ForkSchemaMigration.kt` owns the Room v37 dual-track schema upgrade
  covering both official v30..v36 → v37 and legacy-fork v31/v32 → v37 (reconciling
  `sources_json`, `projects`/`project_id`, OpenViking tables, `runtime_state_json`,
  built-in DeepSeek window calibration, and permanent cleanup of removed Phase 6
  tables/columns/rows inside Room's upgrade transaction).
- `data/db/OpenViking{Dao,Entities,Schema}.kt`,
  `data/model/OpenVikingSettings.kt` and `data/repository/OpenViking*.kt` own
  persistence, settings, Android Keystore and backup policy. The schema and policy
  have no dependency on the agent or UI layers.
- `ui/screens/memory/OpenVikingSettingsScreen.kt`,
  `ui/state/OpenVikingSettingsStore.kt` and `ui/model/OpenVikingSettingsUiState.kt`
  own the Miuix page, off-main I/O and lifecycle-collected state.
- `ui/screens/terminal/{ConsoleFollowBottom,ConsoleGridGestures,ConsoleSelection}.kt`
  own terminal console bottom-follow stabilization, alt-screen touch scrolling, and
  long-press grid selection/copy (`305872033`).
- `data/repository/GitHubCopilotMcpCredentials.kt` extracts enabled GitHub Copilot
  MCP Bearer credentials for reuse by built-in GitHub skill tools (`f651b9a82`).

### Upstream hook points

| Files | Hook to verify after rebasing |
| --- | --- |
| `app/build.gradle.kts` | Set test heap to 1 GiB. Exclude `PosixIntegrationTest` only with `-Peta.excludePosixTests=true` for the Windows POSIX test gate. |
| `app/src/main/AndroidManifest.xml`, `AppContainer.kt` | Register the permission-protected sync job service with `BIND_JOB_SERVICE` and launch the settings observer on the main-process warmup scope. |
| `data/db/EtaDatabase.kt`, `data/db/ForkSchemaMigration.kt` | Keep Room at version 37, register six OpenViking tables and `openVikingDao()`, route `MIGRATION_30_31` (`ensureSources`), `MIGRATION_31_32` (`ensureProjects`), and `MIGRATION_36_37` (`ForkSchemaMigration.migrate`) so both official v30..v36 and old-fork v31/v32 upgrades converge cleanly to v37 while calibrating the three built-in DeepSeek windows and purging obsolete Phase 6 schema artifacts. |
| `data/db/ConversationDao.kt`, `data/db/ConversationEntities.kt` | Carry `runtime_state_json` through the chunked checkpoint paths. |
| `data/provider/OfficialModelCatalog.kt` | Use 131,072 tokens for the calibrated DeepSeek models, including the Bailian preset. |
| `data/datastore/SettingsDataStore.kt` | Read and publish OpenViking settings. Credentials remain in the dedicated encrypted store. |
| `data/repository/AgentMemoryRepository.kt` | Resolve local memory availability and preserve legacy `.bak` recovery. Use NIO replacement on Windows and Android. |
| `data/repository/backup/EtaBackupRepository.kt`, `ui/state/AgentAppState.kt`, `ui/screens/backup/DataBackupScreen.kt` | Keep OpenViking credentials and operational state outside export. Disable sync and cancel the job before restore, then clear operational rows within the transaction after checking the lease. |
| `agent/runtime/AgentRuntimeRunExecutor.kt` | Create the per-run memory adapter, connect tools and provider hooks, pass GitHub Copilot MCP token lookup into `PublicGitHubSkillSource`, and finish capture only after a committed successful run. Keep roleplay and scheduled runs outside OpenViking. |
| `agent/skill/PublicGitHubSkillSource.kt`, `data/repository/McpServerRepository.kt` | Reuse the GitHub Copilot MCP Bearer token (`f651b9a82`) for built-in GitHub skill inspection/install without leaking credentials into logs or traces. |
| `agent/terminal/{TerminalKeyEncoder,TerminalScreenBuffer}.kt`, `ui/screens/terminal/{ConsoleGridLine,ConsoleScreen}.kt`, `ui/state/ConsoleStore.kt` | Preserve stabilized bottom-follow, alt-screen touch scroll, and long-press copy selection (`305872033`). |
| `agent/model/provider/AgentModelClient.kt`, `agent/model/catalog/AgentToolCatalog.kt`, `agent/model/AgentPromptBuilder.kt` | Select the allowed tools, suppress local memory when OpenViking is active, and attach the opening prompt suffix, including any pinned persona files. |
| `agent/model/AgentLoop.kt`, `agent/runtime/ipc/AgentRuntimeWire.kt` | Project remote context before provider calls and forward original text from consumed user steering with its stable message ID. |
| `agent/model/AssistantScreenContextProjection.kt`, `agent/model/AgentMessage.kt`, `agent/model/provider/openai/OpenAiRequestMessages.kt` | Keep `openVikingContext` on typed `AgentMessage.User`, project remote memory only onto the wire, and keep local epoch/metadata out of provider requests. |
| `agent/model/AgentContextCompactor.kt`, `agent/model/AgentContextSession.kt`, `agent/model/AgentConversationCodec.kt`, `agent/runtime/AgentContinuationBuilder.kt` | Preserve the committed compaction epoch across snapshots and continuations. Strip remote sidecars from summary inputs and retain their budget information for surviving turns. |
| `agent/tool/AgentLocalTools.kt`, `agent/tool/AgentToolRequirements.kt`, `agent/subagent/SubagentExecutor.kt`, `agent/subagent/SubagentProfile.kt` | Dispatch gated OpenViking tools (`openVikingAllowed` + `memoryWritable`), prevent writes from subagents, and leave allowed OpenViking reads subject to profile permissions. |
| `agent/model/format/AgentPersonalResultFormatter.kt`, `agent/model/format/AgentTraceFormatter.kt`, `agent/overlay/AgentOverlayText.kt`, `ui/components/ToolIcons.kt`, `ui/state/AgentToolsCatalogUi.kt` | Render localized labels, tool summaries and icons without exposing raw remote content in traces. |
| `ui/navigation/AppRoute.kt`, `ui/app/AgentAppRoot.kt`, `ui/app/AgentAppShell.kt`, `ui/model/AgentUiActions.kt`, `ui/model/AgentMemoryUiState.kt`, `ui/state/AgentMemoryStore.kt`, `ui/screens/memory/AgentMemoryScreen.kt` | Register the route and expose it only from the Memory settings card. Observe readiness and queue status on the Memory page. |
| `ui/screens/terminal/WorkspaceScreen.kt`, `agent/runtime/ipc/AgentRuntimeConnection.kt` | Treat absent external-storage volumes as access unavailable. Handle nullable framework callback names and tear down a null binder. |
| `app/src/main/res/values*/strings.xml` | Keep English, Simplified Chinese and Traditional Chinese OpenViking and console strings in sync. |

### Rebase checks

- Keep the upstream app ID, version, Miuix `0.9.5-rc06` APIs, Projects/workspace
  integration, and scheduled-task code. OpenViking must stay under Memory, with no
  top-level Settings entry.
- Verify both migration tracks in `EtaDatabaseMigrationTest`: official v30..v36 → v37
  and legacy-fork v31/v32 (with Phase 6 tables/columns) → v37, ensuring large chunked
  rows stay in SQLite without CursorWindow failures.
- Keep the Windows POSIX test gate annotations (`@Category(PosixIntegrationTest::class)`)
  for terminal, descriptor, and POSIX-path attachment tests. Review migration,
  console, GitHub Copilot MCP token reuse, tool permissions, backup hygiene, locale,
  routing, and OpenViking unit tests after rebasing.

### Upstream test files

Paths below are relative to `app/src/test/kotlin/io/github/mangi/eta/`.
New test code is under `agent/memory/openviking/`, `agent/model/catalog/`,
`data/model/`, `data/repository/`, `ui/screens/terminal/`, and `testing/TestCategories.kt`.

- `agent/device/` · `AgentFileReferenceGatewayTest.kt`
- `agent/media/` · `AgentImageCodecTest.kt`
- `agent/runtime/` · `AgentHistoryRetentionTest.kt`
- `agent/skill/` · `PublicGitHubSkillSourceTest.kt`
- `agent/terminal/` · `BackgroundTerminalJobsTest.kt`, `DetachedTaskSupervisorTest.kt`, `OneShotShellTest.kt`, `RootShellTerminalControllerCancellationTest.kt`, `RootShellTerminalControllerTest.kt`, `RootlessTerminalAccessTest.kt`, `ShellProcessSupervisorTest.kt`, `TerminalKeyEncoderTest.kt`, `TerminalPrivateStorageTest.kt`, `TerminalScreenBufferTest.kt`, `UserTerminalControllerTest.kt`
- `agent/terminal/files/` · `AgentFileOperationsTest.kt`, `FileToolIntegrationTest.kt`, `ShellFileToolBackendTest.kt`
- `agent/terminal/linux/` · `AlpineEnvironmentInstallerTest.kt`, `DebianAptRecoveryTest.kt`, `DebianEnvironmentInstallerTest.kt`, `ProotCommandBuilderTest.kt`
- `agent/tool/` · `AgentLocalToolsPermissionTest.kt`, `AgentToolRequirementsTest.kt`
- `agent/tool/personal/` · `AgentColorOsMemoryToolsTest.kt`
- `data/db/` · `EtaDatabaseMigrationTest.kt`
- `data/provider/` · `OfficialModelCatalogTest.kt`
- `data/repository/` · `AgentMemoryStoreTest.kt`, `GitHubCopilotMcpCredentialsTest.kt`
- `ui/app/` · `AppThemeAndScreensTest.kt`, `LocaleResourcesTest.kt`
- `ui/navigation/` · `AppRouteSerializationTest.kt`
- `ui/screens/terminal/` · `ConsoleFollowBottomTest.kt`
- `ui/state/` · `ToolCatalogUiTest.kt`

## Phase 2 · Compaction, frozen prefix cache and tool runtime

Adapted to v4.0.1's strongly typed `AgentMessage` / `AgentToolDefinition` /
`ProviderReplayState` pipeline, official 8x model auto-retry with manual retry
(`54378acdb`), compaction summary `GlassBottomSheet` (`8e59bee1a`), and isomorphic
subagent runtime.

### Fork-owned code

- `data/repository/AgentFeaturePreferences.kt` stores the optional compaction
  provider/model reference in private fork preferences (default follows the
  conversation model). `agent/runtime/ConversationRuntimeConfigResolver.kt` resolves
  the reference, conversation model, reasoning effort (aligned with v4.0.1
  `reasoningCapabilities`), and runtime permissions.
- `agent/model/AgentTokenEstimator.kt`, `AgentToolOutputFolder.kt`,
  `AgentReadRepeatGuard.kt` and `AgentUserWireReplay.kt` own typed token budgets,
  pressure folding, repeated-read detection, and bounded in-memory attachment replay.
- `agent/model/provider/ModelFeatureCompletion.kt` and `ModelFeatureJson.kt` own
  bounded tool-free auxiliary completion and response parsing.
- `agent/runtime/AgentConversationRuntimeState.kt` owns provider frozen-prefix state,
  token baseline, and resumable subagent state. `AgentRunToolActivityState.kt` tracks
  unfinished calls for the checkpoint recorder.
- `agent/terminal/TerminalCommandDiagnostics.kt` classifies command exit and
  timeout results and adds localized recovery guidance.
- `ui/screens/settings/CompactionModelSettingsScreen.kt` uses the Miuix `0.9.5-rc06`
  model picker and scaffold with lifecycle-aware state and off-main preference I/O.

### Upstream hook points

| Files | Hook to verify after rebasing |
| --- | --- |
| `data/repository/ProviderRepository.kt` | Resolve only enabled text models for custom compaction summaries. |
| `agent/runtime/AgentRuntimePolicy.kt`, `ui/state/AgentAppState.kt` | Share model and permission resolution without losing v4.0.1 `reasoningCapabilities` normalization, roleplay setup, or manual retry (`54378acdb`). Clear warm replay on conversation deletion. |
| `agent/model/AgentContextCompactor.kt`, `AgentContextSession.kt`, `AgentContextSnapshot.kt`, `AgentContextSummarizer.kt`, `AgentPromptBuilder.kt` | Resolve custom compaction models only when a prefix can be summarized. Preserve trigger budgets, closed tool exchanges, OpenViking epochs, and official `CompactionOutcome` summary metadata surfaced in `ContextCompactionSheet.kt` (`8e59bee1a`). Record calibrated baseline and apply cooldown after repeated no-progress attempts. |
| `agent/model/AgentLoop.kt`, `AgentMessage.kt`, `AgentConversationCodec.kt`, `AssistantScreenContextProjection.kt`, `SignedToolContext.kt` | Keep typed `AgentMessage` content stable across retries, fold older tool bodies under pressure, and advise on repeated reads. Preserve signed `ProviderReplayState` tool exchanges, steering, generated image observations, and image-free durable screenshot history. |
| `agent/model/provider/AgentModelClient.kt`, `AgentModelFailure.kt`, `AgentModelRetry.kt`, `AgentProvider.kt` | Restore the frozen prefix by model/configuration/compaction epoch, scope wire replay to that epoch, advance on committed compaction, and preserve official 8x retry behavior (`54378acdb`). Keep pinned OpenViking data in its encrypted cache. |
| `agent/model/provider/anthropic/AnthropicMessagesProvider.kt`, `provider/openai/{OpenAiChatCompletionsProvider,OpenAiResponsesProvider}.kt`, `provider/gemini/{GeminiInteractionsProvider,GeminiGenerateContentProvider,VertexGenerateContentProvider}.kt` | Apply `outputLimit` clamping and context-overflow handling across all 6 v4.0.1 provider adapters with their typed `ProviderReplayState`. |
| `agent/memory/openviking/OpenVikingContextProjection.kt`, `agent/runtime/AgentRuntimeRunExecutor.kt`, `agent/runtime/archive/AgentRunCheckpointRecorder.kt` | Carry `AgentMessage.User.openVikingContext` through compaction candidate projection. Checkpoint per-conversation state from the worker and finalize interrupted tool entries without altering run routing. |
| `data/repository/ConversationBranchBoundary.kt`, `ConversationBranchRepository.kt`, `ui/state/{AgentConversationPersistence,AgentConversationRevisionReducer,AgentConversationStore}.kt`, `data/repository/backup/EtaBackupRepository.kt` | Keep valid summary prefixes on retry and branch. Inherit only a matching token baseline through the branch callback. Keep local runtime metadata out of backups. |
| `agent/terminal/files/{AgentFileOperations,FileToolBackend,FileToolDispatcher,FileToolSearch,FileToolTextReader,LocalFileToolBackend,ShellFileToolBackend}.kt`, `agent/model/catalog/AgentFileToolCatalog.kt` | Share the 50 KiB read and scan limit, preserve complete UTF-8 byte cursor advancement, and splice exact edits without re-encoding adjacent bytes. |
| `agent/accessibility/AccessibilityProtectionClient.kt`, `agent/terminal/{RootShellTerminalController,ShellProcessSupervisor}.kt`, `agent/tool/{AgentLocalTools,AgentToolCapabilities,AgentToolRequirements}.kt` | Keep capability probes short-lived, report terminal failures with actionable diagnostics, and retain official privilege gates. |
| `agent/terminal/TerminalPrivateStorage.kt`, `agent/terminal/linux/ProotCommandBuilder.kt`, `agent/terminal/RootShellTerminalController.kt` | Normalize host separators for PRoot detection and canonical storage-grant checks. Accept host-absolute working directories for ordinary Android user file operations. |
| `agent/browser/{AgentBrowserSession,BrowserDomScripts}.kt`, `agent/model/catalog/{AgentBrowserToolCatalog,AgentWebToolCatalog}.kt`, `agent/web/AgentWebTools.kt` | Require visible and hittable click targets and keep scrolling and web data handling bounded. |
| `agent/subagent/{AgentSubagentToolCatalog,SubagentActivitySnapshot,SubagentExecutor,SubagentProfile,SubagentSessionStore}.kt` | Persist and resume isomorphic child tool sessions with safe wrap-up, IPC snapshot truncation, concurrent archive locking, and read-only enforcement. |
| `agent/tool/chat/{AgentImageTools,ChatImageSearchTools}.kt`, `agent/tool/device/AgentStructuredDeviceTools.kt`, `agent/tool/personal/{AgentColorOsMemoryTools,AgentPersonalContextTools,AgentPrivateDatabaseTools}.kt` | Keep live tool results stable in transcripts (v4.0.1 removed local transcript tool redaction in `ee1cffec4`). |
| `ui/navigation/AppRoute.kt`, `ui/app/{AgentAppRoot,AgentAppShell}.kt`, `ui/screens/settings/SettingsScreen.kt` | Register the Compaction Model page and its native row beside Automatic Compaction. |
| `app/src/main/res/values*/strings.xml` | Keep three-locale settings, compaction, and terminal diagnostics in sync. |

### Rebase checks

- Reuse the chunked `runtime_state_json` column in Room v37. The branch repository
  accepts an inheritance callback so it adds no dependency on agent-side estimation
  or runtime serialization.
- Verify custom compaction, summary validity and anti-spin, token budgeting,
  frozen prefix, repeat and parallel reads, pressure folding, and signed replay locks
  (`AnthropicSignedTurn`, `GeminiInteractions`, `GeminiGenerateContent`,
  `VertexGenerateContent`) together.
- Verify official 8x model retry, compaction summary sheet (`ContextCompactionSheet`),
  file cursor splits and raw-byte edits, browser interaction guards, terminal
  diagnostics, isomorphic subagent resume, checkpoint and branch persistence, and
  native settings navigation on the Windows build.

### Updated upstream tests

Paths below are relative to `app/src/test/kotlin/io/github/mangi/eta/`.

- `agent/browser/` · `BrowserDomScriptsTest.kt`
- `agent/model/` · `AgentContextCompactionTest.kt`, `AgentContextCompactorBudgetTest.kt`, `AgentContextRecoveryTest.kt`, `AgentConversationCodecTest.kt`, `AgentFrozenPrefixTest.kt`, `AgentModelClientLoopTest.kt`, `AgentParallelFileReadTest.kt`, `AgentRoleplayRuntimeTest.kt`, `AgentTokenEstimatorTest.kt`, `AgentToolOutputFolderTest.kt`
- `agent/model/catalog/` · `AgentOpenVikingToolCatalogTest.kt`
- `agent/model/provider/` · `AnthropicMessagesProviderTest.kt`
- `agent/model/provider/gemini/` · `GeminiInteractionsTest.kt`, `GeminiRuntimeIntegrationTest.kt`
- `agent/subagent/` · `SubagentTest.kt`
- `agent/terminal/` · `RootlessTerminalAccessTest.kt`, `TerminalPrivateStorageTest.kt`
- `agent/terminal/files/` · `AgentFileOperationsTest.kt`, `FileToolSearchTest.kt`
- `agent/web/` · `AgentWebToolsTest.kt`
- `data/repository/` · `ConversationBranchBoundaryTest.kt`
- `ui/app/` · `AppThemeAndScreensTest.kt`, `LocaleResourcesTest.kt`
- `ui/navigation/` · `AppRouteSerializationTest.kt`
- `ui/state/` · `AgentConversationBranchPersistenceTest.kt`, `AgentConversationPersistenceTest.kt`, `AgentConversationRevisionReducerTest.kt`, `AgentConversationStoreTest.kt`

## Phase 3 · Terminal background jobs, wakeup and work-process folding

### Fork-owned code

- `agent/terminal/JobOutputRing.kt` keeps a bounded UTF-8 tail while preserving
  output offsets. `JobCompletionSink.kt` carries delivery outcomes and fallback
  reasons from the runtime to the terminal host.
- `agent/runtime/AgentContinuationBaseStore.kt` dual-reads Gzip and legacy JSON.
  It saves at most 4 MiB compressed and reads at most 32 MiB decoded. Snapshot
  slices are deduplicated and oversized tool bodies are trimmed in the stored
  copy. Pending invalidation is checked by identity so a queued removal cannot
  delete a newer save. Wake admission uses a separate in-memory fence.
- `agent/runtime/AgentJobNotice.kt`, `AgentJobWakeCoordinator.kt` and
  `AgentJobWakePolicy.kt` build bounded notices, validate the latest human turn
  and retry transient failures after 1, 3 and 5 seconds. Each job consumes at
  most one slot in the eight-wake budget. A human turn or accepted Steer resets
  the counter.
- `ui/state/AgentToolActivityTermination.kt` closes projected tool states during
  interrupted result recovery.
- `ui/components/chat/{AgentWorkProcess,AgentWorkSteps,BackgroundJobNoticeParser,BackgroundJobNoticeRow}.kt`
  own work-process folding and native Miuix background job notice rendering
  (harmonized with v4.0.1's `FileActivityCard` / `FileActivityPresentation` timeline
  visualizations in `8cafbfba1`).

### Upstream hook points

| Files | Hook to verify after rebasing |
| --- | --- |
| `AppContainer.kt` | Install the completion sink before resuming job monitoring. Pass the host output lookup and recheck delivery eligibility during retries. |
| `agent/terminal/{BackgroundTerminalJobs,BackgroundCommandNotification,DetachedTask,DetachedTaskSupervisor}.kt` | Own the timeout monitor, spill file, delivery state and foreground lease. Deliver from a separate worker, keep the lease through handoff, preserve v4.0.1's task-summary notification tap-to-terminal behavior (`0e8657e69`), and show the full fallback reason in an expanded notification. |
| `agent/terminal/{RootShellTerminalController,ShellProcessSupervisor,SessionStatusProtocol,TerminalExecutionContext,TerminalRuntime}.kt`, `agent/model/catalog/AgentTerminalToolCatalog.kt`, `agent/tool/AgentLocalTools.kt` | Attach the source conversation to a background job, promote opted-in timeouts, retain output offsets, propagate Root loss, and default explicit background starts to 30 minutes (0 remains unlimited). |
| `agent/runtime/{AgentRuntimeService,AgentRuntimeRunExecutor,AgentContinuationBuilder,AgentConversationRuntimeState,ConversationRuntimeConfigResolver,AgentRuntimePolicy}.kt` | Save completed continuations against the latest human message. Resolve current model and permissions off Main, then fence and admit a prepared wake on Main. Lease ownership transfers only upon acceptance. |
| `agent/runtime/{AgentRuntimeSession,AgentRunController,RuntimeRunRegistry}.kt`, `agent/runtime/ipc/{AgentEvent,AgentRuntimeWire,AgentUiHandoffPayload}.kt` | Preserve supplement index and source during live delivery, steering and replay. Legacy messages default to human supplements. |
| `agent/runtime/ipc/AgentRuntimeConnection.kt`, `ui/state/AgentAppState.kt` | Scope each bind and its callbacks to the application context and current main looper. Retire timed-out waits and abandoned binds, keep recovery IPC interruptible, and acknowledge only results with a runtime ID. |
| `agent/runtime/archive/AgentRunCheckpointStore.kt`, `data/db/{ConversationDao,RuntimeRunDao}.kt` | Checkpoint accepted job supplements on the delivery worker. Query the latest human message separately from job notices. |
| `agent/model/{AgentLoop,AgentMessage,AgentContextSession,AgentContextCompactor,AgentConversationCodec,AgentPromptBuilder}.kt`, `agent/model/provider/AgentModelClient.kt`, `agent/model/provider/openai/OpenAiRequestMessages.kt` | Represent notices via `AgentUserTurnOrigin.JOB_NOTICE` (`role = "job_notice"` in durable history) and project onto the provider wire as user-role payloads without internal metadata. Keep notices out of human turn counters. |
| `agent/memory/openviking/{OpenVikingMemoryRun,OpenVikingRuntimeContext,OpenVikingContextProjection}.kt` | Keep initial and live `JOB_NOTICE` turns out of human-input recall, capture, and remote memory attachment while leaving normal turns eligible. |
| `ui/state/{AgentAppState,AgentConversationStore,AgentConversationRevisionReducer,AgentPendingResultRecovery,AgentRunMessageProjector,AgentRuntimeHistoryReducer}.kt`, `ui/model/AgentChatUiState.kt` | Fence continuation invalidation before saving or deleting human history, observe runtime publications, and persist and recover job notices without changing title generation or human branching semantics. |
| `ui/components/chat/{AgentChatBody,ChatMessageItem,AgentWorkProcess,AgentWorkSteps,BackgroundJobNoticeRow}.kt`, `ui/screens/terminal/DaemonTasksDialog.kt`, `ui/state/UserTerminalStore.kt` | Render folded work-process groups and background notices as native Miuix blocks and display terminal Root loss. Load task logs from an effect scoped to the expanded row. |
| `app/src/main/res/values*/strings.xml` | Match wake rejection reasons, work-process folding labels, background notices, and terminal status strings across English, Simplified Chinese, and Traditional Chinese. |

### Rebase checks

- Retain the existing execution service lease, same-UID runtime boundary, official
  scheduling and keep-screen-on logic. A completion may inject into an active
  turn or start a prepared continuation. Quiet jobs and permanent rejections
  take the notification path.
- Verify large and legacy continuation files, the invalidate/save race, retries
  against a replacement base, the single-slot budget, spill cursors, independent
  timeout monitoring, and work-process step grouping. Use the Windows POSIX
  selection for tests that require real shell or filesystem semantics.
- Run `AgentRuntimeConnectionTest` and `AgentJobWakePolicyPersistenceTest` with
  conversation loading, title, and session suites.

### Updated upstream tests

Paths below are relative to `app/src/test/kotlin/io/github/mangi/eta/`.

- `agent/model/` · `AgentContextRecoveryTest.kt`
- `agent/model/catalog/` · `AgentToolCatalogTest.kt`
- `agent/runtime/` · `AgentContinuationBuilderTest.kt`, `AgentJobWakePolicyPersistenceTest.kt`, `AgentRunControllerTest.kt`, `AgentRuntimeSessionTest.kt`, `RuntimeRunRegistryTest.kt`
- `agent/runtime/ipc/` · `AgentRuntimeWireTest.kt`
- `agent/terminal/` · `BackgroundCommandNotificationTest.kt`, `BackgroundTerminalJobsTest.kt`, `DetachedTaskSupervisorTest.kt`, `RootShellTerminalControllerCancellationTest.kt`, `RootShellTerminalControllerTest.kt`, `TerminalExecutionContextTest.kt`
- `agent/terminal/linux/` · `ProotCommandBuilderTest.kt`
- `ui/state/` · `AgentAppStateConversationLoadingTest.kt`, `AgentConversationRevisionReducerTest.kt`, `AgentPendingResultRecoveryTest.kt`, `AgentRunMessageProjectorTest.kt`

## Phase 4 · Progressive tool loading, MCP on-demand and self-authoring recipes

Mapped to v4.0.1's 10 consolidated domain tools (`402471101`: `device_info`,
`device_control`, `calendar`, `alarm`, `note`, `personal_search`,
`personal_activity`, `read_credentials`, plus `read_personal_item` and
`summarize_bills`) while coexisting cleanly with the official local Eta MCP Server
(`agent/mcp/server/`).

### Fork-owned code

- `agent/model/AgentProgressiveTools.kt` projects a frozen typed
  `List<AgentToolDefinition>` catalog and dispatches group discovery
  (`tools_use_group`), search (`tools_search`), and wrapped calls (`tool_call`).
  `agent/model/catalog/{AgentToolDirectory,AgentToolGroupCatalog,AgentToolGroups,AgentToolSearch,AgentRecipeToolCatalog}.kt`
  build and describe the per-run directory, readable MCP/recipe group slugs, and
  deferred tool manuals (`gui_screen`, `terminal`, `terminal_env`, `web`).
- `agent/tool/{AgentToolNaming,AgentSelfAuthorTools,AgentToolRecipeExecutor}.kt`
  handle readable tool labels and recipe execution.
  `data/model/{AgentToolRecipe,ToolRecipeShare}.kt` and
  `data/repository/AgentToolRecipeRepository.kt` own validation, storage, and
  encoding in the existing app files directory.
- `ui/state/LocalAgentPreferenceState.kt` observes local tool settings off Main.
  `ui/screens/tools/{ToolRecipesScreen,ToolRecipeEditScreen}.kt` use native
  Miuix `0.9.5-rc06` lazy pages and load or serialize recipes off Main.

### Upstream hook points

| Files | Hook to verify after rebasing |
| --- | --- |
| `config/Prefs.kt` | Read MCP exposure, progressive loading mode, and recipe authoring preferences. Freeze built-in group selection until a new conversation or compaction. |
| `agent/model/catalog/AgentToolGroups.kt`, `agent/tool/AgentConsolidatedTools.kt` | Map v4.0.1's 10 consolidated domain tools to `calendar` (`calendar`), `device` (`device_control`, `alarm`), `personal` (`note`, `personal_search`, `personal_activity`, remaining `PersonalSearchTools` such as `read_personal_item`/`summarize_bills`), and `device_state` (`device_info`, `read_credentials`), while keeping `groupOfTool()` compatible with legacy member names via `AgentConsolidatedTools.parentOf()`. |
| `agent/mcp/{McpRunContext,McpServerManager}.kt`, `data/repository/McpServerRepository.kt` | Build the full enabled MCP client snapshot and derive readable per-server groups (`mcp:<slug>`) and legacy server-ID aliases. Use cached discovery for the current run, persist refresh results alongside concurrent user selection changes, and keep client MCP on-demand independent of the official local Eta MCP Server (`agent/mcp/server/`). |
| `agent/runtime/{AgentRuntimeRunExecutor,AgentConversationRuntimeState}.kt`, `agent/model/provider/AgentModelClient.kt`, `agent/model/AgentPromptBuilder.kt` | Hand the run snapshot, loading mode, and deferred manuals to the model. Freeze the deferred index and provider declarations with the request prefix. Gate recipes via `scheduledRunContext?.capabilities?.recipeTools != false && roleplayContext == null && Prefs.isEnabled(Prefs.Keys.AGENT_SELF_AUTHOR_TOOLS)`. |
| `agent/model/{AgentLoop,AgentContextSession,AgentContextCompactor,AgentToolOutputFolder}.kt` | Track the effective tool for tracing, parallel reads, and repeat-read handling. Preserve opened groups through compaction markers and folded discovery output. |
| `agent/subagent/{SubagentExecutor,SubagentSessionStore}.kt` | Project the same MCP snapshot through the subagent profile and retain the child frozen prefix on resume. |
| `agent/tool/{AgentLocalTools,AgentToolRequirements}.kt` | Expose recipe schemas and gate authoring and each recipe step using the existing tool, capability, and Root checks. |
| `agent/{overlay/AgentOverlayText,model/format/AgentTraceFormatter}.kt`, `ui/components/ToolIcons.kt`, `ui/state/AgentToolsCatalogUi.kt` | Show labels, icons, traces, and capability metadata for discovery and recipe actions. |
| `ui/screens/settings/SettingsScreen.kt`, `ui/screens/mcp/McpServersScreen.kt`, `ui/screens/tools/AgentToolsScreen.kt` | Present loading mode and recipe controls in Settings → Tools. Place the MCP exposure switch in MCP Servers alongside the official local Eta MCP Server entry and observe tool enablement off Main. |
| `ui/navigation/AppRoute.kt`, `ui/app/{AgentAppRoot,AgentAppShell}.kt` | Register recipe list and edit destinations and their titles. |
| `data/repository/backup/EtaBackupRepository.kt` | Stream recipe entries in the optional backup field. Validate before restore and retain local recipes when an older backup omits the field. |
| `app/src/main/res/values*/strings.xml` | Match tool-loading, deferred-manual, and recipe text across English, Simplified Chinese, and Traditional Chinese. |

### Rebase checks

- Verify `AgentToolGroupsTest.everyEtaSchemaHasExactlyOneGroup` after any upstream
  tool catalog additions/consolidations, ensuring zero ungrouped schemas and zero
  orphan group entries.
- Verify the 2,048-tool and 64-page MCP discovery limits, truncated catalog notice,
  readable MCP tool names (`mcp__<server>__<tool>`), group lookup by readable slug
  and legacy server ID, and coexistence with the official local Eta MCP Server.
- Verify that `scheduled_tasks` belongs to `extensions`, `scheduled_task_update_memo`
  and `scheduled_task_report` belong to `basic` (direct), and `generate_image`
  retains native declaration. Verify deferred manuals (`gui_screen`, `terminal`,
  `terminal_env`, `web`) omit their system segments until discovered and reflect
  refreshed Root state.
- Run `AgentToolGroupsTest`, `AgentToolProgressiveTest`, `ToolLoadingPreferencesTest`,
  MCP snapshot, frozen prefix, recipe, backup, navigation, screen, and locale suites.

## Phase 5 · Pure Miuix 0.9.5-rc06 PromptStudio

Aligned with v4.0.1's refactored `AgentPromptBuilder` and device profile (`ee1cffec4`),
Miuix `0.9.5-rc06` (`0eff710b9`), typed `AgentMessage.System` segment metadata, and
all 6 provider entry points.

### Fork-owned code

- `agent/prompt/` owns the segment IDs (`SystemPromptSegment`), editable profile and
  five-entry history (`PromptCustomization`), preset import and export
  (`PromptPresetCodec`, `PromptPresetRepository`), conflict analysis, opt-in provider
  request snapshots (`AgentRequestSnapshot`), snapshot diffs, and read-only integrity
  guard (`PromptIntegrityGuard`). Bundled presets live in
  `app/src/main/assets/prompt_presets/`.
- `data/repository/PromptCustomizationRepository.kt` owns the serialized profile
  in private agent preferences. `PromptCustomizationStore` and `EtaBackupRepository`
  use the same storage and update signal.
- `ui/screens/prompts/` owns the overview, editor (including preset editing),
  versions, presets, snapshots and snapshot details, effective prompt and its
  inspector, and integrity page. All screens use pure Miuix `0.9.5-rc06` scaffolds,
  `rememberLayerBackdrop`, keyed rows, lifecycle-aware loading, and debounced editor
  analysis.

### Upstream hook points

| Files | Hook to verify after rebasing |
| --- | --- |
| `AppContainer.kt` | Initialize local snapshot storage on the background warmup scope. |
| `agent/model/AgentPromptBuilder.kt`, `agent/model/AgentMessage.kt`, `agent/memory/openviking/OpenVikingPrompt.kt` | Expose v4.0.1 default segments (including `deviceProfile` and `model_identity`) on typed `AgentMessage.System(segment, overridden)` and apply enabled overrides at assembly time. Keep roleplay projection, preserve the disabled profile's provider message grouping, and attach the OpenViking suffix separately. |
| `agent/runtime/{AgentRuntimeRunExecutor,AgentConversationRuntimeState}.kt`, `agent/model/provider/AgentModelClient.kt` | Load one profile per run, include its active revision in frozen-prefix identity, and preserve local segment metadata in checkpoint state. Older checkpoints decode without segment metadata. OpenViking persona files stay outside the frozen local prefix. |
| `agent/roleplay/RoleplayRunContext.kt`, `agent/model/AgentLoop.kt`, `agent/model/provider/AgentProvider.kt` | Carry `AgentMessage.System` segment metadata and `omittedSystemSegments` through roleplay projection and into snapshot capture without serializing metadata onto any provider wire. |
| `agent/model/provider/anthropic/AnthropicMessagesProvider.kt`, `agent/model/provider/openai/{OpenAiChatCompletionsProvider,OpenAiResponsesProvider}.kt`, `agent/model/provider/gemini/{GeminiInteractionsProvider,GeminiGenerateContentProvider,VertexGenerateContentProvider}.kt` | Call `AgentRequestSnapshot.capture(request)` at all 6 supported provider entry points. Snapshots omit credentials and non-system message content. |
| `agent/skill/SkillRuntime.kt` | Build the preview skill index without writing management metadata. |
| `data/repository/backup/EtaBackupRepository.kt` | Stream the optional `promptCustomization` object in backup schema v4, including history. Validate during inspection and before import, preserve the local profile when absent, and restore the previous value if the database transaction fails. Saved preset collections, request snapshots, and integrity logs stay local. |
| `ui/screens/settings/SettingsScreen.kt`, `ui/navigation/AppRoute.kt`, `ui/app/{AgentAppRoot,AgentAppShell}.kt` | Expose the native Settings entry and register all ten destinations and pane titles. Route editor Back through the unsaved-changes dialog. |
| `ui/components/ScaffoldPage.kt` | Allow the editor's single-row bottom action bar to reserve space below its scrolling content. |
| `app/src/main/res/values*/strings.xml` | Keep PromptStudio labels, formatted statistics, and backup validation messages aligned in English, Simplified Chinese, and Traditional Chinese. |

### Rebase checks

- Keep the official application ID, release version, and Miuix `0.9.5-rc06` version.
  Keep OpenViking under Memory and the MCP exposure switch under MCP Servers.
- Verify a disabled profile, a blank segment override, full prompt mode, deferred
  manual overrides, roleplay projection, OpenViking persona refresh, and
  frozen-prefix restore.
- Verify all 6 provider entry points capture snapshots without leaking `apiKey`,
  non-system messages, or `AgentMessage.System` local metadata onto the wire.
- Cover all routes and screen titles, profile backup and older backup imports,
  preset round trips, request snapshot privacy, and diff classification in the
  Windows test gate.

### Tests

- `agent/prompt/` · `PromptConflictAnalyzerTest.kt`, `PromptCustomizationTest.kt`,
  `PromptPresetCodecTest.kt`, `PromptStudioIntegrationTest.kt`
- `agent/model/` · `AgentFrozenPrefixTest.kt`, `AgentPromptBuilderTest.kt`
- `data/repository/backup/` · `EtaBackupRepositoryTest.kt`
- `ui/app/` · `AppThemeAndScreensTest.kt`, `LocaleResourcesTest.kt`
- `ui/navigation/` · `AppRouteSerializationTest.kt`
