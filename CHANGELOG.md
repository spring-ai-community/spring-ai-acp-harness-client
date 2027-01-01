# Changelog

All notable changes to Spring AI ACP Harness Client are documented here. The project follows
[Semantic Versioning](https://semver.org/) (MAJOR.MINOR.PATCH).

## [0.11.0] - Unreleased

## [0.10.0] - 2026-12-28

### Added

- `spring.ai.acp.harness.runtimes.<id>.command` for every runtime: Goose (as Codex and OpenCode
  already had it) and registry agents. For a registry agent it replaces `npx -y <package>`,
  `uvx <package>` or the downloaded binary and keeps the registry's own arguments and
  environment, so `command: /opt/homebrew/bin/copilot` runs `copilot --acp`. (#52)
- An agent that neither an adapter nor the registry knows runs from its tier-3 block alone:
  `spring.ai.acp.harness.runtime: my-agent` with `runtimes.my-agent.command` (and `args`, `env`).
  It is treated like a registry agent, through `CommandAcpHarnessRuntime`. (#52)
- `AcpHarnessSessions.fork(source, name)`: copies an open session into a new one with ACP's
  `session/fork`, for a question on the side that the conversation itself never sees. It works
  while the source is mid-turn, takes options of its own (such as a mode), keeps to the source's principal and, in a pool, to its process.
  Goose answers `session/fork` without advertising it, so an adapter can now vouch for such an
  operation through `AcpHarnessRuntime.unadvertisedOperations()`.
- `AcpHarnessStream.response()`: the whole answer as a `Mono`, for a caller that must not hold a
  thread while the agent works.

### Changed

- **Breaking:** types that several packages share moved out of the client and out of each other:
  - `client.AcpHarnessClientException` is `org.springaicommunity.acp.harness.AcpHarnessClientException`.
  - `AcpHarnessRuntime.PortableOption` is `config.PortableOption`, `AcpHarnessRuntime.McpScope` is
    `mcp.McpScope`, and `AcpHarnessSessions.Operation` is `protocol.SessionOperation`.
  - `ConfigResolver` and `ModelCatalog` are in the new package `negotiation`.
- **Breaking:** `AcpHarnessSession` is a read-only interface. What only the client itself may do to a
  session, such as taking its turn, is no longer on it.
- **Breaking:** `ProviderSpec.findId()`, `findApiType()` and `findApiKey()` and
  `AcpHarnessSettings.findModel()` are gone: `id()`, `apiType()`, `apiKey()` and `model()` answer the
  same, since a blank setting now reads as null. A blank `model`, `mode` or `provider` in a prompt's
  options is one that was not given, and no longer clears the client's own.
- **Breaking:** `DefaultAcpHarnessClient`, `DefaultAcpHarnessSessions` and `AcpHarnessTurn` are built
  differently. `AcpHarnessClientFactory` is still how to make a client.
- `mcp.on-server-failure: fail` also covers a session that is loaded, resumed or forked, not only a
  new one.
- An empty prompt is refused when `stream()` is called on a pool too, not on subscription.
- In a pool, `sessions().delete(id)` goes to the process that has the session open, and frees its
  name at once. It used to go to any process, which left the live session where it was.
- A launch command the JVM cannot run is refused before the agent is started, with a message that
  names `spring.ai.acp.harness.runtimes.<id>.command` and the usual cause: an IDE launched from
  the desktop does not read shell startup files, so `npx` is found in a terminal and not there.
  It used to surface as *Cannot run program* inside *Failed to initialize*. (#52)
- A new logo: a Spring-green leaf with circuit veins, joined to three agent nodes on a harness
  ring, in place of the sock. The documentation site has a simpler favicon of the same leaf that
  still reads at 16 px. Drawn from a design by @arnabnandy7 in #36.
- ACP Java SDK 0.84.0, up from 0.83.0
  ([CHANGELOG](https://github.com/agentclientprotocol/java-sdk/blob/v0.84.0/CHANGELOG.md)). The
  agent now receives `session/cancel` before the answers to the session's open permission
  requests, so a turn cancelled or timed out while a permission was pending ends `cancelled`
  rather than resuming from the refusal and ending `end_turn`. (#59)
- The Codex adapter runs `@agentclientprotocol/codex-acp@2.18.0` by default, up from 2.13.0, which
  brings Codex 0.180.
- The bundled registry snapshot is refreshed whole from the live registry, not only for the three
  agents with an adapter: goose 1.64.0, codex-acp 2.18.0 and OpenCode 2.6.7, new versions of most
  other agents, and six new ones (`bob`, `gitlab-duo`, `kimi-code`, `kiro`, `muse-code` and
  `opencode-v2`). (#64, #65)

### Deprecated

- `AcpHarnessExecutor` and its package, for removal in a later release. Use `AcpHarnessClient`.

### Removed

- `agoragentic-acp` from the bundled registry snapshot. The registry withdrew it because its
  launcher does not answer `session/new`. (#61, #62)

### Fixed

- **Security:** `permissions.policy: allowlist` could be talked into approving a tool that was not on
  the list. The tool's name was read from `rawInput`, which holds the call's arguments, so a call
  with an argument `name: read_file` passed for `read_file`. It is now the `name` ACP has for it, or
  for Goose its own `_meta` or title. An agent that names its tools only in `rawInput` has them
  rejected. `ToolNames` is gone; `AcpHarnessRuntime.toolNameOf` answers with `name` by default.
- `allowlist` now knows Goose's tools by name (`shell`, `inventory__lookup_part`). Goose
  1.64 names a tool only in the call it announces before asking permission, so the request is now
  read together with that call. An `allowed-tools` entry copied from the title Goose used to be
  known by (`inventory: lookup part`) has to become the name (`inventory__lookup_part`).
- A turn refused because its session was busy, or still waiting for it, had already applied its own
  `options(…)` to the turn that was running. So had `openSession(name)` on a session in use, which
  now leaves the options of an open session alone.
- A turn's `options(…)` stayed in force for the session's later turns when the client's settings
  left that option unset, while the session reported `NOT_REQUESTED`. The next turn now puts back
  what the agent had.
- Output of a `terminal/*` command past its limit lost its end; it now loses its beginning, as ACP
  has it. The limit counts bytes, and a character split between two reads is no longer garbled.
- Opening or loading one session no longer holds up others, and making room in a pool no longer
  holds up callers whose session is already placed.
- `AcpHarnessSession.configOptions()` follows what the agent changes during a turn and between turns.
- A `git` that hangs while a skill is installed is stopped after two minutes. The limit was there and
  could not take effect.
- A line of the agent's log read while it was still being written is read whole once it is finished,
  so a warning about an MCP server is not missed.
- A `config` value for OpenCode such as `"007"` is written as text, not as an invalid number.

## [0.9.0] - 2026-12-07

### Added

- `spring-ai-acp-harness-client-agent`: `AcpHarnessAgent`, an ACP coding agent as a
  [Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent) `Agent<I, O>`.
  An agent can be a graph node, a subagent, a parallel branch or a tool. Typed input and output,
  throwaway or named ACP sessions sent only what they have not heard, text and thoughts streamed
  as `ModelFrameEvent`s, other activity as `AcpHarnessAgentEvent`s, the caller carried as an
  attribute, and cancellation as `session/cancel`. A typed answer is read even when the agent
  left line breaks unescaped inside a string, as models do with a commit message. Spring AI Agent
  is incubating, so it is pinned at 0.8.0.
- `AcpHarnessAgentEventCodec`: an `AcpHarnessAgentEvent` as a type and a map of JSON values, and
  back, for showing an ACP agent at work outside the process, in a browser or to an A2A client.
  Tool calls (announced and updated, without their content), plans, usage and mode changes are
  encoded; each carries a version (`v: 1`) and the runtime id, and `decode` skips a type or
  version it does not read.
- `spring.ai.acp.harness.environment.inherit` and `.pass-through`: keep the application's own
  environment, and the secrets on it, away from the agent. With `inherit: false` the agent starts
  from a baseline (`PATH`, `HOME`, locale, temp and XDG directories, CA certificate paths), the
  variables its adapter declares as the agent's own (`AcpHarnessRuntime.environmentPassThrough`:
  `GOOSE_*`, `CODEX_HOME`, `OPENCODE_*`) and the names passed through, plus what the adapter and
  the `env` block set, as before. The rule covers stdio agents, supervised servers and the
  commands an agent runs through `terminal/*`, which run in the application's own process. The
  default stays `true`, so nothing changes until an application opts in.

### Changed

- `AcpHarnessSettings` has a new `environment` component, after `terminal`. Code that calls its
  canonical constructor must pass one (`EnvironmentSettings.inherited()` keeps the old
  behaviour); the builder is unaffected.

- ACP Java SDK 0.84.0, up from 0.80.0. Its
  [CHANGELOG](https://github.com/agentclientprotocol/java-sdk/blob/v0.84.0/CHANGELOG.md) lists
  the breaking changes of 0.81.0 to 0.84.0, most of them on the agent side. What
  shows through this library:
  - An HTTP MCP server is sent only to an agent that advertises `mcpCapabilities.http`; the SDK
    refuses `session/new` otherwise, and the error names the capability. goose 1.61.1,
    codex-acp 2.13.0 and OpenCode 2.4.4 all advertise it.
  - An agent that answers `initialize` with a version the SDK does not speak is refused by the
    SDK, which closes the connection, so `spring.ai.acp.harness.protocol.strict: false` can no
    longer continue at the offered version. It still fails with
    `UnsupportedProtocolVersionException` and the same explanation. No supported agent answers
    above what it was offered.
  - `session/cancel` answers the session's open permission requests itself. A `PermissionPrompt`
    still deciding one is interrupted, as before. Since 0.84.0 the agent receives
    `session/cancel` before those answers, so a turn cancelled or timed out while a permission
    was pending ends `cancelled` rather than resuming from the refusal and ending `end_turn`.
  - `spring-ai-acp-harness-client-test` no longer depends on `acp-test`: `ScriptedAcpAgent` uses
    the in-process transport acp-core now ships, which also keeps Jackson 2 off its classpath.

### Fixed

- `AcpHarnessEvent.ToolCallStarted` carries the status the agent announced the call with, so a
  call that is not running yet is no longer indistinguishable from one that is. ACP starts a
  call as `pending` while its input streams in or it waits for permission, where it may still be
  refused; a missing status reads as `PENDING`, ACP's default. The three-argument constructor
  remains and means `PENDING`. A call announced already `completed` or `failed` now ends its
  tool call observation at once, where it used to stay open, and be timed, until the turn
  ended. `AcpHarnessObservations.TurnRecording` gains a `toolCallStarted` overload with the
  status, which defaults to the old one.
- An answer given in several messages no longer runs them together. goose, Codex and OpenCode
  often say what they are about to do, run a tool, then answer in a second message, and
  `content()` returned `I'll read notes.txt.the answer is 42`. Each later message's first
  `Text` (and `Thought`) now starts with a blank line. A message starts where ACP's `messageId`
  changes, which all three send, or, for an agent that sends none, where text resumes after a
  tool call. This reaches everything that joins the text: `content()`, `AcpChatModel`,
  `AcpHarnessAgent`, the console and the HTTP endpoint.

## [0.8.1] - 2026-12-03

### Changed

- Spring Boot 4.2.0 (from 4.1.1) and Spring AI 2.1.0 (from 2.0.1). Boot 4.2 brings Spring
  Framework 7.1, Spring Security 7.2, Reactor 2026.0 and Jackson 3.1.8. An application on
  Spring Boot 4.1 should move to 4.2 with it
  ([#44](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/44)).
- The Codex runtime runs `@agentclientprotocol/codex-acp@2.13.0` by default, up from 2.12.0.
  Set `spring.ai.acp.harness.runtimes.codex.package` to keep the earlier one
  ([#43](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/43)).
- The ACP registry snapshot bundled in the jar now has goose 1.61.1 (from 1.61.0), codex-acp
  2.13.0 (from 2.12.0) and OpenCode 2.4.3 (from 2.4.1). goose 1.61.1 fixes three high-severity
  advisories ([GHSA-422j-768j-jmgx](https://github.com/aaif-goose/goose/security/advisories/GHSA-422j-768j-jmgx),
  [GHSA-5pvv-4hwj-j3mj](https://github.com/aaif-goose/goose/security/advisories/GHSA-5pvv-4hwj-j3mj),
  [GHSA-48cx-gcc2-3hmh](https://github.com/aaif-goose/goose/security/advisories/GHSA-48cx-gcc2-3hmh)),
  so an application that runs goose from its own install should move to 1.61.1 too. All three
  passed their live contract suites at these versions, so the README's verified versions are now
  these ([#43](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/43)).

## [0.8.0] - 2026-11-25

### Added

- `AcpHarnessClient.unprompted(name)`: what the agent says in a session while no turn is
  running, which was dropped before. OpenCode 2.3.0 does this when a background subagent
  finishes after the turn that started it has ended. The terminal console prints it above the
  prompt. See [Between turns](https://github.com/spring-ai-community/spring-ai-acp-harness-client/blob/main/docs/harness-client.md#between-turns)
  ([#39](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/39)).

### Changed

- The Codex runtime runs `@agentclientprotocol/codex-acp@2.12.0` by default, up from 2.5.0. Set
  `spring.ai.acp.harness.runtimes.codex.package` to keep the earlier one. 2.12.0 passed its live
  contract suite, so the README's verified version is now 2.12.0
  ([#37](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/37), [#41](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/41)).
- The ACP registry snapshot bundled in the jar, which the registry runtime reads when it has no
  cached catalogue and cannot reach the live registry, or with `registry.offline` on, now has
  goose 1.61.0 (from 1.57.0), codex-acp 2.12.0 (from 2.5.0) and OpenCode 2.4.1 (from 2.2.5).
  All three passed their live contract suites at these versions.

### Fixed

- A turn in which OpenCode started a subagent put the subagent's own words ahead of the agent's
  answer ("PONGThe subagent replied: PONG"). OpenCode 2.2.7 and 2.3.0 stream a subagent's
  message and thought chunks on the parent session, and the turn reported them as the agent's.
  They are now left out; the subagent's tool calls are still reported. A runtime recognises
  such chunks with the new `AcpHarnessRuntime.writtenBySubagent`, which defaults to false
  ([#38](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/38)).
- A supervised agent whose start failed, or whose WebSocket transport could not be constructed,
  left the supervisor, transport or log watcher it had created behind. `AcpHarnessClientFactory`
  now closes what it created before rethrowing, and a supervisor closes the client it uses for
  health probes.
- The WebSocket transport now waits for its close frame to be sent before shutting its
  `HttpClient` down, and shuts the executor down with it, so the agent sees a normal closure
  rather than a reset. Its client and executors are released once however the socket ended,
  including when the agent closed it first — the usual way a restarted agent's connection
  ends. The MCP loopback proxy closes its `HttpClient` on close too.
- The endpoint model catalogue now uses one `HttpClient` for the JVM instead of one per agent
  connection, so reconnecting no longer accumulates selector threads and connection pools.

## [0.7.0] - 2026-11-07

### Documentation

- The project now goes by SAAHC (pronounced "sock") for short. The documentation introduces it
  as "Spring AI ACP Harness Client (SAAHC)" and uses it after that. Nothing technical is renamed:
  artifacts, packages, properties and types keep their names.

### Changed

- ACP Java SDK 0.80.0 ([#28](https://github.com/spring-ai-community/spring-ai-acp-harness-client/issues/28)).
  An application that uses the SDK's own types through this library meets its breaking changes;
  its [CHANGELOG](https://github.com/agentclientprotocol/java-sdk/blob/v0.80.0/CHANGELOG.md) has
  a migration for each. The ones most likely to show:
  - `StopReason`, `ToolCallStatus`, `PermissionOptionKind`, `PlanEntryStatus`,
    `PlanEntryPriority` and `Role` are open value records rather than enums, so a newer agent's
    value no longer fails to read.
    Compare them with `equals` and switch on `value()`. Observation tags, `AcpController`'s
    `stopReason` and `AcpChatModel`'s finish reason keep their upper-case spellings (`END_TURN`).
  - `ToolCall`, `ToolCallUpdate` and their notification gain a `name` component, and the short
    session-update constructors no longer take the discriminator.
  - A select option's values are `SessionConfigSelectOptions`, flat or grouped; read them with
    `allOptions()`. Grouped options are matched like flat ones.
- **The legacy `models` state and `session/set_model` are no longer used.** They never became
  stable ACP, and the SDK no longer models them. `Mechanism.SESSION_MODEL` is removed. goose,
  Codex and OpenCode all offer the model as a config option, which is unchanged; an agent that
  offers models only the old way now gets `on-unsupported` handling for `model`.
  `ScriptedAcpAgent.Builder.models(...)` still advertises the old state, for testing exactly that.
- `providers/set` sends the provider as `providerId`, the schema's name for it and the one Codex
  reads. The SDK used to send `id`.
- A turn that times out, or whose stream is cancelled, and whose agent has not answered
  `session/cancel` within 5 seconds, also sends `$/cancel_request` for its `session/prompt`, from
  the SDK. goose and OpenCode ignore it.
- `session/close` is sent only to an agent that advertises `sessionCapabilities.close`, which the
  SDK now enforces. goose and OpenCode do.
- A config option the SDK cannot read at all, such as a select mixing options and groups, now
  fails `session/new` rather than being skipped. An option of a type it does not know is still
  kept, as `UnknownSessionConfigOption`.
- Removed `SessionConfigRecorder` and `SessionUpdateDecoder`, which worked around SDK gaps that
  0.80.0 closes, and the `recorder` parameter of `DefaultAcpHarnessClient` and
  `DefaultAcpHarnessSessions`. `session/load` and `session/resume` are no longer serialized.
- `AcpHarnessTurn` now releases the session's turn permit itself, when the agent is done with the
  session, so a caller of `AcpHarnessTurn.prompt` acquires it and no longer releases it.

### Fixed

- A supervised agent (`serve.transport: websocket`) that failed to become ready was restarted by
  its own exit. After a start that failed, the supervisor went on spawning the agent in the
  background, although the caller had been told it did not start. A restart that failed
  scheduled two more, and the second spawned an agent beside the first that the application's
  shutdown never stopped. Only an agent that became ready and then exits is now restarted, once.
  Reported, with a proposed fix and its test, by [@zjxzjw](https://github.com/zjxzjw) in
  [#31](https://github.com/spring-ai-community/spring-ai-acp-harness-client/pull/31).
- A per-turn `timeout` longer than `spring.ai.acp.harness.timeout` was ignored: the SDK bounded
  `session/prompt` by the client-wide timeout, so the turn failed at that one. The SDK no longer
  bounds prompts, so the turn's own timeout applies
  ([#25](https://github.com/spring-ai-community/spring-ai-acp-harness-client/issues/25)).
- A turn that timed out left its `session/prompt` in the SDK's table of pending requests until the
  agent answered it, so an agent that hung and ignored `session/cancel` grew that table by one
  entry per timed-out turn. The SDK now forgets a request its caller gave up on.
- A turn that exceeded `timeout` ended with `Failed` but never sent `session/cancel`, so the agent
  kept working on the prompt, spending tokens on a result nobody received. A timed-out turn now
  sends `session/cancel`, as a cancelled stream already did
  ([#20](https://github.com/spring-ai-community/spring-ai-acp-harness-client/issues/20)).
- The next turn on a session could overlap one that was cancelled or timed out. The session was
  handed on as soon as `session/cancel` was sent, but ACP lets the agent keep sending until it
  answers the cancelled prompt, and goose, Codex and OpenCode all do: a `usage_update` or
  `session_info_update` a few milliseconds later, which the next turn received as its own. The
  agent could also get the next prompt while still finishing the last. The session now stays busy
  until the agent answers the cancelled prompt, or for 5 seconds if it never does, and what it
  sends meanwhile is dropped. The caller still hears that the turn ended at once
  ([#27](https://github.com/spring-ai-community/spring-ai-acp-harness-client/issues/27)).
- A permission request still open when its turn was cancelled or timed out was never answered, as
  ACP requires, and with `policy: ask` the person went on being asked. If they answered, their
  choice went to the agent for a turn that had already ended. The client now answers such a
  request `cancelled` at once, answers any that arrive while the agent winds down the same way,
  and interrupts the `PermissionPrompt` still asking; a later answer is discarded. goose 1.57 was
  seen to ignore a late answer, so nothing ran
  ([#26](https://github.com/spring-ai-community/spring-ai-acp-harness-client/issues/26)).

## [0.6.0] - 2026-11-06

### Added

- `PromptSpec.waitIfBusy(Duration)` sets how long a turn waits for a named session that is still
  running an earlier turn, before failing with the new `AcpHarnessSessionBusyException`.
  `Duration.ZERO` fails at once; the default is still the turn's timeout. A session is now free
  again before its caller hears that a turn ended, so a caller that goes straight on to the next
  turn never finds it busy.

### Changed

- **Breaking:** Java packages move from `org.springaicommunity.acp.*` to
  `org.springaicommunity.acp.harness.*`, to match the artifacts and the properties. Update your
  imports, and any `logging.level.org.springaicommunity.acp` setting, which otherwise stops matching
  without an error. The JDBC schema for MCP OAuth moves with them, to
  `org/springaicommunity/acp/harness/mcp/oauth/acp-mcp-oauth-schema.sql`.
- **Breaking:** every `AcpAgent…` type becomes `AcpHarness…`, starting with `AcpAgentClient`,
  which becomes `AcpHarnessClient` (with `DefaultAcpHarnessClient`, `AcpHarnessClientPool`,
  `AcpHarnessClientFactory` and `AcpHarnessClientException`, and the bean `acpAgentClient`
  becomes `acpHarnessClient`). This library creates no agent: it configures an existing agent
  harness such as Goose, Codex or OpenCode, launches or attaches to it, and talks to it over ACP,
  so the types describe the harness and now say so, as the project, its artifacts, its packages
  and its `spring.ai.acp.harness.*` properties already did. ACP itself calls the far end of the
  connection the agent, and the documentation keeps that word for the running program. Hence
  `AcpHarnessRuntime`, `AcpHarnessRuntimeProvider`, `AcpHarnessLaunchSpec`, `AcpHarnessEnvironment`,
  `AcpHarnessNotice`, `AcpHarnessSession`, `AcpHarnessSessions`, `AcpHarnessTurn`,
  `AcpHarnessEvent`, `AcpHarnessEventMapper`, `AcpHarnessInfo`, `AcpHarnessSettings`,
  `AcpHarnessOptions`, `AcpHarnessObservations`, `AcpHarnessTurnObservationContext`,
  `AcpHarnessExecutor`, `AcpHarnessLogWatcher`, `AcpHarnessProcessSupervisor`,
  `UnsupportedAcpHarnessOperationException`, `UnsupportedAcpHarnessOptionException`, the nested
  `AcpHarnessClient.AcpHarnessResponse` and `AcpHarnessStream`, the registry runtime's
  `AcpHarnessRegistry`, `AcpHarnessInstaller` and `AcpHarnessInstallException`, the Boot
  `AcpHarnessConfigDataLoader`, `AcpHarnessConfigDataLocationResolver` and
  `AcpHarnessConfigDataResource` (formerly `AcpAgentsConfigData…`, with an s), and the test kit's
  `AcpHarnessRuntimeContract` and `AcpHarnessProbe`. `AcpHarnessClient.agentInfo()` becomes
  `harnessInfo()`, on the pool too. The beans `acpAgentSettings`, `acpAgentRegistry`,
  `acpAgentInstaller`, `acpAgentObservations` and `acpAgentExecutor` follow as `acpHarness…`, and
  the adapter beans an application overrides by name are now `gooseHarnessRuntime`,
  `codexHarnessRuntime`, `openCodeHarnessRuntime` and `registryHarnessRuntimeProvider` instead of
  `…AgentRuntime…`. The rule is mechanical, so replacing each `AcpAgent` or `AcpAgents` type-name
  prefix with `AcpHarness` migrates an application, and the compiler finds every site; a bean
  overridden by its old name is the one thing it cannot catch, so check those four by hand.
  Unchanged: packages, properties, metric names, and the test doubles
  that play the ACP agent role on the wire, `ScriptedAcpAgent` and `LiveAcpAgents`, since those
  are agents in the protocol's sense.
- **Breaking:** the observations and their tags are named the way Spring AI names its own, so a
  dashboard or alert on the old names must be updated. The two observations are
  `spring.ai.acp.harness.turn` and `spring.ai.acp.harness.tool.call` (were `acp.turn` and
  `acp.tool.call`); the model tag is the OpenTelemetry `gen_ai.response.model` (was `acp.model`), the
  key Spring AI's chat models carry, so one breakdown by model covers both; every other key keeps
  its suffix under `spring.ai.acp.harness.` instead of `acp.` (`.runtime`, `.session.kind`,
  `.outcome`, `.session.name`, `.context.used`, `.context.size`, `.cost`, `.tool.kind`,
  `.tool.status`, `.tool.title`, `.tool.id`); and both observations gain Spring AI's `spring.ai.kind`
  tag, `acp_harness_turn` or `acp_harness_tool_call`. The outcome deliberately stays a single-valued
  tag of our own rather than `gen_ai.response.finish_reasons`, which Spring AI records as a
  high-cardinality list on the span. The bare `acp.` root was no library's to claim: ACP itself
  defines no telemetry names, and any other ACP library could have used the same ones. The
  `AcpChatModel` response metadata keys follow, and now spell the same thing the same way as the
  turn span: `acp.runtime`, `acp.session`, `acp.context.used` and `acp.context.size` become
  `spring.ai.acp.harness.runtime`, `.session.name`, `.context.used` and `.context.size`;
  `acp.cost.amount` and `acp.cost.currency` keep their typed split as `.cost.amount` and
  `.cost.currency`. An absent model is tagged `none`, Spring AI's spelling on that key, where it was
  `unknown`. For a custom `ObservationConvention`, the key constants are unchanged in meaning: the
  new `spring.ai.kind` constant is `SPRING_AI_KIND` on both low-cardinality enums, and
  `ToolCallLowCardinalityKeys.KIND` is still the ACP tool kind.
- **Breaking:** configuration properties move from `spring.acp.*` to `spring.ai.acp.harness.*`,
  and environment variables from `SPRING_ACP_*` to `SPRING_AI_ACP_HARNESS_*`. The old root is shared
  with `acp-autoconfig` (`spring.acp.client.*`, `spring.acp.agent.*`), and the new one follows the
  `spring.ai.*` convention of the Spring AI Community projects. Update your configuration: the old
  keys are no longer read, and nothing reports them, so a `spring.acp.*.enabled=false` stops taking
  effect. The `acp:` config import prefix, metric names and Java packages are unchanged.
- **Breaking:** the API no longer returns or accepts `java.util.Optional`. A value that may be
  absent is now a plain reference annotated with JSpecify's `@Nullable`, as Spring Framework 7 and
  Spring AI do, so `client.session(name)`, `client.harnessInfo()`, `sessions().find(name)`,
  `SessionConfiguration.applied(option)`, `AcpHarnessSession.principal()`, `RuntimeOptions.text(path)`
  and the `find*` accessors of `ProviderSpec` and `AcpHarnessSettings` return null for "none". The
  SPI follows: `AcpHarnessRuntime.authMethod`, `toolNameOf`, `planOf`, `logDirectory` and `noticeOf`,
  `AcpHarnessRuntimeProvider.forId`, `McpCredentialsProvider.credentialsFor`,
  `McpCredentials.upstream`, `ModelCatalog.modelsOf`, `SessionPrincipalResolver.current`,
  `PermissionPrompt.ask` and both `PermissionPolicy.decide` methods return null instead of empty,
  and `decide` and `PermissionQuestion` take a nullable tool name. `AcpHarnessOptions` drops its
  `find*` methods, since its record accessors already say the same thing; `StoredSession` likewise
  drops `findCwd`, `findTitle` and `findUpdatedAt`, and `ProviderSpec` drops `findBaseUrl`.
  `AcpHarnessEvent.UsageUpdated.contextFraction()` returns a `Double` or null instead of an
  `OptionalDouble`. Replace `.isPresent()` with a null check and `.orElse(x)` with a conditional
  to migrate; the compiler finds every call site, since the types changed.
- Every package of a published module is `@NullMarked`, so a reference is non-null unless it says
  `@Nullable`, and the build enforces that with NullAway: main code that passes, returns or stores a
  possibly-null value where a non-null one is declared no longer compiles. Nothing changes for a
  caller, except that a `@Nullable` on this API is now something the compiler checked rather than
  a comment. A few signatures gained a `@Nullable` the behaviour already implied, such as
  `AcpHarnessExecutor.getVersion()`, `SkillFetcher.Fetched.revision()`, `McpServerSpec.Http.url()`,
  `AcpHarnessLaunchSpec.WebSocket.process()` and the optional components of `SkillSpec.Git` and
  `AcpController`'s request and response records; `SecretRedactor.redact` no longer accepts null.
  A few behaviours changed where a null used to flow on: `SessionConfiguration.of(option)` returns
  a `NOT_REQUESTED` resolution instead of null for an option the configuration never mentioned; a
  registry entry with no id, package, archive or command is skipped when the catalogue is parsed
  instead of failing at launch, and a registry agent with no distribution fails at launch with a
  message; a stored MCP OAuth client registration missing a required field fails with a message
  naming it; and an `auth: oauth` server declared without a `url` is refused when the credentials
  provider is built rather than when the first user's session opens. For a contributor, `.mvn/jvm.config` now opens the javac internals Error Prone needs, and
  `spring-boot-configuration-processor` is named on the compiler's processor path.
- **Breaking:** the core library is now the artifact `spring-ai-acp-harness-client`, dropping the
  `-core` suffix, the Spring AI `ChatModel` adapter is `spring-ai-acp-harness-client-chatmodel`
  instead of `-ai`, and the parent POM is published as `spring-ai-acp-harness-client-parent`, so each
  name says what it is. Applications use a starter and rarely name the core artifact; one that names
  either changes the artifact id. Java packages are unchanged. The modules are also grouped into `runtimes/`,
  `auto-configurations/`, `starters/` and `integrations/` folders in the repository, which
  changes no artifact id.
- Releases are published to Maven Central, and snapshots to the Maven Central snapshot repository.
  Versions up to 0.5.0 remain in the Artifact Registry repository.
- The reference documentation moved from a single `docs/user-guide.html` to a versioned MkDocs
  site, published to GitHub Pages from `docs/`.
- **Breaking:** `AcpController`'s handlers return `Mono` or `Flux`, all but `health`, so that no
  request blocks a Netty event-loop thread. Requests over HTTP are unaffected; an application that
  calls the controller's methods directly subscribes to what they return.
- **Breaking:** `GET {path}/sessions` on the HTTP endpoint returns
  `[{"name", "sessionId", "title", "updatedAt"}]`, naming each of the caller's open sessions the
  way the caller did, so it can be continued or closed, instead of the agent's stored sessions. It
  no longer needs the agent to implement `session/list` (no more 501), asks the agent nothing when
  the caller has nothing open, and lists every open session, including one the agent has not saved
  yet or that runs in another process of the pool.
- The HTTP endpoint answers a request for a named session that is still running an earlier turn
  with a 409 at once, instead of waiting for it for up to the request's timeout and then returning
  a 502. Waiting held a thread on the scheduler that also answers agents' permission and workspace
  requests, so one caller sending overlapping turns to one session could stall every other user's
  agent.

### Fixed

- A new session that failed while being configured, such as an unsupported model with
  `on-unsupported: fail`, stayed open on the agent until `session-ttl`, with its MCP route still
  live. In a pool these sessions used up capacity, so later turns were refused with a "holding its
  maximum" error instead of reporting the real failure. A session that was already open is kept, so
  a bad per-turn override does not end a conversation. The same applied to a session attached with
  `sessions().load` or `resume`, which stayed loaded on the agent; it is now closed there too.
- A `session/new` the agent answered after the caller stopped waiting, as when a cancelled turn
  interrupts its thread, named a session nothing could close; it is now closed when the answer
  arrives. A `session/new` not answered within `timeout` now fails with an
  `AcpHarnessClientException` instead of an `IllegalStateException`; an answer after that is
  dropped by the ACP SDK, so a session created that late still stays on the agent.
- Subscribing twice to one throwaway `AcpHarnessStream` now runs two sessions. They used to share one,
  so the first to finish could close it under the other.
- A closed `AcpHarnessClientPool` would start new agents on request, and a connection still being
  built when the pool closed was never closed. A closed pool now refuses work with an
  `AcpHarnessClientException`, and a connection that finishes building after the close is closed at
  once. Closing does not interrupt or wait for a connect in progress.
- The HTTP endpoint blocked on the Netty event loop, so on a real server `/prompt`, `/stream` and
  listing sessions failed with a 500, and closing a session never reached the agent. It now runs
  turns without holding a thread.
- The HTTP endpoint gave sessions no owner, so any caller could continue or close another user's
  session by naming it, and `GET {path}/sessions` listed everyone's. Session names are now scoped to
  the caller, and listing returns only the caller's open sessions. Names are limited to 109
  characters, and the endpoint can no longer reach a session the application opened under the same
  name. On OpenCode, `spring.ai.acp.harness.pool.max-processes` now limits how many endpoint users
  can hold sessions.
- `/stream` ended normally when a turn failed. It now returns a 502, or aborts the connection if
  text was already sent.
- An invalid session name on the HTTP endpoint returned a 500, after the pool had assigned the name
  to a process. It is now a 400 before anything else happens.
- A full pool is reported by the new `AcpHarnessCapacityException`, which the HTTP endpoint returns
  as a 503 instead of a 502 or 500.

## [0.5.0] - 2026-10-20

### Changed

- Renamed from Spring AI ACP to **Spring AI ACP Harness Client**, ahead of moving to the Spring AI
  Community organisation. Every artifact moves from `spring-ai-acp-*` to
  `spring-ai-acp-harness-client-*` (for example `spring-ai-acp-boot-starter-goose` becomes
  `spring-ai-acp-harness-client-boot-starter-goose`) under the same `org.springaicommunity`
  groupId; update your dependencies. Java packages (`org.springaicommunity.acp.*`) and
  configuration properties (`spring.acp.*`) are unchanged.
- The live-test switches follow the new name: `-Dspring-ai-acp-harness-client.test.live=true`,
  `-Dspring-ai-acp-harness-client.test.<runtimeId>.model` and
  `-Dspring-ai-acp-harness-client.test.registry.live=true`.
- The agent now sees the client as `spring-ai-acp-harness-client` in ACP `initialize`, as does
  an MCP authorization server registering it when `spring.application.name` is unset. State kept on
  disk keeps the former name so an upgrade finds it: the registry cache
  (`~/.spring-ai-acp/agents`), the `.spring-ai-acp-skill` marker, and the MCP sign-in file of an
  application without a `spring.application.name`. Such an application's console does take the
  new name, for its title and for its input history, which therefore starts afresh.
- Every type named for the agent now says **`AcpAgent`**, so that it no longer reads as one of
  Spring AI's own agent types beside it: `AgentClient` becomes `AcpAgentClient` (and its nested
  `AgentResponse` and `AgentStream`, `AcpAgentResponse` and `AcpAgentStream`),
  `AgentSession`/`AgentSessions` become
  `AcpAgentSession`/`AcpAgentSessions`, `AgentEvent` becomes `AcpAgentEvent`, and likewise
  `AcpAgentOptions`, `AcpAgentSettings`, `AcpAgentInfo`, `AcpAgentNotice`, `AcpAgentExecutor`,
  `AcpAgentClientException`, `UnsupportedAcpAgentOperationException` and
  `UnsupportedAcpAgentOptionException`. The adapter SPI follows (`AcpAgentRuntime`,
  `AcpAgentRuntimeProvider`, `AcpAgentLaunchSpec`, `AcpAgentEnvironment`), as does the test kit
  (`AcpAgentRuntimeContract`, `AcpAgentProbe`, `ScriptedAcpAgent`, `LiveAcpAgents`) and every
  internal type. The rule is mechanical, so replacing each `\bAgent…\b` type name with its
  `AcpAgent…` spelling migrates an application; packages, bean names, configuration properties
  and the standalone configuration file are unchanged. Two exceptions: the transport for a supervised served agent,
  `WebSocketAgentTransport`, becomes `SupervisedWebSocketTransport`, since the SDK's
  `*AcpAgentTransport` names are for the agent's side of the connection; and `AcpAgentSession`
  shares its simple name with the SDK's agent-side `com.agentclientprotocol.sdk.agent.AcpAgentSession`,
  a class an application using this library has no reason to import.
- **A standalone configuration file must now be imported with the `acp:` prefix**:
  `spring.config.import: optional:acp:agents.yaml`. A bare `optional:agents.yaml` is no longer
  claimed by name, because Boot asks this library's resolver before its own, and claiming the
  name took the file from any other library that reads an `agents.yaml`. Without the prefix
  Boot now loads the file as ordinary configuration, so its keys miss `spring.acp` and are
  silently ignored: add `acp:` to the import.

### Fixed

- `spring-ai-acp-harness-client-mcp-oauth`: a sign-in that had lapsed — its refresh token no
  longer honoured — was never cleared, so the user was never asked to sign in again and every
  session after failed to load the server (with goose, "discover and legacy initialize both failed"). The authorization
  server behind the Tanzu MCP gateway refuses such a refresh with a 401, which Spring Security
  reads as `invalid_token_response` instead of `invalid_grant`; an OAuth error in a 401 from the
  token endpoint is now read as what it says.
- `spring-ai-acp-harness-client-mcp-oauth`: an expired token is now refreshed as the session
  opens, so a refresh the server refuses leads straight to signing in again (a browser in
  `mode: local`, a redirect in `mode: web`) instead of failing the session's first request. A refresh that fails without a
  refusal, such as an authorization server that is down, still keeps the token for next time.

## [0.4.0] - 2026-10-04

### Changed

- ACP Java SDK 0.18.0, with its Jackson 3 JSON module (`acp-json-jackson3`). The SDK no longer
  carries a JSON implementation in `acp-core`, and this library now uses Jackson 3 throughout, as
  Spring Boot 4 and Spring AI 2 do. **Jackson 2 no longer arrives through Spring AI ACP**: an
  application that used `com.fasterxml.jackson.databind` without declaring it must now add it
  itself. Jackson's annotations (`com.fasterxml.jackson.annotation`) are unchanged.
- Spring Boot 4.1.1, which brings Jackson 3.1.5, the version the SDK is built against.

### Fixed

- With `goose serve`, an answer to the agent (a permission decision, a file read, a terminal
  result) could be dropped when it was sent at the same moment as a new request, leaving that
  turn waiting until it timed out. The SDK fixed the same race in its own WebSocket transport in
  0.18.0.
- With `goose serve`, a request in flight when the connection drops now fails at once instead of
  waiting out the request timeout, so the turn ends with an error straight away.

## [0.3.1] - 2026-10-01

### Added

- `auth: provided` for an MCP server whose credentials come from the application's own
  `McpCredentialsProvider`. Such a server may omit `url`: the provider supplies the upstream
  with `McpCredentials.routed(url, credentials)` when the session opens, as a credential broker
  that issues a token together with its endpoint does. A URL-less server the provider does not
  route is left out of that session instead of refusing it.
- A Tanzu AI Models (GenAI) service bound on Cloud Foundry becomes the provider with no
  configuration. Its OpenAI-compatible endpoint is used as `spring.acp.provider.base-url` and
  `api-key`, and when no `spring.acp.model` is set, the first `TOOLS`-capable model in its
  catalog is chosen.
  - An explicitly configured provider wins.
  - `spring.acp.tanzu-ai.enabled` and `service-name` control it.
- `CODEX_ACP_CLI_PATH` names a local codex-acp for the Codex runtime to launch in place of
  `npx`, as `GOOSE_CLI_PATH` and `OPENCODE_CLI_PATH` do for theirs. The Codex supply buildpack
  exports it. `spring.acp.runtimes.codex.command` still wins, and so does an explicit
  `package`, which asks for npx.
- Goose's `todo` list arrives as `AgentEvent.PlanUpdated`. Goose keeps its task list in a tool
  and sends no ACP `plan` update, so each `todo__todo_write` call is read as the agent's plan
  instead of being reported as a tool call. `AgentRuntime.planOf` is the hook any adapter can use
  for an agent that does the same.
- Helpers for runtime adapters, so their shared rules live in core:
  - `AgentEnvironment.layered` builds a launch environment in the order every adapter uses.
    Agent defaults come first, then provider credentials, then the tier-3 `env` block, which wins.
  - `Executables.fromEnvironment` reads an executable path from an environment variable such as
    `GOOSE_CLI_PATH`, and checks it at startup.
  - `AgentSettings.findModel()` returns the requested model, or empty when it is blank.

### Changed

- `AcpProperties` and its nested types are records, bound through their constructors. Code that
  reads them uses record accessors (`properties.model()`, `properties.pool().sessionTtl()`) in
  place of getters. Property names, defaults and metadata are unchanged, except that
  `spring.acp.protocol.max-version` now lists its default (`1`) in the metadata. A test that
  declared `new AcpProperties()` as a bean registers it with
  `@EnableConfigurationProperties(AcpProperties.class)` instead.

### Fixed

- OpenCode sessions no longer call MCP servers as another user, or through a closed session's
  route. OpenCode keeps one MCP client per server name for its whole process, replaced by each
  `session/new`, so every session used the route of the one opened last. A runtime now declares
  this with `AgentRuntime.mcpScope()` (`PROCESS` for OpenCode). The pool then keeps each such
  process to one principal at a time, restarting an idle process before it serves someone else,
  and `McpAccess` gives the principal one route shared by all of their sessions, held until the
  last closes. `spring.acp.pool.max-processes` caps how many users hold OpenCode sessions at once,
  and each costs a whole OpenCode process (about 650 MB); see "Processes, users and memory" in the
  user guide.

## [0.3.0] - 2026-09-24

Initial release as Spring AI ACP, under the `org.springaicommunity` groupId and the Apache
License 2.0.

### Agents and runtimes

- `AgentClient`, a fluent client that drives any Agent Client Protocol v1 coding agent and
  streams each turn as `AgentEvent`s, with exactly one terminal event per turn.
- Compiled runtime adapters for Goose, Codex (`codex-acp`) and OpenCode, selected by
  `spring.acp.runtime`, and `spring-ai-acp-boot-starter-registry`, which launches any agent the
  ACP registry publishes from a cached catalogue, with SHA-256-verified downloads.
- A supervised `goose serve` over WebSocket, as an alternative to stdio.
- ACP version negotiation; v2 is behind a feature flag and refused.

### Configuration

- Three configuration tiers: portable (`spring.acp.*`), negotiated (`model`, `mode` and
  `provider`, resolved against the options the agent advertises, with `on-unsupported` =
  fail/warn/ignore), and runtime-specific (`spring.acp.runtimes.<id>.*`).
- Bring-your-own OpenAI-compatible endpoints through `spring.acp.provider.base-url`, with the
  endpoint's own model listing deciding which models are valid.
- A standalone `agents.yaml`, loaded as Spring config data.

### Sessions, MCP and skills

- Capability-gated session list, load, resume and delete, with connection pooling and idle
  session sweeping.
- MCP servers declared per session, with credentials kept out of the agent: HTTP servers that
  need them are reached through a loopback proxy, one unguessable route per session.
- `spring-ai-acp-mcp-oauth`: per-user MCP-spec OAuth, redirecting through Spring Security in a
  web application or signing in through a loopback browser flow in a terminal one.
- Detection of MCP servers that goose fails to load, which ACP never reports on the wire,
  surfaced as `AgentClient.notices()` and acted on through `spring.acp.mcp.on-server-failure`.
- Skills installed from Git (optionally pinned to a commit) into the workspace.

### Permissions and the workspace

- Permission policies (`deny`, `allowlist`, `auto-approve` and `ask`), with `ask` answered by
  a person through a `PermissionPrompt`.
- A workspace jail that confines the agent's filesystem and terminal requests by real path.

### Integrations

- `AcpChatModel`, which publishes the agent as a Spring AI `ChatModel`.
- An opt-in HTTP endpoint, and the `AgentExecutor` facade.
- `spring-ai-acp-console`, a terminal chat over the application's agent for prototyping it.
- A Micrometer observation per turn and per tool call, and `AgentEvent.UsageUpdated`.

### Testing

- `spring-ai-acp-test`: `AgentRuntimeContract`, the cross-adapter contract test;
  `AgentProbe`, which gates live suites on a real session; and `ScriptedAgent`, a fake agent
  speaking raw JSON-RPC for wire-format tests. Live-agent suites are opt-in with
  `-Dspring-ai-acp.test.live=true`.
