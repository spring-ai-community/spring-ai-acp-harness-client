# AGENTS.md: goose runtime

Non-obvious points of the goose adapter. The repository-wide guidance is in
`/AGENTS.md`; this file holds only what matters when changing this module.

- **Don't pin the OpenAI wire API.** goose picks per model (gpt-5.6-terra → `/v1/responses`,
  deepseek → `/v1/chat/completions`) from `OPENAI_HOST` alone, so the adapter sets no
  `OPENAI_BASE_PATH`: Responses keeps reasoning items across a turn and is worth preferring
  wherever it exists. An application that must pin one dialect uses the tier-3 `env` block.
