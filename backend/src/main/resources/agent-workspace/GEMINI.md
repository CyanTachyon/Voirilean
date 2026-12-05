# Gemini Agent Instructions

**CRITICAL ENVIRONMENT & TASK BOUNDARY RULES (READ FIRST):**
1. This workspace is a **remote-only CLI client** for Voirilean. There is NO local Lean, Lake, Elan, Git repository, or `src/` directory here.
2. **NEVER** search for, install, or run `lean`, `lake`, `elan`, or `git` locally.
3. **ALWAYS run `bash scripts/vl.sh doctor` first** to inspect your server connection, user permissions, and available projects.
4. **ONE SESSION = ONE CARD (HARD BOUNDARY):** Always claim **ONE new `READY` card** via `vl.sh start` and pass `--session <SESSION_ID>` (or `VOIRILEAN_SESSION=<SESSION_ID>`) on all subsequent commands. **NEVER** hijack or resume sibling `activeSessions` under the same user account unless the user explicitly gives you a session ID to resume.
5. **PROACTIVE SPLITTING & HARD STOP:** If your claimed card is large or multi-step (and you have `canSplitCard`), proactively split it via `vl.sh split` into a single-sink prerequisite DAG instead of brute-forcing a huge proof. As soon as your single claimed card reaches **ANY terminal outcome** (`finish` PASSED, `split` PASSED, `submit-terminal` PASSED, or `giveup`), **STOP IMMEDIATELY and report to the user** — **NEVER** claim newly split child cards, **NEVER** claim `TERMINAL` after `GENESIS`, and **NEVER** claim a second card.
6. For binary docs (e.g. `.pdf` papers), use `bash scripts/vl.sh download --project <slug> <path>` into `downloads/` instead of reading them as text.
7. Read the relevant `SKILL.md` in `./skills/` (`voirilean-workflow`, `genesis-formalization`, `card-splitting-dag`, `lean-proof-and-notes`) before acting.

@./AGENTS.md
