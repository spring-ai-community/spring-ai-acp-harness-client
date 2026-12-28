# AGENTS.md

Guidance for AI coding agents (Claude Code, Goose, Codex, OpenCode, and others) working on this
repository. `CLAUDE.md` imports this file; keep project guidance here.

## What this is

`spring-ai-acp-harness-client`: a Spring Boot 4 / Java 21 library that drives any Agent Client Protocol (ACP)
coding agent (Goose, Codex, OpenCode, or any agent in the ACP registry) behind one API,
selected by `spring.ai.acp.harness.runtime`. Successor to the `java-wrapper` module of `../goose-buildpack`.
Built on the official `com.agentclientprotocol:acp-core` (pre-1.0, pinned exactly) with its
Jackson 3 JSON module, `acp-json-jackson3`; nothing here uses Jackson 2. Packaging the
agent binary is out of scope. `docs/` (MkDocs; pages in `mkdocs.yml`) is the reference; read the relevant page
before changing behaviour it documents.

## Build and test

Java 21 is required. Use the Maven wrapper:

```bash
./mvnw install                                  # build + all tests except the live-agent ones (also needed before running the sample)
./mvnw test                                     # all tests; live-agent suites are opt-in and skip by default
./mvnw test -Dspring-ai-acp-harness-client.test.live=true      # also run the live-agent suites (spends real tokens)
./mvnw -pl spring-ai-acp-harness-client test                                    # one module
./mvnw -pl spring-ai-acp-harness-client test -Dtest=ConfigResolverTests            # one class
./mvnw -pl spring-ai-acp-harness-client test -Dtest=ConfigResolverTests#someMethod # one method
./mvnw spring-javaformat:apply                  # format; the build fails on unformatted code
./mvnw -pl samples/smoke-app spring-boot:run -Dspring-boot.run.arguments=--spring.ai.acp.harness.runtime=codex   # goose|codex|opencode|gemini
```

- **Live-agent suites cost real tokens, so they are opt-in: `-Dspring-ai-acp-harness-client.test.live=true`**
  (`LiveAcpAgents`, honoured by `AcpHarnessProbe.isUsable`, which every live suite gates on). Without it
  nothing is probed and no agent is started. Run them when an adapter changes and before a
  release; `ScriptedAcpAgent`'s wire tests are the always-on gate against protocol regressions.
  They still skip per runtime when the agent is absent or has no credentials.
- Live contract tests pick the model via `-Dspring-ai-acp-harness-client.test.<runtimeId>.model=...`
  (otherwise `AcpHarnessProbe` chooses).
- Opt-in tests that download ~24 MB from the real registry:
  `-Dspring-ai-acp-harness-client.test.registry.live=true`.
- spring-javaformat validates every module in the `validate` phase, so run
  `./mvnw spring-javaformat:apply` after editing Java. JaCoCo writes coverage to
  `target/site/jacoco` during `verify`.
- **Nullness is enforced, not advisory.** Every package of a published module is `@NullMarked`
  (`package-info.java`) and NullAway runs as an Error Prone check on main code (`maven-compiler-plugin`
  in the root POM; `.mvn/jvm.config` opens the javac internals it needs). A possibly-null value
  passed, returned or stored where a non-null one is declared is a compile error. Tests are not
  checked. A new package needs its own `package-info.java`, or NullAway skips it silently.
  Build with an OpenJDK 21 such as Temurin, which CI uses: an Oracle JDK 21 build was seen to miss
  type-argument nullness from library class files (Reactor's `CompletableFuture<@Nullable T>`),
  so a build that passes there can still fail CI.

## Conventions

- Java uses tabs, not spaces, as spring-javaformat enforces.
- JSpecify nullness, Spring Framework 7 style: type-use `@Nullable` next to the type
  (`private @Nullable String x`, `AcpSchema.@Nullable StopReason`), never `Optional` on the API.
  Prefer a null check or a non-null default over `Objects.requireNonNull`; use the latter only where
  an invariant guarantees presence, and say which. `@SuppressWarnings("NullAway")` needs a comment
  saying why.
- Package-by-feature under `org.springaicommunity.acp.harness`: `client`, `session`, `turn`, `event`,
  `config`, `permission`, `mcp`, `workspace`, `process`, `transport`, `protocol`,
  `observation`, `executor`, `runtime`, `skill`, `negotiation`. Only `client` and the deprecated
  `executor` may import `client` (`PackageDependencyTests`); a type two packages share goes below it.
- Core and application code must not name a specific agent; vendor knowledge lives only in its
  runtime adapter under `spring-ai-acp-harness-client-runtime-*`.
- SAAHC (pronounced "sock") is the project's short name in prose only, never in an artifact,
  package, property, type or Maven `<name>`. In user-facing docs, a page's first mention is
  "Spring AI ACP Harness Client (SAAHC)" and later ones are "SAAHC", since readers land on any
  page from search. A page that names the project once keeps the full name, without the acronym.

## Architecture

Naming: this library creates no agent; it configures an existing agent *harness* (Goose, Codex,
OpenCode, a registry agent), launches or attaches to it, and talks to it over ACP. So every type is
`AcpHarness…` (`AcpHarnessClient`, `AcpHarnessRuntime`, `AcpHarnessSession`, `AcpHarnessEvent`),
never `AcpAgent…`, which is the ACP SDK's own prefix. The exceptions are test doubles that play the
ACP agent role on the wire (`ScriptedAcpAgent`, `LiveAcpAgents`). In prose, "the agent" is the
running program, as ACP calls it.

Folder layout: `runtimes/`, `auto-configurations/`, `starters/` and `integrations/` (ai, console,
mcp-oauth) hold the modules described below; core, test support and `samples/` stay at the root.
Every nested module names its parent with `<relativePath>../../pom.xml</relativePath>`.

Module dependency shape: `AcpHarnessClient` API → `AcpHarnessClientPool` → `spring-ai-acp-harness-client` →
`acp-core` SDK → agent subprocess (stdio) or supervised `goose serve` (our own
`SupervisedWebSocketTransport`).

- **spring-ai-acp-harness-client**: `client` (fluent `AcpHarnessClient`, pool), `session` (optional session
  ops, gated by capability), `turn` + `event` (demultiplexing session updates into
  `AcpHarnessEvent`; exactly one terminal event per turn), `config` (settings), `negotiation` (`ConfigResolver`),
  `permission`, `mcp` (credential-holding loopback proxy), `workspace` (jail for fs/terminal),
  `process`, `protocol` (version negotiation), `observation`, `executor` (legacy
  `GooseExecutor`-shaped facade), `skill` (installs configured skills into the workspace).
- **Runtime adapters** (`spring-ai-acp-harness-client-runtime-goose|codex|opencode`) implement the
  `AcpHarnessRuntime` SPI (launch spec, provisioning, candidate option ids).
  `spring-ai-acp-harness-client-runtime-registry` implements `AcpHarnessRuntimeProvider`: launches any registry
  agent from catalogue data with SHA-256-verified downloads. A compiled adapter always wins
  over the registry for the same id. Last, an id neither knows whose tier-3 block names a
  `command` runs as core's `CommandAcpHarnessRuntime` (same generic behaviour as a registry agent).
  `runtimes.<id>.command` works for every runtime; for a registry agent it replaces only the
  launcher (`npx`/`uvx`/download), keeping the registry's args.
- **spring-ai-acp-harness-client-boot-autoconfigure / starters**: `spring-ai-acp-harness-client-boot-starter` carries no
  agent; `spring-ai-acp-harness-client-boot-starter-{goose,codex,opencode,registry}` each add one.
  `spring.ai.acp.harness.runtime` has no default (unset = the only adapter on the classpath).
  `AcpProperties` binding, a standalone file imported as `acp:<path>` via a `ConfigData`
  loader (the prefix only: a bare file name is never claimed from other libraries), optional HTTP
  controller, registry/observation/ChatModel configs.
- **spring-ai-acp-harness-client-mcp-oauth**: per-user MCP-spec OAuth (`auth: oauth` on a server), with its own
  auto-configuration so Spring Security stays out of apps that don't add it.
- **spring-ai-acp-harness-client-console**: terminal chat over the application's `AcpHarnessClient` (JLine 3), with
  its own auto-configuration; also the `PermissionPrompt` behind `permissions.policy: ask`.
- **spring-ai-acp-harness-client-chatmodel**: `AcpChatModel` adapter (a named session sends only unheard messages;
  unnamed sends full history).
- **spring-ai-acp-harness-client-agent**: `AcpHarnessAgent`, a Spring AI Agent (incubating, pinned exactly)
  over the client. No auto-configuration.
- **spring-ai-acp-harness-client-test**: `AcpHarnessRuntimeContract` (the real definition of the abstraction,
  extended once per adapter), `AcpHarnessProbe` (gates suites on a real session, not `--version`),
  `ScriptedAcpAgent` (fake agent speaking raw JSON-RPC over the SDK's in-memory transport).

### Design notes beside the code

The non-obvious design points of a module are in that module's own `AGENTS.md` (Claude Code reads
it through the `CLAUDE.md` beside it): read it before changing the module. Two apply everywhere:

- **Three config tiers**: portable (`spring.ai.acp.harness.*`), negotiated (`model`/`mode`/`provider`,
  resolved against options the agent advertised; `on-unsupported` = fail/warn/ignore),
  runtime-specific (`spring.ai.acp.harness.runtimes.<id>.*`). The resolver reads before writing and never
  sends a value the agent didn't advertise, because e.g. goose accepts unknown model ids and
  fails later inside the turn. Adapters supply candidate option-id spellings; core matches
  values across them.
- **acp-core gaps are worked around, not suppressed.** They are wire-format gaps invisible to
  mocks, hence `ScriptedAcpAgent` wire tests. (0.80.0 closed the ones that started this:
  `configOptions` dropped from session responses, update kinds with no record, and the provider
  id spelled `id`.) Each workaround is commented where it lives; keep it that way, since there
  is no separate list. acp-core's value types (`StopReason`, `ToolCallStatus`,
  `PermissionOptionKind`, …) are open records: compare with `equals`, switch on `value()`.

Where the rest live:

- `spring-ai-acp-harness-client/`: BYO endpoint, MCP credentials and silent server failures,
  process-scoped MCP, permission policies, cancelled turns, plans, subagent and unprompted text,
  multi-message answers.
- `runtimes/spring-ai-acp-harness-client-runtime-goose/`, `…-codex/`: each agent's own quirks.
- `integrations/spring-ai-acp-harness-client-{console,mcp-oauth,agent}/`: those modules' internals.

## Testing conventions

- Contract tests (`*ContractTests` per runtime module) assert only what ACP standardizes;
  never assert a model name, tool name or agent phrasing. Skip (don't fail) where an agent
  legitimately lacks an optional capability.
- Registry tests use fake agents (tiny shell scripts) via a `file:` registry, not real
  downloads.
- Tests that create git commits must disable signing (`-c commit.gpgsign=false`), so a
  developer's own signing setup cannot hang the suite.
- Keep the always-on suite deterministic and free of network access to real agents.

## Pull requests

- Sign every commit and keep history linear; rebase instead of adding merge commits.
- Direct changes to `main` are not accepted; submit a pull request.
- Confirm your contribution is compatible with the Apache License 2.0.
