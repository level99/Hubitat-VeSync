"""
spec_vacuity.py — RULE60: a Spock spec assertion must be capable of failing.

WHY: this is a 100%-LLM-maintained codebase, and an LLM reliably produces things that
LOOK like assertions but cannot fail. A green suite full of tautologies is worse than no
suite — it manufactures confidence. This rule is the automated STRUCTURAL floor.

SCOPE / LIMIT (do not oversell): this catches only *structural* vacuity — a comparison of
a value to itself (`X == X` / `X != X`, including two equal literals like `"on" == "on"`
or `5 == 5`), which is always true / always false regardless of the code under test. It
does NOT and CANNOT catch *semantic* vacuity — a well-formed guard that passes whether or
not the bug is present (a weak discriminator). Semantic vacuity is caught by the
orchestrator-owned both-ways proof (revert the fix; observe the guard fail with the RIGHT
signal), which remains mandatory for every regression guard. RULE60 is the floor, not the
ceiling.

Repo-level (globs the Spock spec tree itself) because `lint.py`'s per-file collection does
NOT walk `src/test/groovy` — a per-file rule gated there would never run.

Escape hatch: a line carrying a trailing `// nofail-ok` comment is skipped (for the rare
legitimate reflexivity/determinism assertion). Use sparingly, with a reason.

Zero-false-positive by construction: comments are removed first; a match whose OPERATOR
lies inside a string literal is rejected (so `msg.contains("x == x")` — where `x == x` is
string DATA — is not flagged) while distinct literals are kept intact so two different
equal-length operands (`"ab" == "cd"`) never collapse into a false self-comparison; the
operand alternation is conservative (it does NOT match indexed `a[0]` or arg-bearing
`foo(x)` operands); and a self-comparison is never a legitimate assertion. (Measured: 0
occurrences across the spec corpus — this is a preventive guard.)
"""

import re
from pathlib import Path
from lint_rules._helpers import make_finding_for_file

SPEC_GLOB_ROOT = ("src", "test", "groovy")

# Operand: string / char / number / boolean / dotted-identifier (optional no-arg call).
_OPERAND = r'(?:"(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\'|\d+(?:\.\d+)?|true|false|[A-Za-z_][\w.]*(?:\(\))?)'
# X == X / X != X with textually identical operands (backreference), bounded so a substring
# of a larger token is not matched.
_IDENTICAL_CMP_RE = re.compile(r'(?<![\w.])(' + _OPERAND + r')\s*(==|!=)\s*\1(?![\w.])')

_SUPPRESS = "nofail-ok"


def check_rule60_spec_vacuity(repo_root: Path, config: dict):
    findings = []
    spec_root = repo_root.joinpath(*SPEC_GLOB_ROOT)
    if not spec_root.is_dir():
        return findings

    # Comments are stripped, but string CONTENTS are left intact — we must NOT blank them:
    # blanking collapses two distinct equal-length literals (`"ab" == "cd"`) into an identical
    # self-comparison and false-flags a real assertion. Instead we keep the literals distinct
    # (so the `\1` backreference only fires on genuinely identical operands) and reject a match
    # whose OPERATOR sits inside a string span — that is the `msg.contains("x == x")` case, where
    # the `==` is string data, not code.
    from lint_rules.groovy_lite import clean_source, string_literal_spans

    for path in sorted(spec_root.rglob("*.groovy")):
        try:
            raw_text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        raw_lines = raw_text.splitlines()
        _, cleaned_lines = clean_source(raw_text)     # comments gone, strings INTACT
        cleaned_text = "\n".join(cleaned_lines)
        spans = string_literal_spans(cleaned_text)
        file_rel = str(path.relative_to(repo_root)).replace("\\", "/")

        for m in _IDENTICAL_CMP_RE.finditer(cleaned_text):
            if any(s <= m.start(2) < e for s, e in spans):   # operator inside a string literal
                continue                                     # -> the `==` is data, not an assertion
            lineno = cleaned_text.count("\n", 0, m.start()) + 1
            raw = raw_lines[lineno - 1] if lineno - 1 < len(raw_lines) else ""
            if _SUPPRESS in raw:            # escape hatch (checked on the raw line)
                continue
            op = m.group(2)
            findings.append(make_finding_for_file(
                severity="FAIL",
                rule_id="RULE60_spec_vacuity",
                title=(f"assertion compares '{m.group(1)}' to itself ('{m.group(1)} {op} "
                       f"{m.group(1)}') — always {'true' if op == '==' else 'false'}, cannot fail"),
                file_str=file_rel,
                lineno=lineno,
                context=raw.strip()[:160],
                why="RULE60: a self-comparison is a structural tautology — the assertion "
                    "passes (or fails) regardless of the code under test, so it guards nothing.",
                fix="Compare the value under test against an INDEPENDENT expected value. If "
                    "this is a deliberate reflexivity/determinism check, add `// nofail-ok`.",
            ))

    return findings
