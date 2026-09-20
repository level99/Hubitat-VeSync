"""
docverify.py — RULE59: keep the index/authoring docs HONEST — they may name only
things that EXIST, and a self-referential catalog's declared extent must match its
actual entries.

WHY: this is a 100%-LLM-maintained codebase where the docs ARE the working memory —
a doc that cites a removed RULE, links a moved file, or claims "BP1–BP29" when the
catalog defines BP30 silently misleads every future session. Hand-maintained counts
and cross-references drift; this rule turns that drift into a build-time FAIL.

Scope is DELIBERATELY TIGHT and NON-DUPLICATIVE:
  - Driver ↔ manifest ↔ README existence/consistency is already owned by RULE18
    (manifest_consistency), RULE19 (doc_sync), RULE21 (readme_devices_sync). This rule
    does NOT re-check those.
  - Per DOCS-HYGIENE "a live number lives in exactly ONE place": this rule does NOT
    police restated counts across docs (the fix for those is to de-number the
    restatement, not to check it). It checks only the ONE authoritative extent — the
    BP catalog's own title vs its own entries.

Three checks:
  1. BP-catalog internal consistency — docs/BUG-PATTERNS.md's title range `BP1–BPN`
     high-end must equal the highest `## BPN` heading actually defined in the file.
  2. RULE-id existence — every `RULE<N>` token (word-bounded, so `RULE99_example`
     placeholders are excluded) in an index doc must be a rule actually defined by a
     `def check_rule<N>` in tests/lint_rules/*.py.
  3. Doc cross-ref existence — every relative Markdown link to a `.md` file in an
     index doc must resolve on disk (fragments stripped; external/URL links skipped).

INDEX_DOCS is the set kept honest. DOCS-HYGIENE.md is included so its own examples stay
valid (use a real RULE id or the literal `RULE-N` placeholder, never a fake `RULE<digits>`).
"""

import re
import urllib.parse
from pathlib import Path
from lint_rules._helpers import make_finding_for_file

# Docs whose cross-references + RULE citations are kept honest.
INDEX_DOCS = [
    "CLAUDE.md",
    "CONTRIBUTING.md",
    "README.md",
    "docs/BUG-PATTERNS.md",
    "docs/DOCS-HYGIENE.md",
]

BUG_PATTERNS_DOC = "docs/BUG-PATTERNS.md"
LINT_RULES_DIR = "tests/lint_rules"

_BP_HEADING_RE = re.compile(r'^#{1,6}\s*BP(\d+)\b', re.MULTILINE)
# The catalog's declared extent, e.g. "# Bug-Pattern Catalog (BP1–BP30)" / "BP1-30".
_BP_TITLE_RANGE_RE = re.compile(r'\bBP\s*1\s*[–\-]\s*(?:BP\s*)?(\d+)\b')
# A defined lint rule: `def check_rule58_...`.
_CHECK_RULE_DEF_RE = re.compile(r'\bdef\s+check_rule(\d+)\b')
# A RULE citation in prose. Word-bounded so `RULE99_example` (99 followed by `_`, a word
# char, yields no boundary) is NOT matched — only bare `RULE<N>` references are.
_RULE_CITE_RE = re.compile(r'\bRULE(\d+)\b')
# A relative Markdown link to a .md file: `](path/to/x.md)` or `](x.md#anchor)`.
_MD_LINK_RE = re.compile(r'\]\(([^)\s]+?\.md)(?:#[^)]*)?\)')


def _line_of(text, idx):
    return text.count("\n", 0, idx) + 1


def check_rule59_docverify(repo_root: Path, config: dict):
    findings = []

    # --- derive the authoritative sets ------------------------------------------
    bp_doc_path = repo_root / BUG_PATTERNS_DOC
    max_bp = None
    if bp_doc_path.exists():
        bp_text = bp_doc_path.read_text(encoding="utf-8", errors="replace")
        bp_nums = [int(m) for m in _BP_HEADING_RE.findall(bp_text)]
        if bp_nums:
            max_bp = max(bp_nums)

    defined_rules = set()
    rules_dir = repo_root / LINT_RULES_DIR
    if rules_dir.is_dir():
        for rf in rules_dir.glob("*.py"):
            try:
                defined_rules |= {
                    int(n) for n in _CHECK_RULE_DEF_RE.findall(
                        rf.read_text(encoding="utf-8", errors="replace"))
                }
            except OSError:
                pass

    # --- Check 1: BP-catalog internal consistency -------------------------------
    if bp_doc_path.exists() and max_bp is not None:
        # Only the FIRST title-range occurrence is the catalog's declared extent; a
        # later "BP1-23" subset reference in prose is legitimate and not checked.
        m = _BP_TITLE_RANGE_RE.search(bp_text)
        if m and int(m.group(1)) != max_bp:
            findings.append(make_finding_for_file(
                severity="FAIL",
                rule_id="RULE59_bp_catalog_extent",
                title=(f"BUG-PATTERNS.md title declares BP1–BP{m.group(1)} but the catalog "
                       f"defines up to BP{max_bp}"),
                file_str=BUG_PATTERNS_DOC,
                lineno=_line_of(bp_text, m.start()),
                context=m.group(0),
                why="RULE59: the catalog's declared extent must match its actual highest "
                    "BP entry, so the one authoritative BP count never drifts from reality.",
                fix=f"Update the title range to BP1–BP{max_bp} (or add the missing BP entry).",
            ))

    # --- Checks 2 & 3: per index doc --------------------------------------------
    for rel in INDEX_DOCS:
        doc_path = repo_root / rel
        if not doc_path.exists():
            continue
        text = doc_path.read_text(encoding="utf-8", errors="replace")

        # Check 2: every cited RULE<N> is defined.
        if defined_rules:
            seen = set()
            for m in _RULE_CITE_RE.finditer(text):
                n = int(m.group(1))
                if n in defined_rules or n in seen:
                    continue
                seen.add(n)
                findings.append(make_finding_for_file(
                    severity="FAIL",
                    rule_id="RULE59_rule_id_exists",
                    title=f"doc cites RULE{n}, which is not defined in {LINT_RULES_DIR}/",
                    file_str=rel,
                    lineno=_line_of(text, m.start()),
                    context=text.splitlines()[_line_of(text, m.start()) - 1].strip()[:160],
                    why=f"RULE59: a cited RULE id must resolve to a real `def check_rule{n}` — "
                        "a reference to a removed/renamed/typo'd rule misleads the reader.",
                    fix=f"Fix the citation, or add the rule. (Illustrative examples must use the "
                        f"literal `RULE-N` placeholder, never a fake `RULE<digits>` token.)",
                ))

        # Check 3: every relative .md cross-ref resolves.
        for m in _MD_LINK_RE.finditer(text):
            link = m.group(1)
            if "://" in link or link.startswith("#") or link.startswith("mailto:"):
                continue
            target = doc_path.parent / urllib.parse.unquote(link)
            if not target.exists():
                findings.append(make_finding_for_file(
                    severity="FAIL",
                    rule_id="RULE59_doc_crossref_exists",
                    title=f"doc links to '{link}', which does not resolve on disk",
                    file_str=rel,
                    lineno=_line_of(text, m.start()),
                    context=m.group(0),
                    why="RULE59: a Markdown cross-reference to a missing file is a dead pointer — "
                        "the index must name only things that exist.",
                    fix="Fix the link path, or restore/rename the target file.",
                ))

    return findings
