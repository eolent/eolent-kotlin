@AGENTS.md

Keep this file as the one-line import above: Claude Code reads `CLAUDE.md`, not `AGENTS.md`, and a copy of the guide here would drift from it. GitHub Copilot CLI reads both files and does not see that the import repeats `AGENTS.md`, so it loads the guide twice, at the cost of the guide's tokens on each request (mostly served from its prompt cache).
