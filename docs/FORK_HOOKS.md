# Eta fork integration guide

The integration baseline is official `upstream/main` at `043e9e955` (PR #432).
The fork input is `feat/fork-on-v4.0.2` at `d5cc8c6cb`. Its common base with
upstream is `2e2b81f55`. Commit `53119bc9a` already has `043e9e955` as its sole parent.

### Integration review

The two diffs from `2e2b81f55` cover 370 fork paths and 140 upstream paths
(14 commits including the merge). 52 paths overlap. Of the remaining 88
upstream paths, only the runtime documentation differs in the fork.
The integration drops the unused ModelFeatureCompletion/ModelFeatureJson
helpers and their test. Failure classification and retries follow upstream.
The sections below map the retained changes and their interactions.

Reproduce the inventories with `git diff --name-status 2e2b81f55 d5cc8c6cb`,
`git log --oneline 2e2b81f55..043e9e955` and `git diff 043e9e955 53119bc9a`.

Keep the official application ID `io.github.mangi.eta`, version name `4.0.2`
and version code `2026121601`. Room has its own version sequence.

## Room v38 and the two v37 layouts

`EtaDatabase` registers six OpenViking entities and `openVikingDao()`. Room
chooses migrations by the database version alone. **Both official v4.0.2 and
the v4.0.1 fork report version 37.** A device running either one enters
`MIGRATION_37_38` directly. Inspect columns inside that step.
The fork input `d5cc8c6cb` itself is already v38 and shares the target schema.
Use the production migration chain in fixture upgrades and reopen checks.
An unknown version without a migration must fail to open and keep the original
database available for recovery. Never fall back to destructive migration.

The upstream compaction status uses the existing `conversation_messages.arguments_summary`.
`ConversationDao.statsRowsPage` selects it as `compaction_payload` for context
compaction notices. `ConversationStatsRow.compactionPayload` is a query result
field. Do not add a database column for this alias.

| Starting database | Upgrade to v38 |
| --- | --- |
| Official v6, v30 through v37 | Run the remaining upstream steps. Ensure the nullable INTEGER `provider_models.max_output_tokens_override`, the six OpenViking tables and indices, and `conversation_context_checkpoints.runtime_state_json TEXT NOT NULL DEFAULT ''`. Preserve existing output overrides. No rebuilds. |
| v4.0.1 fork v37 | Add the missing nullable output override. Keep model settings, conversations, messages, checkpoints, runtime state and all six OpenViking tables and their rows in place. No rebuilds. |
| Legacy v4.0.0 fork v31 or v32 | Repair skipped `conversation_messages.sources_json`, `projects`, `conversations.project_id` and `index_conversations_project_id`. Ensure the output override and memory schema. Remove obsolete assistant records, tables and columns while preserving ordinary data and OpenViking rows. |

- `ForkSchemaMigration.ensureOutputOverride` checks column presence in both
  `MIGRATION_36_37` and `migrateToV38`. An existing value must survive either step.
  `ensureSources` and `ensureProjects` also handle legacy version collisions.
- `OpenVikingSchema.create` uses idempotent DDL for sessions, outbox, operations,
  injections, cache and sync state. The existing DeepSeek context calibration
  applies only to matching built-in defaults on official and legacy layouts.
- Personal Assistant (former Phase 6) stays permanently removed. The only
  production code for its former storage is the upgrade cleanup in
  `ForkSchemaMigration`. Drop `proactive_runs` and `proactive_goals`. Where
  obsolete columns require a rebuild, stage children before the parent to avoid
  cascades, copy by column name within SQLite and restore indices and cleanup
  triggers. Keep large payloads out of Android cursor windows.
- `EtaDatabaseMigrationTest` opens fixtures with Room to check the generated
  schema. It covers official v6, v30 and v37, legacy v31 and v32, and the live
  fork v37 layout. Keep the two v37 fixtures independent. Check the seeded
  output limit, runtime JSON, ordinary messages, compaction status, chunk cleanup, encrypted
  OpenViking payloads and probes that detect unnecessary rebuilds.

## Runtime and provider integration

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
  prompt revision, capabilities and tool settings participate in cache validity.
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
deferred sections. `EtaBackupRepository` handles prompt backup and restore.
Request snapshots are opt-in, sanitized and recorded once per logical request
across Chat Completions, Responses, Anthropic Messages, Gemini Generate Content,
Gemini Interactions and Vertex Generate Content.

`AppRoute`, `AgentAppRoot` and `AgentAppShell` carry the prompt, recipe and
OpenViking screens alongside upstream `ModelEditor` and `McpServerDetail`.
Keep the OpenViking entry under Memory and the MCP deferral switch under
MCP Servers. The top level links to their parent pages. Upstream owns the
single long-press menu and the shared window animation clock at 30 fps.
Check `AppRouteSerializationTest` and `AppThemeAndScreensTest` when editing routes.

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
profiles out of Room v38 and backups. Use the same host pin for every connection,
including status checks, and never replay a write after an ambiguous disconnect.
