# Gemini Agent Instructions

Read and strictly follow `./AGENTS.md` and `./skills/literature-aligned-planning/SKILL.md` (remote-only CLI client, One Session = One Card, strictly align definitions and split plans with papers in `docs/`/`docs/shared/` — search & upload missing papers into `docs/shared/` before splitting and never emit child lemmas stronger than the paper, proactive DAG splitting, hard stop after any terminal outcome, never hijack sibling `activeSessions`, store all per-session local temp files only inside `sessions/<SESSION_ID>/` created by `start` and never `/tmp`, never run local `lean`/`lake`/`elan`/`git`).

@./AGENTS.md
