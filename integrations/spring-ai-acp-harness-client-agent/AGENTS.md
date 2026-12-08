# AGENTS.md: spring-ai-acp-harness-client-agent

How this module works. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

`AcpHarnessAgent`, a Spring AI Agent (incubating, pinned exactly)
over the client. `NAMED` sessions send what follows the last answer *they* appended, tagged by
`SESSION_METADATA`, not the last assistant message: in a graph that is often another agent's.
Events are published on the agent thread (a blocking iterator), so cancelling the run interrupts
it and Reactor cancels the turn. Session names are sanitised plus a digest, because run session
ids and context paths (`reviews[security]/`) are not valid names. No auto-configuration.
