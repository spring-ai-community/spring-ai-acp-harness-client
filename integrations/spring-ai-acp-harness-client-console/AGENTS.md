# AGENTS.md: spring-ai-acp-harness-client-console

How this module works. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

Terminal chat over the application's `AcpHarnessClient` (JLine 3), with
its own auto-configuration like mcp-oauth so JLine stays out of other apps. Registers nothing
unless the console will run: `spring.ai.acp.harness.console.enabled` unset means only when
`System.console()` is a real terminal, so tests and CI never block on stdin. `ConsoleChat`
runs on its own thread after `ApplicationReadyEvent` and closes the context when the user
leaves; Ctrl-C during a turn disposes the subscription (= `session/cancel`). Also the
`PermissionPrompt` behind `permissions.policy: ask`. Tests use JLine's `DumbTerminal`
directly: `TerminalBuilder` over streams opens a pty whose output is pumped asynchronously.
