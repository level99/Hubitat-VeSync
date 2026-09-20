# DOCS-HYGIENE — keeping this fork's docs honest

This is a 100%-LLM-maintained codebase: the docs are the working memory, and doc drift is a
bug source (a stale count, a dead cross-reference, a lesson restated three ways that then
disagree). These rules keep the corpus honest. Each is tagged **[discipline]** (a habit,
upheld by review) or **[enforced]** (a mechanical lint check names the enforcer).

Scope: the tracked index/authoring docs (`CLAUDE.md`, `CONTRIBUTING.md`, `README.md`,
`docs/`, `.claude/agents/*.md`) plus the gitignored `TODO*.md`. This file does NOT restate the
global cross-project rules in `~/.claude/CLAUDE.md` (bulk-edit safety, native-tools-over-shell);
those already apply repo-wide — this is repo-local *doc* discipline.

1. **One canonical writeup + pointers.** [discipline] A lesson/incident is written ONCE where
   its topic lives (a bug pattern → `docs/BUG-PATTERNS.md`; a driver quirk → that driver's
   header; a pipeline rule → `CLAUDE.md`). Everything else POINTS to it, never re-states it.

2. **A doc never narrates its own revision history.** [discipline] That's `git log`. Record a
   correction as a ledger line — `believed X until <date>; measured Y; evidence Z` — not a
   running changelog embedded in the doc.

3. **Completed work is git's job.** [discipline] Done items graduate out of the live backlog
   (→ `TODO-ARCHIVE.md`); shipped changes live in `CHANGELOG.md` + git history, not as ✅
   done-lists accreting in prose.

4. **A live number lives in exactly ONE place; don't restate it.** [discipline + enforced] A
   count/extent that changes over time is authoritative in ONE spot and *referenced* elsewhere,
   never re-typed into prose that then drifts:
   - BP-catalog extent → the title of `docs/BUG-PATTERNS.md`, kept honest by **RULE59** (title
     range == actual highest `BP<N>` entry).
   - Driver set → `Drivers/Levoit/` + `levoitManifest.json`, kept consistent by **RULE18 / RULE19 / RULE21**.
   - Per-driver version → **RULE20** (lockstep with the manifest).
   - Lint-rule set → `tests/lint_rules/` itself (do not quote a rule *count* or *range* in prose).
   Everywhere else: point, don't quote.

5. **Status changes in the same edit as content.** [discipline] When you change what a doc or
   TODO item says, update its status/date in the SAME edit (cf. `CLAUDE.md` "When this file is
   wrong — fix it in the same session").

6. **Emphasis economy.** [discipline] Reserve ⚠️ / **HARD** / ★ for irreversible hazards
   (data loss, money, one-way actions, orphaning a user's devices). When everything is flagged,
   nothing is.

7. **Pointers not cargo.** [discipline] Index docs (the `CLAUDE.md` doc-loading table, this
   file) carry pointers + read-when triggers; detail lives where the topic lives.

8. **Graduation is a pure move.** [discipline] When a section's bulk becomes measurement/
   rationale rather than actions, move it VERBATIM to a satellite (`TODO-ARCHIVE.md`, a `docs/`
   doc) leaving a ≤10-line stub (status + pointer + grep keywords). A move must NOT also edit —
   "a move that also edits is two changes wearing one diff."

## Mechanical enforcers (the [enforced] half)

- **RULE59** (`tests/lint_rules/docverify.py`) — the index docs name only things that exist:
  the BP-catalog title range equals its highest entry; every cited `RULE<N>` resolves to a real
  `def check_rule<N>`; relative `.md` cross-references resolve on disk.
- **RULE18 / RULE19 / RULE21** — driver ↔ manifest ↔ `README.md` / `readme.md` existence + consistency.
- **RULE20** — per-driver `version:` lockstep with `levoitManifest.json`.
- **`docs/BUG-PATTERNS.md`** — the canonical bug-pattern catalog (rule 1's home; cited by number everywhere).

> Illustrative RULE references in prose must use the literal `RULE-N` placeholder, never a
> fake `RULE<digits>` token — RULE59 check 2 flags any cited rule id that isn't defined.
