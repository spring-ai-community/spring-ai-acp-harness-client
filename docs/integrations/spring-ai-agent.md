# Spring AI Agent

[Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent) composes agents: graphs of subagents, parallel branches, agents as tools, checkpoints and A2A. Add `spring-ai-acp-harness-client-agent` and an ACP coding agent becomes one of them. `AcpHarnessAgent` is a Spring AI `Agent<I, O>` whose every invocation is one ACP turn:

```java
Agent<String, String> coder = AcpHarnessAgent.builder(client)
        .name("coder")
        .description("Makes the change in the workspace")
        .build();

Agent<String, String> reviewer = AcpHarnessAgent.builder(client)
        .instructions("You review changes; you do not make them")
        .options(o -> o.mode("plan"))
        .build();

Graph<String, String> graph = Graph.sequence(AgentNodes.subAgent("code", coder))
        .transform(summary -> "Review the change just made")
        .then(AgentNodes.subAgent("review", reviewer))
        .build();

String verdict = GraphAgent.builder(graph).build().result("Add input validation to the signup form").output();
```

!!! warning "Incubating on both sides"
    Spring AI Agent is experimental until it merges into Spring AI 3.0, so this module pins it exactly (0.8.0) and its API can change with it.

## What the agent is sent

A run carries its conversation, and a subagent started with the default `DELEGATED` propagation gets a copy of its parent's, other agents' answers included. An ACP session keeps a conversation of its own. `sessionMode` decides how the two meet:

| `sessionMode` | ACP session | Sent each turn |
| --- | --- | --- |
| `EPHEMERAL` (default) | A throwaway one per invocation | The instructions, the whole conversation of the run with role labels, then the input |
| `NAMED` | One per agent, run session id and context path, kept across invocations and across runs of the same session id | Only what the session has not heard: the messages after its own last answer |

Either way the input is added to the conversation as a user message and the answer as an assistant message, so a parent receives the exchange and a `SessionFeature` keeps it. A `NAMED` session the client no longer has, after an idle eviction or a restart, is sent everything again.

Parallel branches run in separate named sessions, so they do not wait for each other.

## Types

A `String` input is sent as is; any other input is sent as JSON, or as the text an `inputMapper(..)` writes. A `String` output is the agent's answer. Any other output type is asked for with a JSON schema and read from the answer. Agents often say what they are about to do first, in the same message or in an earlier one, so when the whole answer is not the type it is read from the answer's last fenced block, or else from JSON that starts after a blank line, the earliest that parses. Line breaks left unescaped inside a string are accepted. An answer that does not parse fails the run.

```java
Agent<Ticket, List<Finding>> triage = AcpHarnessAgent.builder(client,
        ParameterizedTypeReference.forType(Ticket.class), new ParameterizedTypeReference<List<Finding>>() {})
        .build();
```

## Events

`AgentRun#events()` streams an ACP agent the way it streams a model: text and thoughts arrive as `ModelFrameEvent`s (`TextDelta`, `ReasoningDelta`, then the complete frames). Tool calls, plans, usage, and mode changes arrive as `AcpHarnessAgentEvent`s, which wrap the client's own `AcpHarnessEvent`. They are not `ToolCallStartedEvent`s: those are tools the framework runs, through its interceptors, while the agent runs its own tools under the client's [permission policy](../configuration/permissions.md). A listener written against `ToolListener` therefore misses them; Spring AI Agent has no event yet for tool calls an agent runs itself, and [spring-ai-agent#27](https://github.com/spring-projects-experimental/spring-ai-agent/issues/27) proposes one.

### Sending them on

To show an ACP agent at work outside the process, in a browser or to the client of an A2A server, encode its events with `AcpHarnessAgentEventCodec`. An event becomes a type (`acp.tool-call.started`, `acp.tool-call.updated`, `acp.plan`, `acp.usage`, `acp.mode`) and a map of JSON values, which any JSON library writes and which fits a data part of an A2A message as it is:

```java
AcpHarnessAgentEventCodec codec = new AcpHarnessAgentEventCodec();

try (AgentRun<String> run = agent.run(input)) {
    Source<AgentEvent> events = run.events();
    while (events.receiveNext()) {
        if (events.next() instanceof AcpHarnessAgentEvent event
                && codec.encode(event) instanceof AcpHarnessAgentEventCodec.Encoded encoded) {
            send(encoded.type(), encoded.data());   // e.g. as a server-sent event
        }
    }
}
```

`codec.decode(type, data, path)` reads one back, with the path where the reader puts it. Text and thoughts are not encoded: send the `ModelFrameEvent`s for those. Neither are a tool call's content (diffs, terminal output, which can be large), configuration changes or the turn's end. Each event carries `v`, the version of the encoding, and `runtime`. The version changes only when an existing field changes meaning, and `decode` answers `null` for a type or version it does not read, so an older reader skips what a newer writer adds. The fields of each type are listed in the class's Javadoc.

### Usage

`AgentRunResult#usage()` does not count an ACP agent yet. goose, Codex and OpenCode send each turn's token counts in the `session/prompt` response, an unstable part of ACP, but the ACP Java SDK does not read them. The `UsageUpdated` event carries what it does read: the context window and, from goose and OpenCode, the session's cost so far.

## Whose turn it is

Set the `AcpHarnessAgent.PRINCIPAL` attribute to run turns for a user, so that a named session is theirs and [MCP credentials](../configuration/mcp-servers.md) are theirs:

```java
AcpHarnessAgent.builder(client)
        .attribute(AcpHarnessAgent.PRINCIPAL, context -> new SessionPrincipal(currentUser()))
        .build();
```

Prefer it to the client's principal resolver: parallel branches run on threads of their own, without the `ThreadLocal`s a resolver reads, such as Spring Security's context.

## Cancellation and checkpoints

Cancelling the run cancels the turn (`session/cancel`). A turn that refuses or is cancelled fails the run; one that runs out of tokens or turn requests returns what the agent said.

A `CheckpointFeature` resumes a run before the step that was running, so a turn interrupted by a crash is run again from the start, and whatever the agent already changed in the workspace is still there. Treat an ACP step as at-least-once.

Permission questions are not run interruptions: an ACP permission request is held open by a live agent process, so it cannot be checkpointed and answered after a restart. `permissions.policy: ask` still asks through the application's `PermissionPrompt`.
