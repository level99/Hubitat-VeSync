"""
Every text write in tools/ must pin its line ending.

The repo stores text as LF (.gitattributes). Python's text-mode writes
translate "\\n" to the platform separator, so a generator run on Windows
silently rewrites a whole tracked file as CRLF. The class is "a text-mode
write in a repo tool that does not pin newline= to a literal "\\n" or the
empty string":
Path.write_text(...) or open(..., <write mode without "b">) with no newline
keyword, newline=None, or a non-literal value such as os.linesep. This test
finds every such call by AST, so a new tool cannot reintroduce it.
"""

import ast
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parent.parent
TOOLS_DIR = REPO_ROOT / "tools"


MODE_CHARS = set("rwxabt+")


def _mode_of(call: ast.Call):
    """Return the literal mode string of an open() call, or None if not literal.

    Builtin open(file, mode) carries the mode second; Path.open(mode) carries it
    first. For a method-style .open() take the first positional that is a
    mode-shaped string literal.
    """
    mode = None
    if isinstance(call.func, ast.Attribute):
        for arg in call.args[:2]:
            if (isinstance(arg, ast.Constant) and isinstance(arg.value, str)
                    and arg.value and set(arg.value) <= MODE_CHARS):
                mode = arg
                break
    elif len(call.args) >= 2:
        mode = call.args[1]
    for kw in call.keywords:
        if kw.arg == "mode":
            mode = kw.value
    if mode is None:
        return "r"
    if isinstance(mode, ast.Constant) and isinstance(mode.value, str):
        return mode.value
    return None  # dynamic mode: flag it, the author must pin newline anyway


# newline="\n" and newline="" both write "\n" untranslated. None (the default) and
# anything dynamic such as os.linesep can produce CRLF on Windows.
SAFE_NEWLINES = {"\n", ""}


def _pins_lf(call: ast.Call) -> bool:
    """True if the call passes newline= as the literal "\\n" or ""."""
    for kw in call.keywords:
        if kw.arg == "newline":
            return isinstance(kw.value, ast.Constant) and kw.value.value in SAFE_NEWLINES
    return False


def unpinned_text_writes(source: str) -> list[int]:
    """Line numbers of text-mode writes that do not pin newline= to "\\n" or ""."""
    hits = []
    for node in ast.walk(ast.parse(source)):
        if not isinstance(node, ast.Call):
            continue
        has_newline = _pins_lf(node)
        func = node.func
        if isinstance(func, ast.Attribute) and func.attr == "write_text":
            if not has_newline:
                hits.append(node.lineno)
        elif (isinstance(func, ast.Name) and func.id == "open") or (
            isinstance(func, ast.Attribute) and func.attr == "open"
        ):
            mode = _mode_of(node)
            writes = mode is None or any(c in mode for c in "wax+")
            if writes and (mode is None or "b" not in mode) and not has_newline:
                hits.append(node.lineno)
    return hits


@pytest.mark.parametrize("src", [
    'p.write_text(s, encoding="utf-8")',
    'open(p, "w", encoding="utf-8")',
    "open(p, mode='a')",
    'Path(x).open("w")',
    'open(p, "r+")',
    "open(p, m)",
    'p.write_text(s, encoding="utf-8", newline=None)',
    'open(p, "w", encoding="utf-8", newline=None)',
    'p.write_text(s, encoding="utf-8", newline=os.linesep)',
    'open(p, "w", newline=os.linesep)',
    'p.write_text(s, newline="\\r\\n")',
])
def test_must_catch(src):
    assert unpinned_text_writes(src) == [1]


@pytest.mark.parametrize("src", [
    'p.write_text(s, encoding="utf-8", newline="\\n")',
    'open(p, "w", encoding="utf-8", newline="\\n")',
    'open(p, "w", encoding="utf-8", newline="")',
    'p.write_text(s, newline="")',
    'open(p, "wb")',
    'open(p, encoding="utf-8")',
    'open(p, "r")',
    "p.write_bytes(b)",
    "p.read_text()",
])
def test_must_not_catch(src):
    assert unpinned_text_writes(src) == []


def test_tools_have_no_unpinned_text_writes():
    files = sorted(TOOLS_DIR.rglob("*.py"))
    assert files, f"no tool sources found under {TOOLS_DIR}"
    offenders = []
    for f in files:
        for line in unpinned_text_writes(f.read_text(encoding="utf-8")):
            offenders.append(f"{f.relative_to(REPO_ROOT).as_posix()}:{line}")
    assert offenders == [], (
        "text-mode write without newline= (writes CRLF on Windows): " + ", ".join(offenders)
    )
