# AGENTS.md: Codex runtime

Non-obvious points of the Codex adapter. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

- **Not every runtime can reach every endpoint.** Verified live against a Tanzu GenAI
  (OpenAI-compatible) endpoint: goose and opencode answer; codex-acp 1.12+ speaks only the
  Responses API (with `wire_api = "chat"` its config fails to load and every `session/new`
  fails, as "Authentication required" until it is signed in), so a gateway serving only
  `/chat/completions` 404s inside its first turn. The adapter is wired correctly; the dialect
  is the constraint.
- **codex-acp ignores `OPENAI_API_KEY` until the client sends ACP `authenticate`**
  (`AcpHarnessRuntime.authMethod` → `api-key`). A developer's `~/.codex/auth.json` masks this, so
  test Codex with an empty `CODEX_HOME`. A configured key moves `CODEX_HOME` and sets
  `cli_auth_credentials_store = "ephemeral"` so the key is never written to disk.
