---
name: final-review
description: Final pre-PR ship-gate review for the Hubitat-VeSync driver fork. Runs the Haiku pre-flight gate, then in one parallel beat the Claude lenses (structure, adversarial, operator, plus platform and protocol when the change touches their area), the external seats (Codex, GPT-6 Luna and DeepSeek Flash via the OpenCode direct client) and /code-review high in a subagent; a verifier subagent then proves or refutes every unproven finding in a throwaway worktree before the unified report. Use BEFORE opening a PR or marking one ready-for-review. Distinct from the cheaper pipeline-stage `vesync-driver-qa` agent. Usage: /final-review [PR# OR base..HEAD OR brief context]
context: hubitat-vesync-fork
disable-model-invocation: true
---

# VeSync Driver Final Review

You (the main session) orchestrate: pre-flight first, then every seat in one parallel beat, then one verifier pass, then the unified report. Only the main session can start agents in parallel, because a subagent cannot start further subagents, so the coordination lives here rather than in a coordinator agent.

Different model families catch different defects, so the seats are chosen by what each uniquely catches: Codex finds cross-variant correctness bugs and lint rules that check nothing; `/code-review high` finds regressions in event and state handling; adversarial proves state bugs by probe; structure finds coverage, closed-mechanism and install-list gaps; operator alone finds BREAKING-honesty, doc and commit-message privacy issues. Luna and DeepSeek Flash are cheap breadth that corroborates the others.

## When to use it

- The pipeline `vesync-driver-qa` agent is the iteration tier: one Opus reviewer per round inside dev, QA and tester loops.
- This skill is the ship gate: run it once before opening a PR or flipping draft to ready, because it costs several iteration rounds.
- For a narrow question ("is this the right BP24 classification?", "does this cross the lib boundary?") start the one relevant lens directly instead of the fan-out.
- If you find yourself auditing the diff yourself, stop: start the seat that covers it, because everything you read stays in the main session's context.

## Roster

| Seat | Runs | How |
|---|---|---|
| `vesync-driver-qa-preflight` (Haiku) | always, first, as the gate | Claude subagent |
| `vesync-driver-qa-structure` (Opus, effort max) | always | Claude subagent |
| `vesync-driver-qa-adversarial` (Opus, effort max) | always | Claude subagent |
| `vesync-driver-qa-operator` (Opus) | always | Claude subagent |
| `vesync-driver-qa-platform` (Opus) | when pre-flight marks platform YES | Claude subagent |
| `vesync-driver-qa-protocol` (Opus) | when pre-flight marks protocol YES | Claude subagent |
| `/code-review high` | always | general-purpose subagent running the `code-review` skill |
| Codex CLI (default model) | always, when `codex_available` | background `Bash` |
| GPT-6 Luna | always, when `opencode_available` | background `Bash`, OpenCode direct client |
| DeepSeek Flash (`deepseek-v4.1-flash`) | always, when `opencode_available`; dropping it costs little | background `Bash`, OpenCode direct client |
| verifier | after all seats report | general-purpose subagent, session model |

Platform and protocol run only when their area is touched because on a broad release diff they found nothing the always-on seats missed. Every `Agent` call in this skill omits `name`, because a named agent becomes a teammate and its long report can arrive cut off.

## Step 1 — Identify the audit target

Parse `$ARGUMENTS`:
- `#N`, `PR N` or a bare number: a GitHub PR. `gh pr view <N> --repo level99/Hubitat-VeSync --json headRefName,baseRefName,headRefOid,baseRefOid` gives the refs.
- `<ref>..<ref>`: that local range.
- Anything else: current HEAD against `upstream/main` (or `origin/main`), with `$ARGUMENTS` as focus context for every seat.

Tell the user the branch, base and size of the change before dispatching. `<short-sha>` below is the first 8 characters of the audit HEAD.

## Step 1b — External availability

Read `OPENCODE_QA_CLIENT` and `QA_SCRATCH` from the gitignored `PERSONAL.md` at the repo root. Without a `QA_SCRATCH` there, set it to any temp directory outside the checkout, because every scratch file and worktree below lives there to keep the tree clean.

Codex (`codex_available`): run `codex login status`.
- `Logged in using ChatGPT` or `Logged in using API key`: true.
- `Not logged in`, `command not found`, or output naming a usage window, rate limit, quota, `429` or `reset at`: false; tell the user once why.
- Don't spend a `codex exec` message to probe usage, because those messages are the scarce resource.

OpenCode (`opencode_available`):
```bash
test -n "$OPENCODE_QA_CLIENT" && test -f "$OPENCODE_QA_CLIENT" && echo PRESENT || echo ABSENT
uv run --no-project --python 3.12 "$OPENCODE_QA_CLIENT" --models >/dev/null 2>&1 && echo AUTHOK || echo AUTHFAIL
```
- PRESENT and AUTHOK: true.
- ABSENT: false. This is the normal case for any clone but the maintainer's, because the client is maintainer-local; say once that the pack is skipped.
- AUTHFAIL: false; tell the user OpenCode is not authenticated.
- Quota and retired models surface per call (Step 6), not here.

A family whose flag is false is left out and the rest of the skill runs unchanged.

## Step 2 — Pre-flight gate

```
Agent({
  subagent_type: 'vesync-driver-qa-preflight',
  description: 'Pre-flight gate',
  prompt: `Pre-flight check on <PR# or branch> at HEAD <SHA>. Base: <base SHA>. Workdir: <workdir>.
Run all pre-flight checks and the diff triage per your definition. Return the PASS/FAIL/UNCERTAIN verdict and dispatch plan.`
})
```

- PASS: fan out per Step 3.
- FAIL: report its findings to the user and stop, because a broken change wastes the whole fan-out.
- UNCERTAIN: tell the user what was uncertain, then fan out with platform and protocol both YES.

## Step 3 — Dispatch plan

Structure, adversarial, operator, `/code-review`, Codex, Luna and Flash always run. Pre-flight decides only platform and protocol:

- platform YES when the change touches `runIn`/`schedule`, lifecycle hooks (`installed`/`updated`/`initialize`), capability, attribute or command declarations, or sandbox-sensitive Groovy (new imports, typed params, `state`/`atomicState`), or CI and manifest version fields.
- protocol YES when the change touches request payloads, the bypassV2 envelope or response peeling, the parent's auth or `sendBypassRequest`, or the vendored pyvesync version.

Tell the user which seats are starting and why any were left out.

## Step 4a — Stage the context

Pick the tree the OpenCode client reads from:
- Mode A: audit HEAD is the current HEAD and the tree is clean: `REVIEW_CWD=<repo root>`.
- Mode B (historical SHA, other PR, dirty tree): `git worktree add --detach "$QA_SCRATCH/review_<short-sha>" <HEAD_SHA>` and use that as `REVIEW_CWD`; remove it in Step 7.

```bash
mkdir -p "$QA_SCRATCH"
git -C "$REVIEW_CWD" diff <BASE>..<HEAD> > "$QA_SCRATCH/review_diff_<short-sha>.txt"
git -C "$REVIEW_CWD" diff --name-only <BASE>..<HEAD>      # the changed files, attached in full below
```

Author the shared prompt (Step 4c) once and `Write` it to `$QA_SCRATCH/final_review_prompt_<short-sha>.md`. Codex, Luna and Flash all read it, because identical input makes their findings comparable.

Build Codex's self-contained prompt, because Codex runs from `$QA_SCRATCH` and cannot read the `Z:` share (its restricted-token sandbox dies with `CreateRestrictedToken: 87` on any child command there):
```bash
cd "$REVIEW_CWD"
{ cat "$QA_SCRATCH/final_review_prompt_<short-sha>.md"; printf '\n\n## Convention docs (inline)\n\n'
  cat docs/BUG-PATTERNS.md CONTRIBUTING.md; printf '\n```diff\n'
  cat "$QA_SCRATCH/review_diff_<short-sha>.txt"; printf '\n```\n'; } > "$QA_SCRATCH/codex_prompt_<short-sha>.md"
wc -c < "$QA_SCRATCH/codex_prompt_<short-sha>.md"
```
Codex rejects input over 1,048,576 characters (`wc -c` counts bytes, which is never fewer than characters, so a file under the cap in bytes is under it). Over the cap:
1. Rebuild without `CONTRIBUTING.md`, because it is the largest doc and the least specific to the change.
2. Still over: rebuild with a trimmed diff that leaves out vendored and generated paths: `git diff <BASE>..<HEAD> -- . ':(exclude)tests/pyvesync-fixtures/**' ':(exclude)tests/fixtures/**' ':(exclude)*.zip'`.
3. Still over: split the diff by directory into two Codex runs.
Say in the report what was left out of Codex's input, because a reader must know which files Codex never saw.

## Step 4b — Fan out, in one message

Send every call below in a single message so they run concurrently: the Claude lenses as `Agent` calls, the `/code-review` subagent as an `Agent` call, and each external seat as a `Bash` call with `run_in_background: true`.

Claude lenses (one call each; structure, adversarial, operator, plus platform and protocol when YES):
```
Agent({
  subagent_type: 'vesync-driver-qa-structure',
  description: 'Structure lens',
  prompt: `Audit <PR# or branch> at HEAD <SHA>. Base: <base SHA>. Diff: git diff <base>..<HEAD>. Workdir: <workdir>.
<focus context from $ARGUMENTS>
Leave the working tree unchanged: other seats are reading it. If you prove a finding by running something, do it in your own
\`git worktree add --detach "$QA_SCRATCH/<lens>_<short-sha>" <HEAD>\`, remove that worktree afterwards, and report the command
and its output with the finding. Return your standard report.`
})
```

`/code-review high`, in a subagent so its finders' output stays out of the main session:
```
Agent({
  subagent_type: 'general-purpose',
  description: 'code-review high seat',
  prompt: `In <workdir>, call the Skill tool with skill "code-review" and args
"high <BASE>..<HEAD> Read docs/BUG-PATTERNS.md first and cite a catalogued kind's BP number. <one-line note on the change>".
Wait for its report. Write every finding to $QA_SCRATCH/code_review_<short-sha>.json as a JSON array of
{"file", "line", "severity", "summary", "failure_scenario"}, copying the report's wording, then return the findings as a
numbered list (file:line, severity, one sentence). Edit no file in the repo and review nothing yourself.`
})
```

Codex, from `$QA_SCRATCH` on the ChatGPT subscription (leave `OPENAI_API_KEY` unset, because setting it switches to pay-per-token billing). It runs the account's default model, because pinned model names get retired from ChatGPT accounts:
```
Bash({ command: `cd "$QA_SCRATCH" && codex exec --sandbox read-only --skip-git-repo-check -o "$QA_SCRATCH/codex_review_<short-sha>.md" - < "$QA_SCRATCH/codex_prompt_<short-sha>.md" > "$QA_SCRATCH/codex_run_<short-sha>.log" 2>&1`,
  run_in_background: true, timeout: 1200000, description: 'Codex review seat' })
```
If a run dies with `CreateRestrictedToken: 87` or starts listing the disk, Codex tried to run a command: add "review only the inline diff; run no commands" to the prompt and rerun. Never use `-s danger-full-access`, because it lets Codex wander the share.

Luna and Flash, through the OpenCode direct client (one HTTPS POST per model; it reads the attachments itself, so their bytes never enter this session):
```
CLI="uv run --no-project --python 3.12 $OPENCODE_QA_CLIENT"
PROMPT="$QA_SCRATCH/final_review_prompt_<short-sha>.md"
ATTACH="-a bugpatterns=docs/BUG-PATTERNS.md -a contributing=CONTRIBUTING.md -a claudemd=CLAUDE.md
        -a diff=$QA_SCRATCH/review_diff_<short-sha>.txt <one -a label=<path> per changed file, in full>"
Bash({ command: `cd "$REVIEW_CWD" && $CLI -m gpt-6-luna --user-file $PROMPT $ATTACH > "$QA_SCRATCH/oc_luna_<short-sha>.md" 2>&1`,
  run_in_background: true, timeout: 1500000, description: 'GPT-6 Luna review seat' })
Bash({ command: `cd "$REVIEW_CWD" && $CLI -m deepseek-v4.1-flash --user-file $PROMPT $ATTACH > "$QA_SCRATCH/oc_dsflash_<short-sha>.md" 2>&1`,
  run_in_background: true, timeout: 1500000, description: 'DeepSeek Flash review seat' })
```
Attach the full changed files, not only the diff, because a diff-only review reports symbols defined outside the hunk as missing. Use bare model ids (an `opencode/` or `opencode-go/` prefix gets a 401) and don't pass `--max-tokens` (the client refuses anything under 64000).

Record each Claude lens's agent id from its dispatch result for re-review rounds.

## Step 4c — Shared external prompt

Write this template to the prompt file with the placeholders filled: `<BASE_SHA>`/`<HEAD_SHA>`, the changed-file list, a 2-3 line description of the change, and a HUNT list of the invariants this change must preserve. The file opens with `# Your role` and carries nothing before it, not even an HTML comment, because models that read framing about the task treat the file as a description of a task and answer with clarifying questions instead of a review. CLAUDE.md Rule 12's iteration-tier Flash seat reuses this template.

````
# Your role

You are a senior Hubitat Elevation platform engineer reviewing a Hubitat Groovy driver-pack pull request. You know:

- The Hubitat Elevation platform: the sandboxed Groovy runtime, the parent-child driver architecture, `definition()` and `preferences` blocks, capability / attribute / command semantics, that drivers cannot `subscribe()` (apps only), that `runIn(N, "handler")` evaporates on hub reboot while `schedule()` survives, why a `runIn` handler is a string literal, `state` vs `atomicState`, `device.currentValue` vs `latestValue`, `sendEvent`, and `#include` as a textual paste at parse time.
- The Levoit / VeSync cloud: the `bypassV2` envelope, response peeling, `configModule` routing per device family, snake_case vs camelCase field names per firmware, token-expiry re-auth, the two-stage OAuth flow.
- pyvesync (webdjoe/pyvesync) as ground truth for VeSync payloads, field names and response shapes.
- Groovy in the Hubitat sandbox: closure scope, `@Field static final`, typed vs `def` params at dispatch, and that `as Integer` throws before `?:` can catch a null.

# Required reading first

These files are provided to you (as attachments, or inline below the task): read them before reviewing, because they hold this fork's conventions and are newer than your training data.

1. `docs/BUG-PATTERNS.md`: the bug-pattern catalog (symptom, root cause, fix scope, canonical fix, lint rule, regression coverage). Cite a catalogued kind by its BP number.
2. `CONTRIBUTING.md`: every lint rule's purpose, the driver families, the parent-child architecture, HPM packaging via `bundles[]`, the conventions this codebase enforces.
3. `CLAUDE.md` (when provided): the fork's AI-pipeline overlay, including the fix-scope and closed-mechanism rules.
4. `Drivers/Levoit/readme.md` and `docs/oauth-flow.md`, when provided.

In-house Claude lenses review this change beside you: structure (spec, lint, doc and fixture coverage; library boundaries; sibling consistency; include collisions), adversarial (null and edge inputs, races, guard bypass, reboot and outage), operator (release-note honesty, CHANGELOG, log and PII discipline), and, when the change touches their area, platform (sandbox and lifecycle) and protocol (payloads and pyvesync parity). This tells you what is already watched; it is not a limit on your scope, because your most valuable findings are the ones they don't look for.

# Your task: a full independent review

Review the entire change. The unified diff is provided (the `diff=` attachment, or inline), and each changed file is attached in full so you can check claims in context. Changed files: `<changed-file list>`. Leave out generated and vendored paths. Answer inline; this is a one-shot review.

WHAT THIS CHANGE IS: `<2-3 lines: what the diff does, what must stay true>`.

HUNT: verify each of these against the code:
  1. `<invariant 1>`
  2. `<invariant 2>`
  ...

Also flag anything beyond this list. Shapes this maintainer cares about:

- Cross-variant and sibling correctness: a fix on one driver its family siblings didn't get; a payload field wrong for one model.
- Doc and comment drift: a docstring, comment, README row, BREAKING note or catalog entry that contradicts the code.
- Vacuous regression guards: a spec that passes the same with or without its fix.
- Lint rules that check nothing, skip a target, or flag valid existing code.
- Stale narration: a commit message, BREAKING note or catalog entry that over- or understates the change.
- HPM bundle integrity: `levoitManifest.json` `bundles[].location`, `LIBS` in `tools/build-bundle.py`, and the README install list against the library files.
- Anything a senior maintainer would catch on first read.

Verify every claim against the code before reporting it.

# Output format

Markdown. Each finding:

```
## [SEVERITY] <short title>
- File:line — what's wrong
- Why it matters — the concrete consequence
- Suggested fix — the minimum patch
```

SEVERITY: BLOCKING (ships a bug or regression), WARN (fix before merge), NIT (improvement). If you find nothing material, say so. Don't pad with style nits or hypotheticals.
````

## Step 5 — Wait

End your turn while the seats run; each background job and agent notifies you when it ends. Count the seats you started and wait for every one, because one notification is not the round. Leave the working tree unchanged meanwhile, because the seats read it.

## Step 6 — Collect and merge

Read every seat's output: each lens report, the `/code-review` list (its JSON is in `$QA_SCRATCH`), `codex_review_<short-sha>.md`, `oc_luna_<short-sha>.md`, `oc_dsflash_<short-sha>.md`.

External seat failures, each quoted verbatim in the report and never reported as "found nothing":
- `401` / auth error: drop that seat for the round.
- HTTP 400 "Model <id> isn't included in OpenCode Go", or `404` / `model not found`: the model is retired; confirm with `--models`, drop it, and pick a successor only after a trial review round on a real diff, then update this skill and CLAUDE.md.
- A quota or rate-limit message: drop the seat for the round; a "retry after N seconds" recovers on its own, a reset hours away does not.
- Codex usage exhausted mid-run: report "Codex: unavailable (usage)" and continue.

Merge duplicates into one finding that lists every seat that reported it, because agreement across families is signal. Then sort:
- Proven: a lens finding with a probe it ran (command and failing output) attached. These skip the verifier.
- Everything else, including every external and `/code-review` finding and every claim about what a doc or comment says, goes to the verifier, because external models state doc contents from their training data with full confidence.

## Step 6b — Verify

Write the unproven claims to `$QA_SCRATCH/claims_<short-sha>.md`, one numbered entry each: seat(s), claimed severity, `file:line`, the claim, and its failure scenario. Then start one verifier:

```
Agent({
  subagent_type: 'general-purpose',
  description: 'Verify review findings',
  prompt: `Verify each claim in $QA_SCRATCH/claims_<short-sha>.md against the code of <repo root> at <HEAD_SHA>.
Work only in your own worktree: git -C <repo root> worktree add --detach "$QA_SCRATCH/verify_<short-sha>" <HEAD_SHA>,
and remove it with git worktree remove --force when done, because the main checkout must stay untouched.
For each claim, open the file at the line and read enough (callers, guards, tests) to decide. Where reading can't settle
it, prove it: write a probe Spock spec or lint fixture in the worktree and run it there
(./gradlew test --tests <Spec>, or uv run --python 3.12 tests/lint.py --strict), per CONTRIBUTING.md.
Return one row per claim, in claim order:
- CONFIRMED: the probe that triggered it and its output, or the quoted code that shows the defect.
- REFUTED: the quoted line that prevents it.
- UNVERIFIABLE: what would settle it (a live hub test, the maintainer's decision, a vendor response).
Also give your own severity (BLOCK / WARN / NIT) for each CONFIRMED row. Report verdicts only; fix nothing.`
})
```

The verifier inherits the session model, because adjudicating a disputed claim takes the same judgment as making it.

## Step 7 — Unified report

```markdown
# VeSync Driver QA Report — <PR# / branch>

**Scope:** <base..HEAD, files, lines>
**Seats:** <each seat: ran / left out (why) / failed (verbatim error)>; Codex input: <full, or what was left out>
**Verdict:** PASS | PASS WITH WARNINGS | FAIL

## Summary
<2-3 sentences>

## Findings
| # | Finding | Reviewer(s) | Rating | Verdict | Fix |
|---|---|---|---|---|---|

## Needs a live test or decision
- <claim> — <seat(s)> — <what would settle it>

## Reviewer ids (for re-review rounds)
- structure / adversarial / operator / platform / protocol: <agent ids>
```

- Findings rows: every proven or CONFIRMED finding (Verdict `real`), then REFUTED claims (Verdict `refuted`, Rating `—`, the preventing line in Fix), in BLOCK, WARN, NIT order. A Finding opens with `file:line` and its BP number when catalogued. Rating is the verified severity, with a seat's own rating in brackets where it differs. Mark a finding only one external seat or `/code-review` reported as `[<seat>-only]`, because that is the value those seats exist for.
- UNVERIFIABLE claims go only under "Needs a live test or decision".
- Where seats disagree on severity, the verifier's evidence decides; show the disagreement in the row.
- Verdict: FAIL with any real BLOCK; PASS WITH WARNINGS with real WARNs only; PASS otherwise.
- Clean up: in Mode B, `git worktree remove "$QA_SCRATCH/review_<short-sha>"`; confirm `git worktree list` shows no leftover `verify_` or lens worktrees; delete `$QA_SCRATCH/*_<short-sha>.*` when no longer needed.

## Re-review rounds

After the dev fixes findings and the user asks for a re-review:

1. Resume, by `SendMessage` to its stored agent id, each lens whose findings were addressed, with what changed; if `SendMessage` fails, start that lens fresh with the full context.
2. A lens whose scope the fix didn't touch is not re-run; the report says its prior verdict holds.
3. External seats and the `/code-review` subagent have no resume: re-stage the diff and prompt and run them fresh when the fix touched `Drivers/Levoit/*.groovy`, `tests/lint_rules/`, `tests/check_*.py`, `levoitManifest.json` or `tools/build-bundle.py`; skip them for a doc-only fix, because their code findings still hold.
4. Every new finding goes through a fresh verifier, as in Step 6b.

A change gets at most three rounds; findings still open after round 3 go to the user as `owed`, because each review round on fixes finds new edge cases and the loop does not end on its own.

## Cost

- Pre-flight is cheap and stops a broken change before the fan-out.
- The two effort-max lenses (structure, adversarial) dominate the Claude token spend; operator and the conditional lenses cost a fraction of either.
- Codex spends one ChatGPT message per run; Luna and Flash draw the OpenCode Go plan's monthly quota, Flash at about half of Luna's cost.
- If one external seat ever costs more than a Claude lens, the prompt or attachments have grown out of control: check the staged sizes before absorbing it.
