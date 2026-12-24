"""
spec_empty.py — RULE61: a Spock spec class must contribute at least one test.

WHY: a smaller green number is the failure shape nobody double-takes at. In a
100%-LLM-maintained corpus a refactor can leave a Spock `Specification` subclass
that still COMPILES but runs zero feature methods — every `def "..."()` deleted,
commented out, or the whole class silently disabled with a class-level `@Ignore`.
The suite stays green with a lower total, and nothing flags it.

Compile failures and unresolved `#include`s are already LOUD (the build goes RED).
The one genuinely silent shape is the empty / class-`@Ignore`'d spec, and that is
exactly what this rule catches — with no magic count-floor to maintain (a global
`total >= N` assertion drifts on every PR and a stale floor is worse than none).

SCOPE: structural, per-CLASS (several specs put multiple classes in one file), and
zero-false-positive by construction:
  - Only CONCRETE spec classes are checked (`extends …Spec` / `…Specification`);
    `abstract` base classes like `HubitatSpec` are excluded (they legitimately
    hold zero feature methods). The declaration may carry modifiers (`public`,
    `final`), annotations on or above its line, and `extends` on a later line.
  - A feature method is the Spock string-named form `def "..."(` / `def '...'(` /
    `void "..."(`, allowing same-line leading annotations (`@Unroll def "..."`);
    helper methods (identifier names) are correctly not counted. Features are
    counted inside the class's own brace-matched body only.
  - Comments are stripped AND string-literal contents are blanked first, so a
    commented-out feature method does NOT keep a hollow class alive, and a
    `class X extends Y` appearing inside a triple-quoted string is NOT mistaken for
    a real class declaration.

Repo-level (globs the Spock spec tree itself) because `lint.py`'s per-file
collection does NOT walk `src/test/groovy` — a per-file rule gated there would
never run.

Escape hatch: a concrete spec that is deliberately a marker/placeholder can carry
a trailing `// nofail-ok` on its class-declaration line. Use sparingly, with a
reason. (Measured 2026-09-19: 0 empty / class-ignored specs in the corpus — this
is a preventive guard.)
"""

import re
from pathlib import Path
from lint_rules._helpers import make_finding_for_file

SPEC_GLOB_ROOT = ("src", "test", "groovy")

# A class declaration, matched over the whole cleaned text so it may span lines: stacked
# annotations (on the lines above or the same line), any modifiers (`public`, `final`,
# `abstract`, ...), optional generics, and `extends` on the same or a later line.
_CLASS_RE = re.compile(
    r'^[ \t]*(?P<anns>(?:@[\w.]+(?:\([^)]*\))?\s+)*)'
    r'(?P<mods>(?:(?:public|protected|private|final|abstract|static)\s+)*)'
    r'class\s+(?P<name>\w+)(?:\s*<[^>{]*>)?\s+extends\s+(?P<parent>[\w.]+)',
    re.MULTILINE)
# Spock feature method: `def "text"(` / `def 'text'(` / `void "text"(` (string-named),
# optionally preceded on the same line by annotations (`@Unroll def "..."`). Helper methods use
# identifier names and are correctly not matched. Applied to the class's own brace-matched body.
_FEATURE_RE = re.compile(r'^[ \t]*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:def|void)\s+["\']', re.MULTILINE)
_IGNORE_RE = re.compile(r'@(?:spock\.lang\.)?Ignore\b')
_SUPPRESS = "nofail-ok"


def _is_spec_parent(parent: str) -> bool:
    pn = parent.split(".")[-1]
    return pn.endswith("Spec") or pn.endswith("Specification")


def check_rule61_spec_empty(repo_root: Path, config: dict):
    findings = []
    spec_root = repo_root.joinpath(*SPEC_GLOB_ROOT)
    if not spec_root.is_dir():
        return findings

    from lint_rules.groovy_lite import clean_source_and_strings, find_matching_brace

    for path in sorted(spec_root.rglob("*Spec.groovy")):
        try:
            raw_text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        raw_lines = raw_text.splitlines()
        _, cleaned_lines = clean_source_and_strings(raw_text)
        cleaned_text = "\n".join(cleaned_lines)
        file_rel = str(path.relative_to(repo_root)).replace("\\", "/")

        for m in _CLASS_RE.finditer(cleaned_text):
            if re.search(r'\babstract\b', m.group("mods")):
                continue                      # abstract base — legitimately no features
            if not _is_spec_parent(m.group("parent")):
                continue                      # not a Spock spec class
            line_i = cleaned_text.count("\n", 0, m.start("mods"))   # the `class` line (0-based)
            open_pos = cleaned_text.find("{", m.end())
            close_pos = find_matching_brace(cleaned_text, open_pos) if open_pos != -1 else -1
            if close_pos == -1:
                continue                      # no body to inspect (does not compile anyway)
            brace_i = cleaned_text.count("\n", 0, open_pos)
            # Deliberate marker/placeholder: `// nofail-ok` anywhere from the class line to its `{`.
            if any(_SUPPRESS in raw_lines[k] for k in range(line_i, min(brace_i + 1, len(raw_lines)))):
                continue
            raw_decl = raw_lines[line_i] if line_i < len(raw_lines) else ""

            # Count features in THIS class's brace-matched body only, so a feature in a later
            # (non-spec) class or after the closing brace never keeps a hollow spec alive.
            feature_count = len(_FEATURE_RE.findall(cleaned_text[open_pos + 1:close_pos]))

            # Class-level @Ignore: among the annotations stacked on or directly above the class
            # declaration (method-level @Ignore is legitimate and out of scope).
            class_ignored = bool(_IGNORE_RE.search(m.group("anns")))

            if class_ignored:
                findings.append(make_finding_for_file(
                    severity="FAIL",
                    rule_id="RULE61_spec_empty",
                    title=f"spec class '{m.group('name')}' is disabled by a class-level @Ignore — "
                          f"silently contributes 0 tests",
                    file_str=file_rel,
                    lineno=line_i + 1,
                    context=raw_decl.strip()[:160],
                    why="RULE61: a class-level @Ignore drops the whole spec's feature methods from "
                        "the run while the suite stays green — the test count shrinks with no signal.",
                    fix="Remove the class-level @Ignore, or if the class is intentionally a "
                        "marker/placeholder add `// nofail-ok` to its class-declaration line.",
                ))
            elif feature_count == 0:
                findings.append(make_finding_for_file(
                    severity="FAIL",
                    rule_id="RULE61_spec_empty",
                    title=f"spec class '{m.group('name')}' has no feature methods — "
                          f"compiles green but runs 0 tests",
                    file_str=file_rel,
                    lineno=line_i + 1,
                    context=raw_decl.strip()[:160],
                    why="RULE61: a Spock spec with zero `def \"...\"()` / `void \"...\"()` feature "
                        "methods contributes nothing to the suite yet passes silently — a hollow "
                        "spec is indistinguishable from a real one in the green total.",
                    fix="Add the feature method(s) this spec is meant to hold. If the class is "
                        "intentionally a marker/placeholder, add `// nofail-ok` to its class line.",
                ))

    return findings
