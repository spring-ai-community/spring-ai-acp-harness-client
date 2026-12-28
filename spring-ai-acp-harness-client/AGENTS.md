# AGENTS.md: spring-ai-acp-harness-client (core)

Non-obvious design points of the core library. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

- **A BYO endpoint overrides the advertised model list.** The resolver otherwise sends only what the
  agent advertised (see "Three config tiers" in `/AGENTS.md`). With `spring.ai.acp.harness.provider.base-url` set, the agent's
  advertised model list is neither authoritative nor even stable (goose refreshes it from the
  endpoint *after* the provider is set), so the endpoint's own `/models` listing decides and an
  unadvertised model is sent anyway (`Mechanism.ENDPOINT`). `base-url` is canonicalised to end
  at the version segment; each adapter derives its vendor spelling from that. Model only — not
  mode or provider. See "Bring your own endpoint" in `docs/configuration/models.md`.
- **An MCP server the agent cannot load is reported nowhere on the wire.** `session/new`
  succeeds, no `session/update` arrives, and goose writes nothing to stdout or stderr — only to
  its own log file. Hence `AcpHarnessRuntime.logDirectory`/`noticeOf` (declarations;
  `AcpHarnessLogWatcher` does the reading), `AcpHarnessClient.notices()`, and
  `spring.ai.acp.harness.mcp.on-server-failure`. Goose-only, and only for an agent this client started.
  `tools/mcp-silence-check.py` re-measures it after a goose upgrade. See "When a server fails to
  load" in `docs/configuration/mcp-servers.md`.
- **MCP credentials never reach the agent.** An `McpCredentialsProvider` routes the HTTP
  servers it answers for through a loopback proxy (`core/mcp`), one unguessable path per
  session, asking for headers on every request so expiring tokens refresh mid-session. Routes
  are released by `SessionRegistry` whenever it forgets a session. A named session belongs to
  its `SessionPrincipal` (`SessionOwnershipException` otherwise); the resolver is read on the
  caller's thread, never on subscription. An agent's MCP interop workarounds are
  `McpRequestFilter`s its adapter returns from `mcpRequestFilters` (goose: opt-in
  `mcp.answer-discover`), never code in core. See "Credentials the agent never sees" in
  `docs/configuration/mcp-servers.md`.
- **Some agents share MCP servers across their sessions.** OpenCode keeps one MCP client per
  server name for the process and each `session/new` replaces it, so every session would call
  through the newest session's route: another user's, or a closed one's.
  `AcpHarnessRuntime.mcpScope()` = `PROCESS` makes `AcpHarnessClientPool` keep a process to one principal
  (restarting an idle one before handing it to another) and `McpAccess` give that principal one
  reference-counted route. `max-processes` is then the concurrent-user cap.
- **`permissions.policy: ask` blocks on a person.** `PermissionPolicy.decide(request, toolName)`
  is what the client calls (the 2-arg form is the rule-only default), on `boundedElastic` so
  the transport's inbound thread keeps delivering the turn. `ask` without a `PermissionPrompt`
  bean fails at startup. A turn that ends early withdraws its open questions
  (`PendingPermissions`): the agent is answered `cancelled`, as ACP requires, the prompt's
  thread is interrupted, and a late answer is discarded.
- **A tool's name never comes from `rawInput`.** Those are the call's arguments, so the model could
  pick the name `allowlist` sees. `AcpHarnessRuntime.toolNameOf` reads ACP's `name` (goose: `_meta`),
  and `AnnouncedToolCalls` first fills in what a permission request left out from the `tool_call` of
  the same id: goose 1.64 names the tool only there. Confirmed live against 1.64.0.
- **A cancelled or timed-out turn keeps its session until the agent answers the prompt.** ACP
  lets the agent send updates after `session/cancel` until then, and goose, Codex and OpenCode
  all do. `AcpHarnessTurn` drops them and releases the router registration and the turn permit
  only on that answer, or after `CANCEL_GRACE`. It owns the permit's release for that reason;
  callers acquire it and must not release it around the turn.
- **`permissions.policy: deny` does not stop an agent writing files.** Combine with an agent
  mode that asks first (`mode: plan`). Workspace jail confines fs/terminal requests by real
  path (symlinks followed), not just `normalize()`.
- **A plan kept in a tool is reported as the plan.** Goose sends no ACP `plan`; its `todo`
  extension's `todo__todo_write` tool call carries the whole list as markdown. `AcpHarnessRuntime.planOf`
  recognises such a call (by `_meta`, never the title) and `AcpHarnessTurn` emits `PlanUpdated` in its
  place, dropping the call's updates. Goose's parser is `TodoPlan`, pinned by a captured 1.52.0
  `tool_call`.
- **A subagent's words are not the answer.** OpenCode (2.2.7, 2.3.0) streams a subagent's message
  and thought chunks on the parent session, marked only by `_meta["opencode/child-session"]`.
  `AcpHarnessRuntime.writtenBySubagent` recognises them and `AcpHarnessTurn` drops them, so they are
  not appended to the agent's answer; the subagent's tool calls are still reported. Pinned by
  `SubagentChunkTests`' captured 2.2.7 updates. The live contract suite starts no subagent, so it
  would not notice a regression.
- **An agent may speak between turns.** OpenCode 2.3.0 runs subagents in the background and,
  when one finishes after the turn ended, replies in the session unprompted: chunks with no
  `usage_update` and no end signal. `SessionUpdateRouter.whenNoTurn` hands such updates to
  `DefaultAcpHarnessClient`, which maps them with the same `UpdateMapping` a turn uses (one per
  session) and emits them on the session's hot `unprompted` flux; `AcpHarnessClient.unprompted(name)`
  exposes it, owner-checked like a turn. Never terminal, so consumers wait for a pause
  (the console buffers until 800 ms of quiet). Wire-tested with `ScriptedAcpAgent.speak`.
- **An answer can be several messages.** goose, Codex and OpenCode say what they are about to
  do, run a tool, then answer in a new message, with no whitespace between the two.
  `UpdateMapping` starts each later message's first `Text`/`Thought` with a blank line, at a
  change of ACP `messageId` (all three send one) or, without ids, where text resumes after a
  tool call. Every consumer that joins text relies on this; none adds its own separator.
- Optional session operations throw `UnsupportedAcpHarnessOperationException` naming the ACP method
  rather than failing on the wire.
- ACP v2 is gated behind a flag and refused; target v1.
