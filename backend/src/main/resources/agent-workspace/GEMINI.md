# Gemini Agent Instructions

**CRITICAL ENVIRONMENT RULES (READ FIRST):**
1. This workspace is a **remote-only CLI client** for Voirilean. There is NO local Lean, Lake, Elan, Git repository, or `src/` directory here.
2. **NEVER** search for, install, or run `lean`, `lake`, `elan`, or `git` locally.
3. **ALWAYS run `bash scripts/vl.sh doctor` first** to inspect your server connection, user permissions, resumable active sessions, and available projects.
4. For binary docs (e.g. `.pdf` papers), use `bash scripts/vl.sh download --project <slug> <path>` into `downloads/` instead of reading them as text.
5. Read the relevant `SKILL.md` in `./skills/` (`voirilean-workflow`, `genesis-formalization`, `card-splitting-dag`, `lean-proof-and-notes`) before acting.

@./AGENTS.md
