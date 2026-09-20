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
    hold zero feature methods).
  - A feature method is the Spock string-named form `def "..."(` / `void "..."(`,
    allowing same-line leading annotations (`@Unroll def "..."`); helper methods
    (identifier names) are correctly not counted.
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

_CLASS_RE = re.compile(r'^\s*(?P<abstract>abstract\s+)?class\s+(?P<name>\w+)\s+extends\s+(?P<parent>[\w.]+)')
# Spock feature method: `def "text"(` or `void "text"(` (string-named), optionally preceded
# on the same line by one or more annotations (`@Unroll def "..."`, `@PendingFeature def "..."`).
# Helper methods use identifier names and are correctly not matched.
_FEATURE_RE = re.compile(r'^\s*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:def|void)\s+"')
_ANNOTATION_RE = re.compile(r'^\s*@')
_IGNORE_RE = re.compile(r'^\s*@(?:spock\.lang\.)?Ignore\b')
_SUPPRESS = "nofail-ok"


def _is_spec_parent(parent: str) -> bool:
    pn = parent.split(".")[-1]
    return pn.endswith("Spec") or pn.endswith("Specification")


def check_rule61_spec_empty(repo_root: Path, config: dict):
    findings = []
    spec_root = repo_root.joinpath(*SPEC_GLOB_ROOT)
    if not spec_root.is_dir():
        return findings

    from lint_rules.groovy_lite import clean_source_and_strings

    for path in sorted(spec_root.rglob("*Spec.groovy")):
        try:
            raw_text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        raw_lines = raw_text.splitlines()
        _, cleaned_lines = clean_source_and_strings(raw_text)
        file_rel = str(path.relative_to(repo_root)).replace("\\", "/")

        # Collect every class declaration in file order (classes here are flat /
        # top-level, so class N's body runs from its decl line up to class N+1's).
        decls = []
        for i, cleaned in enumerate(cleaned_lines):
            m = _CLASS_RE.match(cleaned)
            if m:
                decls.append((i, m))

        for idx, (line_i, m) in enumerate(decls):
            if m.group("abstract"):
                continue                      # abstract base — legitimately no features
            if not _is_spec_parent(m.group("parent")):
                continue                      # not a Spock spec class
            raw_decl = raw_lines[line_i] if line_i < len(raw_lines) else ""
            if _SUPPRESS in raw_decl:          # deliberate marker/placeholder
                continue

            end_i = decls[idx + 1][0] if idx + 1 < len(decls) else len(cleaned_lines)
            body = cleaned_lines[line_i:end_i]
            feature_count = sum(1 for ln in body if _FEATURE_RE.match(ln))

            # Class-level @Ignore: an @Ignore among the annotations stacked directly
            # above this class decl (method-level @Ignore is legitimate and out of scope).
            class_ignored = False
            j = line_i - 1
            while j >= 0:
                above = cleaned_lines[j]
                if not above.strip():
                    j -= 1
                    continue
                if _ANNOTATION_RE.match(above):
                    if _IGNORE_RE.match(above):
                        class_ignored = True
                        break
                    j -= 1
                    continue
                break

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
