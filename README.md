# spring-ai-acp-harness-client

<img src="docs/images/logo.svg" alt="SAAHC logo: a green leaf with circuit veins, joined to three agent nodes on a ring, on a dark circle" width="120" align="right">

[![CI](https://github.com/spring-ai-community/spring-ai-acp-harness-client/actions/workflows/ci.yml/badge.svg)](https://github.com/spring-ai-community/spring-ai-acp-harness-client/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21%2B-orange.svg)](https://adoptium.net/temurin/releases/?version=21)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.x-6DB33F.svg)](https://docs.spring.io/spring-boot/)
[![Spring AI](https://img.shields.io/badge/Spring%20AI-2.x-6DB33F.svg)](https://docs.spring.io/spring-ai/reference/)

**Documentation:** https://spring-ai-community.github.io/spring-ai-acp-harness-client/latest-snapshot/

Spring AI ACP Harness Client (SAAHC, pronounced "sock") is a Spring library that talks to
**any** [Agent Client Protocol](https://agentclientprotocol.com) coding agent — Goose, Codex,
OpenCode, and others — behind one programming model and one configuration surface.

- configuration carries options that work across **all** runtimes, plus a per-runtime escape hatch;
- application code always uses the same abstracted interface;
- the agent on the backend is swapped by changing one property.

A *harness* is the coding agent runtime you drive; `AcpHarnessClient` is your application's client for it.

```yaml
spring:
  ai:
    acp:
      harness:
        runtime: goose      # ← change to codex or opencode; nothing else moves
        model: gpt-5.4-mini # a request, not an assignment; see on-unsupported
```

```java
String out = acpHarnessClient.prompt()
        .session("review-123")
        .user("Inspect this change")
        .call().content();

Flux<AcpHarnessEvent> events = acpHarnessClient.prompt()
        .user("Now focus on security")
        .stream().events();     // Text, Thought, ToolCallStarted, PlanUpdated, Completed…
```

## Choosing an agent

Releases are on Maven Central:

```xml
<dependency>
    <groupId>org.springaicommunity</groupId>
    <artifactId>spring-ai-acp-harness-client-boot-starter-goose</artifactId>
    <version>0.10.0</version>
</dependency>
```

Add one runtime starter. Each brings `spring-ai-acp-harness-client-boot-starter` (core and auto-configuration, no
agent) plus one adapter:

| Starter | Agent |
| --- | --- |
| `spring-ai-acp-harness-client-boot-starter-goose` | Goose |
| `spring-ai-acp-harness-client-boot-starter-codex` | Codex (`codex-acp`) |
| `spring-ai-acp-harness-client-boot-starter-opencode` | OpenCode |
| `spring-ai-acp-harness-client-boot-starter-registry` | Any agent the ACP registry publishes, named by `spring.ai.acp.harness.runtime` |

With exactly one adapter on the classpath, `spring.ai.acp.harness.runtime` can be left out. There is no default
agent: with several adapters, or only the registry, it must be set, and startup fails naming the
choices until it is.

## Status

**All four milestones are done.** One unchanged application runs against goose 1.64.0, codex-acp
2.18.0 and opencode 2.6.7 with `spring.ai.acp.harness.runtime` as the only difference — the completion test,
and the reason the abstraction is worth having. Since M4 it also runs against Gemini CLI, which this
library has never had a line of code about: no adapter, just a catalogue entry.

736 tests: 683 run anywhere (including 73 against a scripted agent speaking raw JSON-RPC over an
in-memory transport), 51 drive real agents, are opt-in, and skip themselves when one is not usable
here, and 2 download a real agent from the real registry and are opt-in. Of the live ones, 48 are the
same 16 assertions run against each adapter: `AcpHarnessRuntimeContract`, which is the actual definition of the
abstraction, since an interface alone cannot stop three adapters behaving differently enough that an
application cannot move between them.

M3 added session list/load/resume/delete (capability-gated, because no two agents implement the
same set), a workspace jail for the filesystem and terminal methods, connection pooling with idle
session sweeping, a supervised `goose serve` over WebSocket, a standalone `agents.yaml`, an opt-in
HTTP endpoint, and an `AcpHarnessExecutor` facade with the old `GooseExecutor` signatures
(deprecated since 0.10.0).

M4 added the registry-driven runtime with SHA-256-verified downloads, `AcpChatModel` for Spring AI,
a Micrometer observation per turn and per tool call, `AcpHarnessEvent.UsageUpdated`, and real ACP version
negotiation behind a feature flag.

The [reference documentation](https://spring-ai-community.github.io/spring-ai-acp-harness-client/latest-snapshot/)
(sources in [`docs/`](docs/)) covers the client API, the runtimes, how to configure the agent, the
integrations and every configuration property. What each release contains is in the
[changelog](CHANGELOG.md).

## Requirements

| Technology | Supported version |
| --- | --- |
| Java | 21 or later |
| Spring Boot | 4.1.x |
| Spring AI | 2.x |
| Maven | Maven Wrapper included |

Spring Boot 3.x is not a supported target for this project.

## Try it

```bash
./mvnw install
./mvnw -pl samples/smoke-app spring-boot:run
./mvnw -pl samples/smoke-app spring-boot:run -Dspring-boot.run.arguments=--spring.ai.acp.harness.runtime=codex
./mvnw -pl samples/smoke-app spring-boot:run -Dspring-boot.run.arguments=--spring.ai.acp.harness.runtime=opencode
```

Needs the corresponding agent installed and authenticated: `goose` or `opencode` on the PATH, or
`npx` for the Codex adapter. Nothing in the sample's Java names an agent.

A fourth run needs nothing installed at all, because the agent is fetched from the ACP registry,
verified against its published SHA-256 and launched:

```bash
./mvnw -pl samples/smoke-app spring-boot:run -Dspring-boot.run.arguments=--spring.ai.acp.harness.runtime=gemini
```

## A caveat worth reading before you rely on it

`permissions.policy: deny` does **not** stop an agent from writing files. Declaring
`fs.writeTextFile: false` only declines to lend the agent *the client's* filesystem; measured against
all three agents, each one creates a file in its default mode with **zero** permission requests.

The mode decides whether the question gets asked; the policy decides the answer. Set both:

```yaml
spring:
  ai:
    acp:
      harness:
        mode: plan          # goose calls its equivalent "approve"
        permissions:
          policy: deny
```

With that, goose asks twice, is refused twice, and writes nothing. See
[Permissions and the Workspace](docs/configuration/permissions.md).

M3 closed the half of this that *is* the client's: when `spring.ai.acp.harness.filesystem` or
`spring.ai.acp.harness.terminal` is turned on, every path the agent asks this client to touch is confined to
the workspace by real path, symlinks followed — because `Path.normalize()` stops `..` and stops
nothing else, and an agent can plant a symlink with one tool call. What remains outside any
client's reach is the agent's *own* file access, which is the operating system's to restrict.

## Why this is feasible

- The `java-wrapper` in `goose-buildpack` is **already an ACP v1 client**; only its process
  supervisor is Goose-specific. This is a generalization, not a rewrite.
- An official Java SDK exists — `com.agentclientprotocol:acp-core` (Java 17+, Reactor, stdio and
  WebSocket transports) — whose design mirrors the MCP Java SDK, so Spring Boot autoconfiguration
  on top is idiomatic. Seven gaps in it are worked around and documented rather than suppressed.
- The [ACP registry](https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json) publishes
  per-agent launch metadata, so runtimes with no hand-written adapter can be launched from data —
  which M4 turned from a claim into `spring.ai.acp.harness.runtime: gemini`.

## The interesting problem

ACP standardizes the *conversation*, not the *provisioning*. So configuration comes in three tiers:

| Tier | Where | Example |
| --- | --- | --- |
| **Portable** | `spring.ai.acp.harness.*` | `workspace`, `mcp-servers`, `skills`, `permissions`, `timeout` |
| **Negotiated** | resolved against what the agent advertises | `model`, `mode`, `provider` |
| **Runtime-specific** | `spring.ai.acp.harness.runtimes.<id>.*` | Goose `builtins`, Codex `config-toml`, OpenCode `config` |

The negotiated tier is the crux: `session/set_config_option` is a standard method, but its option
IDs and values are agent-declared, so `model:` is a request rather than an assignment.
`on-unsupported` (`fail` / `warn` / `ignore`) decides what happens when a runtime cannot honor one,
and `AcpHarnessSession.configuration()` reports what actually took effect.

Two things that tier turned out to require, both measured rather than guessed:

- **Read before you write.** goose 1.51 *accepts* a model id it has never heard of and fails seconds
  later inside the turn, where the provider's 404 arrives as agent prose. So the resolver matches the
  request against the options the agent advertised and never sends a call it expects to be refused —
  which meant recovering a field the ACP Java SDK drops from `session/new`.
- **One value, several vendor spellings.** `plan` is a value of OpenCode's `mode` and of Codex's
  `collaboration_mode`; `gpt-5.4-mini` is `openai/gpt-5.4-mini` on OpenCode. An adapter supplies
  candidate option ids and the core matches values across the spellings, so one property means one
  thing.

And one place where reading first is exactly wrong:

- **Your own endpoint, your own models.** Point `spring.ai.acp.harness.provider.base-url` at a gateway or a
  model server you run, and the agent's built-in catalogue stops being evidence — goose advertises
  ~32 OpenAI ids and repopulates them from the endpoint *after* the provider is set, so the same
  model was refused by two sessions and accepted by a third seconds later. With a `base-url` set, the
  endpoint's own `/models` listing decides and the model is applied whether or not the agent
  advertised it. Four properties, no runtime-specific block:

```yaml
spring:
  ai:
    acp:
      harness:
        runtime: goose
        model: deepseek-ai/DeepSeek-V4-Flash-0731
        provider:
          id: openai
          api-type: openai
          base-url: https://gateway.example.com/team-x/openai
          api-key: ${GENAI_API_KEY}
```

## What each agent can actually do with a session

Every optional session method is gated on a capability, and the three runtimes disagree — which is
why `sessions().supports(...)` is part of the API rather than a convenience:

| | `list` | `load` | `resume` | `delete` | `close` | `fork` |
| --- | --- | --- | --- | --- | --- | --- |
| goose 1.64.0 | yes | yes | **no** | yes | yes | yes |
| codex-acp 2.18.0 | yes | yes | yes | yes | yes | yes |
| opencode 2.6.7 | yes | yes | yes | yes | yes | yes |

```java
if (acpHarnessClient.sessions().supports(Operation.LOAD)) {
    acpHarnessClient.sessions().load("review-123", storedId);   // same conversation, not a new one
}
```

An operation the agent never advertised throws `UnsupportedAcpHarnessOperationException` naming the ACP
method, rather than failing on the wire with a code the caller has to interpret.

## An agent nobody wrote an adapter for

Set `spring.ai.acp.harness.runtime` to any agent the ACP registry publishes, add
`spring-ai-acp-harness-client-boot-starter-registry`, and the agent is resolved from a cached catalogue snapshot,
downloaded, checked against its published SHA-256 and launched:

```
No adapter claims runtime 'gemini'; it was resolved from a runtime provider
Connected to gemini-cli 0.60.0 over ACP v1
```

A compiled adapter always wins for the same agent, because an adapter knows things a catalogue does
not: where goose hides a tool name, that its provider option has no category, how to run it as a
served sidecar. The generic runtime has none of that and does not pretend to — it provisions nothing,
never guesses a tool name from a human-readable title, and reaches the negotiated tier only through
what ACP actually standardizes.

`require-checksum` is on by default, which makes 9 of the registry's 19 binary agents need one more
line of configuration. That is deliberate: this downloads an executable and runs it in a process
holding your model credentials.

## As a Spring AI `ChatModel`

```java
ChatResponse response = chatModel.call(new Prompt("Review the pending changes",
        AcpChatOptions.builder().session("review-123").mode("plan").build()));
```

Add `spring-ai-acp-harness-client-chatmodel` and the agent appears wherever a Spring AI application already looks for
a model. It is an adapter rather than a wrapper, because the two models disagree about who owns the
conversation: a chat completion is stateless and resends the history every call, while an ACP session
holds it — along with a file tree, a plan and tool results no message list can carry. So a named
session sends only what the agent has not heard yet, and an unnamed one sends everything. Use one
memory or the other, not both.

## As a Spring AI Agent

```java
Agent<String, String> coder = AcpHarnessAgent.builder(client).name("coder").build();
Agent<String, String> reviewer = AcpHarnessAgent.builder(client).options(o -> o.mode("plan")).build();

Graph<String, String> graph = Graph.sequence(AgentNodes.subAgent("code", coder))
        .then(AgentNodes.subAgent("review", reviewer))
        .build();
```

Add `spring-ai-acp-harness-client-agent` and an ACP agent becomes a
[Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent): a graph node, a subagent,
a parallel branch or a tool. Each invocation is one turn; text streams as model frames, and the rest of
what the agent does arrives as events. See [Spring AI Agent](docs/integrations/spring-ai-agent.md).

## MCP servers that need each user's own sign-in

Add `spring-ai-acp-harness-client-mcp-oauth`, mark the server, and add one line to your `SecurityFilterChain`:

```yaml
spring:
  ai:
    acp:
      harness:
        mcp-servers:
          - name: finops-mcp
            url: https://gateway.example.com/finops-mcp/mcp
            auth: oauth
```

```java
http.with(McpClientOAuth2Configurer.mcpClientOAuth2(), mcp -> mcp.cimd(false));
```

The first time a signed-in user needs the server, they are redirected to its authorization server;
after that their token is refreshed as needed. A terminal application sets
`spring.ai.acp.harness.mcp.oauth.mode: local` instead and needs no filter chain: the first run opens a browser
for each server, and the sign-ins are kept in `~/.config/<spring.application.name>/`. The agent never sees it: HTTP MCP servers with
credentials are reached through a loopback proxy, one unguessable route per session. See
[Credentials the agent never sees](docs/configuration/mcp-servers.md#credentials-the-agent-never-sees).

## A terminal chat, for prototyping the agent

Add `spring-ai-acp-harness-client-console` and run the application from a terminal: it becomes a chat with its agent.
There is no code to write. Turns stream as they happen, with tool calls, plans and failures shown as
they occur. It has line editing and history, and Ctrl-C cancels a turn without ending the
conversation. `/new`, `/sessions` and `/resume` manage conversations, where the agent supports them.
It is meant for the stage where the agent itself is being designed: its `AGENTS.md`, its skills, its
MCP servers.

```yaml
spring:
  ai:
    acp:
      harness:
        console:
          title: Capacity & Cost Agent
          greeting: Ask about your capacity and cost findings.
        permissions:
          policy: ask     # put each of the agent's permission requests to the person at the keyboard
```

It starts only when the process is attached to an interactive terminal, so the module can stay on
the classpath of an application that is also tested and deployed. When the user leaves, it closes
the application.

## Metrics and traces

With Micrometer on the classpath, every turn and every tool call becomes an observation — a timer,
and a span parented to whatever the caller was already in:

```
spring.ai.acp.harness.turn{spring.ai.kind=acp_harness_turn, spring.ai.acp.harness.runtime=goose, gen_ai.response.model=gpt-5.6-terra, spring.ai.acp.harness.session.kind=named, spring.ai.acp.harness.outcome=END_TURN}
spring.ai.acp.harness.tool.call{spring.ai.kind=acp_harness_tool_call, spring.ai.acp.harness.runtime=goose, spring.ai.acp.harness.tool.kind=READ, spring.ai.acp.harness.tool.status=COMPLETED}
```

The names follow Spring AI's own: `spring.ai.kind` is the tag on its chat client, advisor, tool call and
vector store observations, and `gen_ai.response.model` the key its chat models tag the model with, so one
dashboard covers both. `gen_ai.response.model` is the model the session is **really** using, not the one
that was requested — which with `on-unsupported: warn` is not the same thing, and is the whole reason to
tag it.

## Scope

Library and configuration only. Packaging the agent binary — buildpack, container image, or
sidecar — is deliberately out of scope; the runtime may live anywhere the JVM can launch or reach
it.

## License

SAAHC is available under the [Apache License 2.0](LICENSE).
