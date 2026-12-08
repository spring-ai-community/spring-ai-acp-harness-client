# AGENTS.md: spring-ai-acp-harness-client-mcp-oauth

How this module works. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

Per-user MCP-spec OAuth (`auth: oauth` on a server).
`OAuth2McpCredentialsProvider` bridges a session's principal to Spring Security's
`OAuth2AuthorizedClientService`; discovery/DCR/`resource=` come from mcp-security (pinned,
Spring AI excluded). Carries its own auto-configuration, unlike `spring-ai-acp-harness-client-chatmodel`, so Spring
Security stays out of apps that don't add it. `mode: web` redirects via Spring Security;
`mode: local` (terminal apps) runs a loopback browser sign-in (`LoopbackSignIn`) and keeps
state in a mode-600 file.
