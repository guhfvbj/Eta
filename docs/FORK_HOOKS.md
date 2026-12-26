# Eta fork integration guide

The baseline is official `upstream/main` at `9ab14c1bd`, release `v4.0.3`
plus three post-release commits. The port comes from
`feat/fork-on-v4.0.2-043e9e9` at `29f32b376`. To reproduce the review,
compare each tip against `043e9e955` with `git diff --name-status` and
inspect `git log --oneline 043e9e955..9ab14c1bd`. There are 383 fork paths,
237 upstream paths across 29 commits and 59 shared paths. Upstream removed
`docs/AGENT_RUNTIME.md`. The runtime notes below cover the fork behavior.

Keep the upstream signing configuration and `version.properties` values
`versionName=4.0.3` and `versionCode=2026122601`. Release uses
`io.github.mangi.eta`. Debug adds `.debug` and has its own app data.
An in-place upgrade requires the same application ID and signing identity.

## Room v39 and the two v38 layouts

Both release lines used database versions 37 and 38. Room picks migrations
by version, so a fork v38 device skips the upstream step that introduced
Mind. Both `MIGRATION_37_38` and `MIGRATION_38_39` call the same idempotent
`reconcileMemorySchema` inside the upgrade transaction. The actual tables
and columns determine the work. Keep the production migration list and
callbacks on `EtaDatabase.openDatabase`. Unknown older or newer versions
must fail to open with the original file intact.

| Starting database | Path to v39 |
| --- | --- |
| Official v6, v30 and v37 | Run remaining migrations. Keep existing model overrides and add runtime state, OpenViking and Mind. |
| Official v4.0.3 v38 | Preserve all three Mind tables, including dispatches and suppression records. Add six OpenViking tables, their indices and checkpoint runtime state. |
| Fork v4.0.1 v37 | Keep OpenViking rows and model settings. Add missing output override, runtime state if absent, and Mind. |
| Fork v4.0.2 v38 | Preserve OpenViking rows, encrypted payloads, runtime state and output overrides. Create Mind tables, indices and the watermark trigger. |
| Legacy fork v4.0.0 v31 or v32 | Repair skipped sources and projects, drop obsolete Personal Assistant data, and preserve ordinary and OpenViking rows. |

- `ForkSchemaMigration.reconcile` checks `provider_models.max_output_tokens_override`
  (nullable INTEGER) and `conversation_context_checkpoints.runtime_state_json`
  (TEXT NOT NULL DEFAULT ''). The output guard also runs at 36 → 37.
  Preserve explicitly configured model limits. The DeepSeek calibration
  only targets matching built-in defaults on official and legacy layouts.
- `OpenVikingSchema.create` and `openVikingDao()` cover sessions, outbox,
  operations, injections, cache and sync state. `createMindSchema` and
  `mindDao()` cover `mind_ingest_watermarks`, `mind_suppression_tombstones`
  and `mind_proactive_dispatches`. Keep `createTextChunkCleanup`,
  `createSubagentCleanup` and `createMindCleanup` on creation and open.
  Deleting a conversation removes its watermark by conversation ID or
  `conv:<id>` source key.
- The former Phase 6 Personal Assistant stays removed. Only
  `ForkSchemaMigration` handles its old storage. Drop `proactive_runs`
  and `proactive_goals`. Rebuild only where obsolete columns require it,
  staging child rows before the parent to avoid cascading deletion. Copy
  by column name inside SQLite and restore indices and triggers after swaps.
  `ConversationDao.statsRowsPage` still projects `arguments_summary` as
  `compaction_payload` for notices.
- `EtaDatabaseMigrationTest` builds separate official and fork fixtures
  for both collisions. It checks Room validation, reopen, repeated guards,
  table replacement probes, model and message data, chunked checkpoints,
  encrypted payloads, Mind rows, cleanup and unmapped versions.

## Mind and OpenViking

The upstream Memory route opens Mind Studio. The single OpenViking entry
and sync status sit above the three tabs in structured mode. The scope
settings sheet retains the shared memory switch and explains when
OpenViking handles chat memory. Keep the
three editable volumes, briefs, history, proactive controls, notifications,
and multi-source settings. `AgentMemoryStore` publishes connection status
by copying the current state so unsaved drafts and callbacks survive.

In chat, an active OpenViking connection supplies recall and persona
and pauses automatic MEMORY.md injection and `memory_get` / `memory_write`.
Mind remains available through its own tools. `mind_read` is in the basic
group. `mind_update`, `mind_write_brief` and `mind_forget` belong to extensions
and are blocked for subagents and roleplay. Roleplay retains read-only Mind
access even when local memory is paused and cannot use OpenViking.
Exclude all four from hosted MCP.
Mind pulse runs retain upstream's isolated browser, action gate, approval
proposals, archive and tool filter. They use local memory without remote
capture, paired devices, recipes, external MCP or prompt overrides.
Restore fast-forwards Mind watermarks and clears remote sync data.

## Runtime and provider integration

- Keep upstream connection pooling, remote reasoning parsing and disconnect
  handling, DMP read-only SQLite fallback and non-ColorOS projection, and
  the scheduler's next-run advance when claiming a task at startup.
- Composer slash commands and mentions travel in the same UI handoff as
  message IDs and job origins. Clear one-turn directives on continuation.
  Deferred MCP hints name the run's actual group and use `tools_use_group`
  and `tool_call`. Direct and catalog hints retain the upstream behavior.
  Keep expanded references out of OpenViking recall queries and exclude
  replies derived from private references from automatic capture.

- Keep the upstream `AgentModelFailure` classifier and `AgentModelRetry`.
  A provider overflow can trigger one full compaction and replay per round,
  only with automatic compaction enabled and before output or a hosted tool
  starts. Pending signed tool exchanges block replay. Empty responses keep
  their own failure codes.
- Use upstream's safe split and bounded recent history. A completed request
  stays with its answer. Preserve the unresolved request and complete tool
  exchanges. Use the original prefix for summary cache hits and strip screen
  context and transient observations. Carry forward opened groups and keep
  remote recall out of the durable summary. The isolated fallback omits tools
  and bounds tool results. Transient summary failures get up to two retries.
  Only a committed summary advances the OpenViking epoch. Failed compactions
  keep prior context usage and surface the upstream reason in the chat UI.
- Upstream owns Responses slot finalization, whitespace-only thinking filters,
  Gemini Helium and Vertex model validation, Nano Banana 3 and 8K generation,
  and Doubao TTS 3.0. Keep the fork's opt-in request snapshots and effective
  output limits at the provider boundary.

- `AgentTokenEstimator`, `AgentContextSession` and `AgentContextCompactor` use
  the selected model's context window. Automatic pressure relief starts at
  80% and targets 60%. Manual compaction and overflow recovery require a
  smaller projected request that fits the window, even for short histories
  with a large fixed prefix. Lack of progress increases a turn-based cooldown.
  `AgentToolOutputFolder` bounds old tool output, `AgentReadRepeatGuard` detects
  repeated reads and `AgentUserWireReplay` preserves the user input on replay.
- `AgentConversationRuntimeState`, `AgentRunToolActivityState` and
  `AgentRunCheckpointRecorder` persist replay and tool state. `AgentModelClient`
  freezes the system prefix and published schemas. Model limits, custom bodies,
  prompt revision, pinned memory revision, the filtered skill catalog,
  capabilities and tool settings participate in cache validity. A memory edit
  from Mind Studio or a quarantined skill invalidates stale prompt text.
- `ConversationRuntimeConfigResolver` uses `RuntimeConfigRepository` and
  `AgentRuntimePolicy` for the selected model or default fallback, reasoning
  normalization, merged provider/model custom body and effective output override.
  Preserve `CustomBodyFilter`, upstream context clamping and auxiliary output
  limits in all provider adapters. Keep Chat Completions replay, Mistral
  compatibility, OpenAI union projection and Gemini steering isolation.
- `AgentLoop` keeps parallel read results ordered and publishes live step usage.
  `SessionStatsProjection` remains responsible for full-session totals independent
  of the loaded message page. Preserve streamed history, prepend and save ordering
  across `ConversationDao`, `AgentAppState`, `AgentConversationStore`,
  `AgentRunMessageProjector`, `AgentPendingResultRecovery` and `AgentChatBody`.
- File operations support 50 KiB read windows, independent parallel reads and
  raw-byte edits. `FileActivityPayload` handles Windows separators.
  `TerminalCommandDiagnostics` provides command feedback. Preserve upstream
  Linux bash selection, hardened mounts and 64-bit Kotlin staging space checks.
- `AgentRuntimeClient.RunOutcome.Detached` releases the observer without
  cancelling work or acknowledging a result. Only completed results with a
  runtime ID can be acknowledged. Preserve upstream descriptor transfer and
  explicit cancellation alongside the fork's job wake and reconnect logic.

## OpenViking 0.5.4 and device context

`agent/memory/openviking/`, `AgentRequestContext`, `AgentRuntimeMemoryLifecycle`
and `AgentOpenVikingToolCatalog` connect recall, capture and tools to a run.
`AgentMessage.User` carries the frozen memory context. Project it for provider
requests without exposing local bookkeeping. Advance the epoch at compaction.
`SubagentExecutor` and `SubagentToolGuard` restrict subagents to read operations.

Keep the `c78f1a84c` behavior. The manual review gate is gone. Preserve
sanitization, explicit store and forget permissions, encrypted payloads,
parallel opening reads, cached empty recalls, batched injection reads and
per-epoch persona reuse. Retry missing persona reads independently. Sync uses
ordered outbox delivery, a connection lease, retry backoff, separate commit
and task polling progress, and scheduling that respects metered-network policy.

`AppContainer`, `SettingsDataStore`, the OpenViking settings repository, store,
UI state and screen supply configuration and sync status. `OpenVikingBackupPolicy`
excludes connection settings, secrets and remote sync data from exports and
guards restore against a live sync lease. A normal Room upgrade preserves this data.

`DeviceLocationProvider`, `Gcj02`, `DeviceContextTool` and
`AgentContextAppToolCatalog` retain WGS-84 and add an offline GCJ-02 conversion
for mainland China including Hainan. The `gcj02` map argument uses longitude
then latitude. Keep the original coordinates outside the supported area.

## Tool loading, MCP and recipes

`AgentToolDirectory` builds the allowed run directory. `AgentProgressiveTools`,
`AgentToolGroups`, `AgentToolGroupCatalog` and `AgentToolSearch` implement
`tools_use_group`, optional `tools_search` and `tool_call`. Loading a group returns
its manual and enables forwarding while the published prefix stays stable.
The shared prompt sections cover Browser Use snapshots and short refs, viewport
switching, cached `fetch_url` pagination, screen observations and terminal limits.
Check selectors and live capabilities again when forwarding a call.

Upstream owns AppFunctions discovery, integer enabled-state parsing, native
and root execution, and the Apps and System card. `app_functions` belongs to
the progressive `device` group. Mention it in the index only when the filtered
directory contains it. Respect the projected list/execute actions when
forwarding. Read-only subagents can only list. The hosted MCP server excludes
this tool along with the private memory and recipe tools.

| Configuration | MCP exposure |
| --- | --- |
| Group or search mode with `AGENT_MCP_EXPOSURE_DEFERRED` enabled | Private directory with on-demand `mcp:<server>` groups, readable tool names and legacy aliases. Use cached discovery and refresh enabled servers in the background. |
| Loading disabled or MCP deferral disabled | Upstream model projection publishes up to 64 tools directly. Above 64, `McpCatalogTools` publishes `mcp_search_tools` and `mcp_call_tool`. |

Keep the upstream 4,096-tool snapshot bound, OAuth 2.1 PKCE flow, token
refresh and secret storage. `McpServersScreen` keeps the catalog hint for
direct mode, exposure preference, OAuth controls and `McpServerDetail`
navigation. `McpServerToolPolicy` excludes internal OpenViking and recipe tools
from the hosted MCP interface. `AgentToolGroupsTest`, `McpRunContextTest` and
`McpServerToolPolicyTest` cover these boundaries.

`AgentSelfAuthorTools`, `AgentToolRecipeExecutor`, `RecipeRunSnapshot`,
`AgentToolNaming` and `AgentToolRecipeRepository` handle recipe authoring,
validation, naming, groups and execution. Keep `ToolRecipeShare` separate from
`encodeBackupEntry` so disabled recipes remain disabled after backup restore.
`LocalAgentPreferenceState`, `ToolRecipesScreen` and `ToolRecipeEditScreen`
provide the settings and editing UI.

## Terminal, jobs and GitHub skills

- Keep `RootAccess.processBuilder` for shell launches, guarded stops and
  detached tasks. Upstream owns `su -mm -c` and probe diagnostics. Preserve
  daemon descriptions alongside job origin and delivery. `SessionStatusProtocol`
  and `RootShellTerminalController` wait for both pipe boundaries.
- Use upstream Alpine defaults on fresh installs and the upstream local
  Magpie gateway, installer, provider integration and settings route.
- Keep unreadable or corrupt SKILL.md entries in the management list for
  replacement and deletion. Filter them from execution and read-only
  PromptStudio previews.
- Use upstream `TerminalAutoFollow` for both terminal views, tail truncation
  and the jump-to-bottom control. `ConsoleGridGestures`, `ConsoleSelection`,
  `ConsoleGridLine`, `ConsoleScreen`, `ConsoleStore`, `TerminalScreenBuffer` and
  `TerminalKeyEncoder` add alternate-screen touch scrolling and long-press
  selection and copy. Keep the normal scroll position across alternate screens.
- `promote_on_timeout` and `background_delivery` connect commands to
  `DetachedTaskSupervisor`, `JobOutputRing` and `JobCompletionSink`. Retain the
  task through delivery. `AgentContinuationBaseStore`, `AgentJobWakePolicy`,
  `AgentJobWakeCoordinator` and `AgentUiHandoffPayload.promptMessageId` check
  conversation freshness and current model capabilities before waking a run.
  Preserve notification fallback, connection recovery and `AgentToolActivityTermination`.
- `AgentJobNotice` uses a separate history origin so job events do not count as
  human turns. `BackgroundJobNoticeParser` and `BackgroundJobNoticeRow` fold
  delivery into the chat work process. Keep upstream overlay and Live Update behavior.
- `GitHubCopilotMcpCredentials` and `McpServerRepository` supply the configured
  Bearer token lazily through `AgentRuntimeRunExecutor`. `PublicGitHubSkillSource`
  limits it to HTTPS API requests to `api.github.com` on port 443. Cache keys
  separate credentials. A 401 or quota failure discards the token and retries
  anonymously. Keep upstream ETag revalidation, immutable tree reuse, 403/429
  classification, `GitHubGitTransport` and staged codeload ZIP fallback.
  Git transport and archive downloads remain anonymous.

## PromptStudio and upstream UI boundaries

The Miuix 0.9.5-rc06 editor uses `agent/prompt/`, `assets/prompt_presets/`,
`PromptCustomizationRepository` and `ui/screens/prompts/`. Keep
`SystemPromptSegment` aligned with `AgentPromptBuilder`, including omitted
deferred sections. `MIND` has its own editor and snapshot label. The
v4.0.3 prefix revision invalidates old tool schemas and prompts on resume.
`EtaBackupRepository` handles prompt backup and restore.
Request snapshots are opt-in, sanitized and recorded once per logical request
across Chat Completions, Responses, Anthropic Messages, Gemini Generate Content,
Gemini Interactions and Vertex Generate Content.

`AppRoute`, `AgentAppRoot` and `AgentAppShell` carry the prompt, recipe and
OpenViking screens alongside upstream `ModelEditor` and `McpServerDetail`.
Keep the OpenViking entry under Memory and the MCP deferral switch under
MCP Servers. The top level links to their parent pages. Upstream owns the
single long-press menu and the shared window animation clock at 30 fps.
Check `AppRouteSerializationTest` and `AppThemeAndScreensTest` when editing routes.

Upstream owns slash and mention completion, the empty state, logo blink,
message transitions, inline model retries, predictive image viewer, image
generation UI and `GlassDropdownPopup`. Background job notices share the
work timeline with retries. Preserve the voice overlay's first-turn screen
context, selection toolbar, keyboard motion and non-Activity handling.

Keep the upstream drawer state machine (`7be2cc5a9`), including pane tests.
Retire the fork sidebar workaround, older browser patches and duplicate console
follower. Upstream owns WebKit 1.18.0, iframe aggregation, snapshot refs,
occlusion checks, native input, desktop viewport, glass dock and tablet pane.
Keep GUI gesture feedback, nested scrolling, empty-tree screenshot recovery,
the upstream lint fixes and the post-release overlay correction.

## Verification on build hosts

AGP 9.5 enables unit tests for the tested build type (Debug) by default.
For full Debug and Release coverage on a POSIX host, run

```sh
./gradlew -Pandroid.onlyEnableUnitTestForTheTestedBuildType=false -Peta.excludePosixTests=false \
  :app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleDebug :app:assembleRelease
```

Check the XML for both variants, including skipped tests. The wave shader
test uses Robolectric's API 36 native graphics runtime to compile the packaged
AGSL with child shaders. The older API 34 test runtime lacks child shader
support and caused the test to skip before reading the application asset.

Keep upstream's packaging exclusions for codec name rules, Kotlin built-ins
and coroutine debug probes. The Windows unit-test gate is `-Peta.excludePosixTests=true`. The
`PosixIntegrationTest` category isolates real POSIX process, permission and
symlink dependencies. Leave the property unset on POSIX hosts for full
coverage. Unit-test workers have a 1 GiB heap. Keep compaction and recovery
assertions deterministic and exercise Room validation, provider projection,
tool exposure, memory sync, background delivery and the three resource locales.

## Paired Android devices

See [多设备管理](REMOTE_DEVICES.md) for enrollment, limits and on-device checks.
The main UI run appends remote schemas after child tool selection. The remote
group uses the standard tool directory, search and forwarding path. Keep device
profiles in `noBackupFilesDir` and keys in Android Keystore, outside Room and
backups. Use the same host pin for every connection,
including status checks, and never replay a write after an ambiguous disconnect.
