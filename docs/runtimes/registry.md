# Registry agents

With `spring-ai-acp-harness-client-boot-starter-registry`, `spring.ai.acp.harness.runtime` can name any agent in the ACP registry that no compiled adapter claims. The agent is resolved from a cached catalogue snapshot, downloaded, verified against its published SHA-256, unpacked and launched:

```yaml
spring:
  ai:
    acp:
      harness:
        runtime: gemini
        registry:
          require-checksum: true        # default; refuse agents published without a sha256
          cache: ${user.home}/.spring-ai-acp/agents
          refresh: 24h
          offline: false                # true: bundled snapshot and already-installed agents only
        runtimes:
          gemini:
            args: [ --debug ]           # appended to the arguments the registry specifies
            env:
              GEMINI_API_KEY: ${GEMINI_API_KEY}
```

A registry agent has only three tier-3 keys, `command`, `args` and `env`, because nothing is known about its config files. It reaches the negotiated tier only through ACP's own option categories and the obvious ids `model`, `mode` and `provider`. Provider credentials reach it as `<API_TYPE>_API_KEY` and `<API_TYPE>_BASE_URL`; anything else goes in `env`.

## Running a copy you installed

`command` runs an agent you installed yourself instead of fetching it: it replaces `npx -y <package>`, `uvx <package>` or the downloaded binary. The registry's own arguments and environment still apply, since they are what make the agent speak ACP, and `args` still comes after them:

```yaml title="application.yaml"
spring:
  ai:
    acp:
      harness:
        runtime: github-copilot-cli
        runtimes:
          github-copilot-cli:
            command: /opt/homebrew/bin/copilot   # runs `copilot --acp`, not `npx -y @github/copilot@… --acp`
```

Nothing is downloaded and no checksum is checked, because nothing is fetched. A `command` also runs a binary agent on a platform the registry publishes no build for, provided its builds for other platforms all launch with the same arguments.

An agent distributed through npm is a Node.js script, and starts with `#!/usr/bin/env node`. It looks for `node` on the `PATH` it was started with, which is the JVM's. If that `PATH` lacks it, add `PATH` to the agent's `env` block.

!!! warning

    A registry agent is an executable downloaded from the internet and run with your application's credentials in its environment. Several binary agents publish no checksum; running one requires `spring.ai.acp.harness.registry.require-checksum: false`, which you should set only deliberately. Pin the catalogue with a `file:` URL in `spring.ai.acp.harness.registry.url` for reproducible builds.
