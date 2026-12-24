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

9. **Content matches the doc's ROLE.** [discipline] Each doc has a job; content that doesn't
   serve that job belongs elsewhere, even when it's true and freshly learned. Onboarding / index
   docs (`CONTRIBUTING.md`, `README.md`, the `CLAUDE.md` tables) carry *durable how-to + pointers*;
   **measurement and investigation output** — wall-times, benchmark numbers, machine specs, dates,
   "why it's slow" analysis, before/after deltas — is completed-work archaeology (rule 3), so it
   lives in commit messages + the private `TODO*.md`, never in onboarding prose. The tell: if a
   line would read as stale or need re-measuring in six months, it's investigation output, not
   guidance — keep the durable *shape* (e.g. a test-tier ordering and its caveats) and move the
   numbers to git.

## Mechanical enforcers (the [enforced] half)

- **RULE59** (`tests/lint_rules/docverify.py`) — the index docs name only things that exist:
  the BP-catalog title range equals its highest entry, and a catalog with entries but no title
  range FAILs; every cited `RULE<N>` (or letter-suffixed `RULE<N>c`) resolves to a module-level
  `def check_rule<N>_<suffix>` or bare `def check_rule<N>` (read from the Python AST; in a
  lettered series, where `check_rule<N>b_…` exists, `RULE<N>a` names the unsuffixed rule), and an
  empty rule inventory FAILs; relative `.md` cross-references resolve on disk.
- **RULE18 / RULE19 / RULE21** — driver ↔ manifest ↔ `README.md` / `readme.md` existence + consistency.
- **RULE65** — `README.md`'s manual-install library table lists exactly the files in `Drivers/Levoit/` that declare `library(`.
- **RULE20** — per-driver `version:` lockstep with `levoitManifest.json`.
- **`docs/BUG-PATTERNS.md`** — the canonical bug-pattern catalog (rule 1's home; cited by number everywhere).

> Illustrative RULE references in prose must use the literal `RULE-N` placeholder, never a
> fake `RULE<digits>` token — RULE59 check 2 flags any cited rule id that isn't defined.

**Deliberately NOT mechanized** (`[discipline]`-only): the semantic rules — 1 (canonical
writeup), 7 (pointers not cargo), 9 (content matches the doc's role) — have no zero-FP textual
signature. A lint for "measurement prose in an onboarding doc" would key on dates and a
`~Ns`/`N-core` lexicon that appears legitimately throughout the corpus (version strings,
timeouts, thresholds, discovery dates), so it would need endless exemptions — a hand-grep with a
blind spot, which is precisely the anti-pattern `CLAUDE.md`'s closed-mechanism rule forbids.
These are held at the ship gate by the `vesync-driver-qa-operator` review lens instead. Keep the
mechanical floor (RULE59 & friends) narrow and zero-FP; do not expand it into judgment territory.
