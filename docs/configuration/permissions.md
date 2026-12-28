# Permissions and the Workspace

## Permission policy

When an agent asks permission to run a tool (`session/request_permission`), Spring AI ACP Harness Client (SAAHC) answers on your behalf, since a server-side application has no human at the keyboard. Every request gets an answer, so no turn stalls. The exception is `ask`, for an application someone *is* sitting at.

```yaml
spring:
  ai:
    acp:
      harness:
        permissions:
          policy: allowlist          # deny (default) | allowlist | auto-approve | ask
          allowed-tools:
            - edit
            - inventory__lookup_part
```

| Policy | Behaviour |
| --- | --- |
| `deny` | Rejects everything. The agent degrades to answering from context. |
| `allowlist` | Approves exactly the named tools (case-insensitive) and rejects the rest, including any request whose tool name cannot be determined. |
| `auto-approve` | Approves everything. Only in a sandbox, or when the gate that matters is elsewhere (see acp-meridian's `AGENTS.md`). |
| `ask` | Puts each request to a person through the application's `PermissionPrompt` bean. `spring-ai-acp-harness-client-console` provides one (see [the console](../integrations/console.md#answering-permission-requests)); without one, the application fails to start rather than guess. If the turn ends before the person answers, the agent is told `cancelled` straight away and the thread asking is interrupted; an answer given after that is discarded. |

To find the names an agent reports, run once with `logging.level.org.springaicommunity.acp.harness: DEBUG` and read them off the permission requests.

The name is the one the agent gives the tool, in the request or in the tool call it announced just before, and never anything in `rawInput`: those are the call's arguments, which the model chooses. Goose names its built-in developer tools plainly (`shell`, `edit`) and other extensions' tools `extension__tool` (`inventory__lookup_part`). A request from one of Goose's subagents has only a title (`shell · ls -la`), so `allowlist` rejects it. An agent that names its tools nowhere has every request rejected.

## Mode decides whether the question is asked

!!! warning

    `policy: deny` alone does **not** stop an agent writing files. In their default modes, Goose, Codex and OpenCode all edit files with their own tools without asking at all. The **mode** decides whether permission is requested; the **policy** decides the answer. For a read-only reviewer, set both:

    ```yaml
    spring:
      ai:
        acp:
          harness:
            mode: plan            # goose: approve
            permissions:
              policy: deny
    ```

    Codex's `read-only` mode still writes inside the workspace without asking; use `plan`.

## Lending the client's filesystem and terminal

ACP lets an agent borrow the *client's* file and terminal access. A server-side application rarely needs either, so both are off, and are declared unsupported to the agent:

```yaml
spring:
  ai:
    acp:
      harness:
        filesystem:
          enabled: false        # answer fs/read_text_file
          write: false          # also answer fs/write_text_file (implies enabled)
        terminal:
          enabled: false        # answer terminal/*: arbitrary execution as this JVM's user
          allowed-commands: []  # empty allows any; matched by file name
          output-limit: 1MB
          command-timeout: 5m
          max-concurrent: 8
```

When enabled, every path is confined to the workspace by its *real* path, with symlinks followed, so neither `..` nor a planted symlink escapes. This governs only what the agent asks *this client* to do. Its own process's file access is the operating system's to restrict: run the agent as a user, or in a container, that can reach only what it should.

## What the agent sees of your environment

By default the agent starts with the JVM's whole environment, as any child process does. So does every command it runs through `terminal/*`. That environment is usually where the application keeps its own secrets: an OIDC client secret, a database password, and on Cloud Foundry `VCAP_SERVICES`, the credentials of every bound service. An agent that can run `env` can read all of them.

Set `inherit: false` to start the agent from a short baseline instead:

```yaml
spring:
  ai:
    acp:
      harness:
        environment:
          inherit: false         # default true, for compatibility
          pass-through:          # further names; a trailing * matches by prefix
            - JAVA_HOME
            - GH_*
```

With `inherit: false` the agent gets:

- the baseline: `PATH`, `HOME`, `USER`, `LOGNAME`, `SHELL`, `TERM`, `LANG`, `LC_*`, `TZ`, `TMPDIR`, `XDG_*`, `SSL_CERT_FILE`, `SSL_CERT_DIR`. These are locations and preferences, not credentials.
- the variables its adapter declares as the agent's own configuration: `GOOSE_*` for Goose, `CODEX_HOME` for Codex, `OPENCODE_*` for OpenCode. Registry agents declare none.
- the names in `pass-through`.
- as always, what the adapter sets for the agent (provider credentials from `spring.ai.acp.harness.provider.*`) and the runtime's tier-3 `env` block, on top.

A provider key the agent used to pick up from the JVM's environment, such as `OPENAI_API_KEY`, is not passed. Configure it with `spring.ai.acp.harness.provider.api-key` or the tier-3 `env` block, or name it in `pass-through`.

The rule covers the agent's own process, whether it runs over stdio or as a supervised server. It also covers the commands it runs through this client's terminal: those run in this JVM's process, and without the rule they would be the way around it. An MCP server the agent starts over stdio is the agent's child, so it gets the agent's environment. Names match without regard to case. A client attached to an agent somebody else started cannot change that process's environment, but its terminals still follow the rule.

## Where adapters write

Adapters write agent config files (`config.toml`, `opencode.json`) to `spring.ai.acp.harness.runtime-home`, never to the workspace. It defaults to a directory under the JVM's temp directory named for the runtime. The only thing SAAHC writes into the workspace is `.agents/skills/`.
