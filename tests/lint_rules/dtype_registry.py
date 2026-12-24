"""
dtype_registry.py — RULE64: every row of the parent's DTYPE_REGISTRY must point at a real driver.

WHY: DTYPE_REGISTRY in Drivers/Levoit/VeSyncIntegration.groovy is the single source of truth for
"plain" device discovery: ``dtype : [driverName, importUrl, pollMethod]``. ``addChildDevice`` binds
a child by driver NAME, so a row whose name drifts from the driver's ``definition(name:)`` (a typo,
a rename) makes discovery fail for every user of that model; a URL to a file that does not exist
breaks the parent's "install this driver" guidance; and a poll method the parent does not handle
leaves the child polling with a method the cloud rejects. None of these fail at compile time.

CHECKS (repo-level, one FAIL per broken row):
  1. The registry is found and parses; every row line of the map literal is a well-formed
     ``"KEY" : ["name", "url", "method"]`` (an unparseable row FAILs, so a row can never be
     silently skipped), and there is at least one row.
  2. The URL is ``https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/Drivers/Levoit/<file>``
     and ``<file>`` (URL-decoded) exists under Drivers/Levoit/.
  3. The driver name equals that file's ``definition(name: "...")``.
  4. The poll method is one the parent itself routes to: a string literal returned by its
     ``deviceMethodFor()`` (the fallback branches name every status method the parent handles).
"""

import re
import urllib.parse
from pathlib import Path

from lint_rules._helpers import make_finding_for_file

PARENT = "Drivers/Levoit/VeSyncIntegration.groovy"
DRIVERS_DIR = "Drivers/Levoit"
URL_PREFIX = "https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/Drivers/Levoit/"

_REGISTRY_START_RE = re.compile(r'\bDTYPE_REGISTRY\s*=\s*\[')
_ROW_RE = re.compile(r'^\s*"(?P<key>[^"]+)"\s*:\s*\[\s*"(?P<name>[^"]*)"\s*,\s*"(?P<url>[^"]*)"\s*,'
                     r'\s*"(?P<method>[^"]*)"\s*\]\s*,?\s*$')
_DEF_START_RE = re.compile(r'\bdefinition\s*\(')
_NAME_ARG_RE = re.compile(r'(?<![\w.])name\s*:\s*"([^"]+)"')
_METHOD_FOR_RE = re.compile(r'\bdeviceMethodFor\s*\([^)]*\)\s*\{')
_RETURN_LIT_RE = re.compile(r'\breturn\s+"(\w+)"')


def _fail(rule_suffix, title, lineno, context, why, fix, file_str=PARENT):
    return make_finding_for_file(
        severity="FAIL", rule_id=f"RULE64_{rule_suffix}", title=title, file_str=file_str,
        lineno=lineno, context=context, why=why, fix=fix)


def _block(text, open_pos, open_ch, close_ch):
    depth = 0
    for i in range(open_pos, len(text)):
        if text[i] == open_ch:
            depth += 1
        elif text[i] == close_ch:
            depth -= 1
            if depth == 0:
                return i
    return -1


def parse_registry(parent_text):
    """``(rows, bad_lines, start_line)``: rows are ``(line, key, name, url, method)``; bad_lines are
    ``(line, text)`` of row-looking lines that did not parse. ``rows`` is None if not found.
    Parsed from comment-stripped text (line count preserved), so a trailing `// note` on a row
    is fine and a commented-out `// DTYPE_REGISTRY = [` cannot anchor the parse."""
    from lint_rules.groovy_lite import clean_source
    _, lines = clean_source(parent_text)
    parent_text = "\n".join(lines)
    m = _REGISTRY_START_RE.search(parent_text)
    if not m:
        return None, [], 0
    open_pos = m.end() - 1
    close = _block(parent_text, open_pos, "[", "]")
    if close == -1:
        return None, [], 0
    start_line = parent_text.count("\n", 0, open_pos) + 1
    rows, bad = [], []
    body = parent_text[open_pos + 1:close]
    for offset, line in enumerate(body.split("\n")):
        lineno = start_line + offset
        stripped = line.strip()
        if not stripped or stripped.startswith("//"):
            continue
        rm = _ROW_RE.match(line)
        if rm:
            rows.append((lineno, rm["key"], rm["name"], rm["url"], rm["method"]))
        else:
            bad.append((lineno, stripped))   # any other non-comment line in the literal
    return rows, bad, start_line


def definition_name(driver_text):
    """The ``name:`` argument of the driver's ``definition(...)`` (comments ignored), or None."""
    from lint_rules.groovy_lite import strip_block_comments, strip_line_comments
    code = "\n".join(strip_line_comments(strip_block_comments(driver_text).splitlines()))
    m = _DEF_START_RE.search(code)
    if not m:
        return None
    close = _block(code, m.end() - 1, "(", ")")
    nm = _NAME_ARG_RE.search(code[m.end():close if close != -1 else None])
    return nm.group(1) if nm else None


def parent_poll_methods(parent_text):
    """String literals returned by the parent's deviceMethodFor() (comments ignored)."""
    from lint_rules.groovy_lite import clean_source
    _, lines = clean_source(parent_text)
    parent_text = "\n".join(lines)
    m = _METHOD_FOR_RE.search(parent_text)
    if not m:
        return set()
    close = _block(parent_text, m.end() - 1, "{", "}")
    return set(_RETURN_LIT_RE.findall(parent_text[m.end():close if close != -1 else None]))


def check_rule64_dtype_registry(repo_root: Path, config: dict):
    parent_path = repo_root / PARENT
    if not parent_path.exists():
        return []
    text = parent_path.read_text(encoding="utf-8", errors="replace")
    lines = text.splitlines()
    rows, bad, start_line = parse_registry(text)
    if rows is None or not rows:
        return [_fail("registry_missing", "DTYPE_REGISTRY not found, or it has no rows", start_line,
                      "", "RULE64 cannot check discovery rows it cannot read.",
                      "Keep DTYPE_REGISTRY as a `@Field static final Map DTYPE_REGISTRY = [ ... ]` "
                      "literal with one `\"KEY\" : [name, url, method]` row per line.")]
    findings = []
    for lineno, line in bad:
        findings.append(_fail("row_unparseable", "DTYPE_REGISTRY row does not parse", lineno, line[:160],
                              "RULE64 checks every row; a row it cannot read would go unchecked.",
                              "Write the row as `\"KEY\" : [\"driver name\", \"url\", \"pollMethod\"],` "
                              "on one line."))
    supported = parent_poll_methods(text)
    for lineno, key, name, url, method in rows:
        ctx = lines[lineno - 1].strip()[:160] if lineno <= len(lines) else ""
        if not url.startswith(URL_PREFIX) or "/" in url[len(URL_PREFIX):]:
            findings.append(_fail("url", f"DTYPE_REGISTRY['{key}'] URL is not a Drivers/Levoit raw URL "
                                         f"on this repo's main branch", lineno, ctx,
                                  "The parent hands this URL to users as the driver to install.",
                                  f"Use {URL_PREFIX}<DriverFile>.groovy."))
            continue
        fname = urllib.parse.unquote(url[len(URL_PREFIX):])
        target = repo_root / DRIVERS_DIR / fname
        if not target.is_file():
            findings.append(_fail("url", f"DTYPE_REGISTRY['{key}'] URL names {fname}, which does not "
                                         f"exist under {DRIVERS_DIR}/", lineno, ctx,
                                  "A user following the parent's guidance would fetch a 404.",
                                  "Point the URL at the driver file that implements this model."))
        else:
            actual = definition_name(target.read_text(encoding="utf-8", errors="replace"))
            if actual != name:
                findings.append(_fail(
                    "driver_name",
                    f"DTYPE_REGISTRY['{key}'] driver name '{name}' does not match {fname}'s "
                    f"definition(name: '{actual}')", lineno, ctx,
                    "addChildDevice binds the child by driver name; a mismatch makes discovery "
                    "fail for every user of this model.",
                    "Copy the name verbatim from the driver's definition() (never rename a "
                    "shipped driver: BP9)."))
        if method not in supported:
            findings.append(_fail(
                "poll_method",
                f"DTYPE_REGISTRY['{key}'] poll method '{method}' is not one the parent routes to "
                f"({', '.join(sorted(supported)) or 'none found'})", lineno, ctx,
                "The child would be polled with a method the parent's poll routing never uses, "
                "usually a typo the cloud rejects.",
                "Use the status method this device family answers (pyvesync's get_details "
                "method), and make sure deviceMethodFor() handles it."))
    return findings
