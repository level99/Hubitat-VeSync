"""
readme_lib_parity.py — RULE65: README.md's manual-install library table lists exactly the
shared libraries in Drivers/Levoit/.

WHY: a manual (non-HPM) install must paste every library a driver ``#include``s before the
driver, or the driver fails to save. The README table is the only list a manual installer
sees. When a library was added (LevoitV2AirLib for EverestAir / Sprout Air) the table was not
updated, so a manual install of those drivers failed with an "unresolved library" error. The
library set on disk is the authority; this rule makes the table follow it.

PREDICATE: the README table whose header row starts with ``| Library file |`` must contain one
row per Hubitat library file in ``Drivers/Levoit/`` (a file whose comment-free text declares
``library(``, whatever its name) and no other, and each row's ``#include`` cell must be
``level99.<name>`` where ``<name>`` is that file's ``library(name: "...")``. FAIL on a missing
row, an extra row, a wrong include name, a library whose ``name:`` cannot be read, or a missing
table.
"""

import re
from pathlib import Path

from lint_rules._helpers import make_finding_for_file

README = "README.md"
DRIVERS_DIR = "Drivers/Levoit"

_HEADER_RE = re.compile(r'^\|\s*Library file\s*\|', re.IGNORECASE)
_ROW_RE = re.compile(r'^\|\s*`?(?P<file>[^`|]+?)`?\s*\|\s*`?(?P<inc>[^`|]+?)`?\s*\|\s*$')
_LIB_NAME_RE = re.compile(r'^\s*library\s*\(.*?\bname\s*:\s*"(\w+)"', re.MULTILINE | re.DOTALL)


def readme_library_rows(readme_text):
    """``(header_line, {file: (include, line)})`` for the manual-install table, or (None, {})."""
    lines = readme_text.splitlines()
    for i, line in enumerate(lines):
        if _HEADER_RE.match(line):
            rows = {}
            for j in range(i + 1, len(lines)):
                row = lines[j].strip()
                if not row.startswith("|"):
                    break
                if re.match(r'^\|[\s:|-]+\|?$', row):
                    continue                      # the |---|---| separator
                m = _ROW_RE.match(row)
                if m:
                    rows[m["file"].strip()] = (m["inc"].strip(), j + 1)
            return i + 1, rows
    return None, {}


def disk_libraries(repo_root: Path):
    """``{file name: library name or None}`` for every Hubitat library file in Drivers/Levoit/
    (selected by its `library(` declaration, comments ignored, not by the file name); None when
    the declaration's ``name:`` cannot be read."""
    from lint_rules._helpers import is_library_file
    from lint_rules.groovy_lite import clean_source
    out = {}
    for p in sorted((repo_root / DRIVERS_DIR).glob("*.groovy")):
        text = p.read_text(encoding="utf-8", errors="replace")
        code, _ = clean_source(text)
        if not is_library_file(code):
            continue
        m = _LIB_NAME_RE.search(code)
        out[p.name] = m.group(1) if m else None
    return out


def check_rule65_readme_lib_parity(repo_root: Path, config: dict):
    readme_path = repo_root / README
    if not readme_path.exists() or not (repo_root / DRIVERS_DIR).is_dir():
        return []
    libs = disk_libraries(repo_root)
    if not libs:
        return []
    header_line, rows = readme_library_rows(readme_path.read_text(encoding="utf-8", errors="replace"))
    why = ("RULE65: a manual install pastes exactly the libraries this table lists; a library "
           "missing here makes every driver that #includes it fail to save.")
    if header_line is None:
        return [make_finding_for_file(
            severity="FAIL", rule_id="RULE65_readme_lib_parity",
            title="README.md has no manual-install library table (`| Library file | ... |`)",
            file_str=README, lineno=0, context="", why=why,
            fix="Restore the table under 'Manual install (no HPM)', one row per Drivers/Levoit/*Lib.groovy.")]
    findings = []
    for fname, lib_name in libs.items():
        expected = f"level99.{lib_name}" if lib_name else None
        if lib_name is None:
            findings.append(make_finding_for_file(
                severity="FAIL", rule_id="RULE65_readme_lib_parity",
                title=f"{DRIVERS_DIR}/{fname} declares library(...) but its name: cannot be read",
                file_str=f"{DRIVERS_DIR}/{fname}", lineno=0, context="", why=why,
                fix='Declare it as `library(name: "<Name>", namespace: "level99", ...)`.'))
        if fname not in rows:
            findings.append(make_finding_for_file(
                severity="FAIL", rule_id="RULE65_readme_lib_parity",
                title=f"README.md library table is missing {fname}",
                file_str=README, lineno=header_line, context="", why=why,
                fix=f"Add the row `| `{fname}` | `{expected}` |`."))
        elif expected and rows[fname][0] != expected:
            findings.append(make_finding_for_file(
                severity="FAIL", rule_id="RULE65_readme_lib_parity",
                title=f"README.md lists {fname} as `{rows[fname][0]}`, but its library name is "
                      f"`{expected}`",
                file_str=README, lineno=rows[fname][1], context="", why=why,
                fix=f"Set the #include cell to `{expected}`."))
    for fname, (_inc, line) in rows.items():
        if fname not in libs:
            findings.append(make_finding_for_file(
                severity="FAIL", rule_id="RULE65_readme_lib_parity",
                title=f"README.md library table lists {fname}, which is not a library in {DRIVERS_DIR}/",
                file_str=README, lineno=line, context="", why=why,
                fix="Remove the row, or fix the file name."))
    return findings
