"""
_helpers.py — Shared utility functions for lint rule modules.

Keep this module dependency-free (stdlib only) so it can be imported by any
rule without pulling in third-party packages.
"""

import re
from pathlib import Path


# ---------------------------------------------------------------------------
# Finding builder — REQUIRED for all lint rules
# ---------------------------------------------------------------------------

def make_finding(severity, rule_id, title, file_rel, lineno, raw_lines, why, fix):
    """
    Build a finding dict with all required keys.

    Parameters
    ----------
    severity : str
        'FAIL' or 'WARN'.  lint.py counts exit-status by this key — omitting it
        produces a silently non-gating rule (false-green ``lint --strict``).
    rule_id : str
        Machine-readable rule identifier, e.g. ``'RULE33_case_sensitivity'``.
    title : str
        Short human-readable description shown in lint output.
    file_rel : str
        Repo-relative file path with forward slashes, e.g.
        ``'Drivers/Levoit/LevoitVital200S.groovy'``.
    lineno : int
        1-based line number of the finding.
    raw_lines : list[str]
        The file's raw source lines (as returned by ``path.read_text().splitlines()``).
        Used to build the context snippet; the list is never mutated.
    why : str
        One-sentence (or short paragraph) rationale — explains WHY this is wrong.
    fix : str
        Suggested corrective action — shown verbatim in lint output.

    Returns
    -------
    dict
        Keys: severity, rule_id, title, file, line, context, why, fix.
    """
    if severity not in ('FAIL', 'WARN'):
        raise ValueError(f"make_finding: invalid severity {severity!r} (must be 'FAIL' or 'WARN')")
    start = max(0, lineno - 2)
    end = min(len(raw_lines), lineno + 1)
    context = '\n'.join(f"    {raw_lines[i]}" for i in range(start, end))
    return {
        'severity': severity,
        'rule_id': rule_id,
        'title': title,
        'file': file_rel,
        'line': lineno,
        'context': context,
        'why': why,
        'fix': fix,
    }


def make_finding_for_path(severity, rule_id, title, path, rel_base, lineno, lines, why, fix):
    """
    Convenience wrapper for rules that receive a ``pathlib.Path`` + ``rel_base``.

    Converts ``path`` to a repo-relative forward-slash string, then delegates to
    ``make_finding``.  Inherits the ``severity`` ValueError gate from ``make_finding``.

    Parameters
    ----------
    path : pathlib.Path
        Absolute path to the source file being linted.
    rel_base : pathlib.Path
        Repository root — used to compute the relative path.
    lines : list[str]
        The file's raw source lines (same as ``make_finding``'s ``raw_lines``).
    All other parameters: identical to ``make_finding``.
    """
    file_rel = repo_relative(path, rel_base)
    return make_finding(severity, rule_id, title, file_rel, lineno, lines, why, fix)


def repo_relative(path, repo_root) -> str:
    """
    ``path`` relative to ``repo_root`` as a forward-slash string, robust to the two
    being spelled differently.

    On Windows a mapped drive (``Z:\\...``) and its UNC target (``\\\\server\\share\\...``)
    name the same directory, and ``Path.resolve()`` returns the UNC spelling, so a
    resolved file path is not "under" an unresolved root and ``relative_to`` raises
    ``ValueError``. Try the paths as given, then both resolved; if they still do not
    nest (the file really lies outside the repo), return the path itself in posix form
    rather than crashing the lint run.
    """
    path, repo_root = Path(path), Path(repo_root)
    try:
        return path.relative_to(repo_root).as_posix()
    except ValueError:
        pass
    try:
        return path.resolve().relative_to(repo_root.resolve()).as_posix()
    except (ValueError, OSError):
        return path.as_posix()


def make_finding_for_file(severity, rule_id, title, file_str, lineno, context, why, fix):
    """
    Builder for repo-level rules that supply a pre-computed repo-relative file
    string and a single-line context snippet.

    Builds the finding dict **directly** — does NOT delegate to ``make_finding``
    and does NOT use ``make_finding``'s window-range logic.  This is intentional:
    ``make_finding``'s window uses ``range(lineno-2, min(len(raw_lines), lineno+1))``;
    when ``raw_lines`` is a 1-element synthetic list, that range is empty for any
    ``lineno > 2``, silently discarding the caller's context.  By storing
    ``context`` verbatim in the dict, this function preserves the caller-supplied
    snippet for all line numbers.

    Has its own inline severity gate (mirroring ``make_finding``'s).
    ``lint.py``'s post-collection ``_assert_all_severities_valid`` is the backstop.

    Parameters
    ----------
    file_str : str
        Repo-relative file path with forward slashes.
    lineno : int
        1-based line number of the finding.
    context : str
        Single-line context snippet (typically the source line at ``lineno``).
        Stored verbatim; never passed through a window-range computation.
    All other parameters: identical to ``make_finding``.
    """
    # Severity gate intentionally mirrors make_finding's gate (keep in sync);
    # lint.py's post-collection _assert_all_severities_valid is the real backstop.
    if severity not in ('FAIL', 'WARN'):
        raise ValueError(f"make_finding_for_file: invalid severity {severity!r} (must be 'FAIL' or 'WARN')")
    return {
        'severity': severity,
        'rule_id': rule_id,
        'title': title,
        'file': file_str,
        'line': lineno,
        'context': context if context else '',
        'why': why,
        'fix': fix,
    }


# ---------------------------------------------------------------------------
# String-list config values (blocked_domains, blocked_terms)
# ---------------------------------------------------------------------------

def malformed_string_list(raw):
    """None if `raw` is absent or a list of non-empty strings, else a description.

    A bare string must never be iterated as a list: "Zebra Lamp" or "*.x.invalid"
    would become one-character patterns that match nearly every line."""
    if raw is None:
        return None
    if not isinstance(raw, list):
        return f"must be a YAML list of strings, got {type(raw).__name__}: {raw!r}"
    bad = [t for t in raw if not (isinstance(t, str) and t.strip())]
    if bad:
        return f"must hold only non-empty strings, got {bad!r}"
    return None


def config_file_label(config: dict, repo_root: Path) -> str:
    """Repo-relative path of the config file lint loaded (lint.load_config records it)."""
    cfg = config.get('_config_path') or "tests/lint_config.yaml"
    try:
        return Path(cfg).resolve().relative_to(Path(repo_root).resolve()).as_posix()
    except ValueError:
        return str(cfg)


# ---------------------------------------------------------------------------
# Library-file detection
# ---------------------------------------------------------------------------

# Hubitat library files use `library(...)` instead of `definition(...)`.
# A file is a library if it contains a top-level `library(` block.
LIBRARY_BLOCK_RE = re.compile(r'^\s*library\s*\(', re.MULTILINE)


def is_library_file(source_text: str) -> bool:
    """
    Returns True if *source_text* is a Hubitat library (uses ``library()``
    instead of ``definition()``).

    Use this to skip library files in rules that only apply to driver files.
    The canonical example is ``LevoitDiagnosticsLib.groovy`` — it lives under
    ``Drivers/Levoit/`` but is not a device driver and should not be checked by
    driver-level structural rules (RULE25 watchdog, RULE28 diagnostics presence,
    RULE18 manifest drivers-key check, RULE19 readme doc-sync).
    """
    return bool(LIBRARY_BLOCK_RE.search(source_text))


# ---------------------------------------------------------------------------
# #include directive resolution
# ---------------------------------------------------------------------------

# Matches `#include level99.LibraryName` at start of a line.
_INCLUDE_PATTERN = re.compile(r'^#include\s+([\w.]+)\s*$', re.MULTILINE)

# Module-level cache keyed by resolved Path so each lib file is read at most
# once per lint process invocation.
_lib_text_cache: dict = {}


def resolve_lib_path(ns_and_name: str, driver_path: Path) -> "Path | None":
    """
    Resolve a ``#include level99.<LibName>`` directive to the library file on disk.

    Convention: namespace ``level99``, library name ``LevoitChildBase`` ->
    ``Drivers/Levoit/LevoitChildBaseLib.groovy`` (sibling of the driver file).

    Returns None if the file cannot be found.
    """
    parts = ns_and_name.split('.', 1)
    if len(parts) != 2 or parts[0] != 'level99':
        return None
    lib_name = parts[1]
    lib_filename = f"{lib_name}Lib.groovy"
    candidate = driver_path.parent / lib_filename
    if candidate.exists():
        return candidate
    return None


def included_lib_texts(raw_text: str, driver_path: Path) -> list:
    """
    Return the raw text of every library file ``#include``'d by *raw_text*.

    Results are cached per resolved path; missing/unresolvable includes are
    silently skipped.  The returned list contains one string per resolved lib.
    """
    texts = []
    for m in _INCLUDE_PATTERN.finditer(raw_text):
        ns_and_name = m.group(1)
        lib_path = resolve_lib_path(ns_and_name, driver_path)
        if lib_path is None:
            continue
        if lib_path not in _lib_text_cache:
            try:
                _lib_text_cache[lib_path] = lib_path.read_text(encoding='utf-8')
            except OSError:
                _lib_text_cache[lib_path] = ''
        text = _lib_text_cache[lib_path]
        if text:
            texts.append(text)
    return texts


def included_lib_files(raw_text: str, driver_path: Path) -> list:
    """
    Return ``(lib_path, lib_text)`` pairs for every library file
    ``#include``'d by *raw_text*.

    Like ``included_lib_texts()`` but preserves the resolved ``Path`` for
    each library so callers can attribute findings to the correct source file
    rather than the driver that includes it.

    Results share the same module-level ``_lib_text_cache`` as
    ``included_lib_texts()`` — each library file is read at most once per
    lint invocation regardless of which helper is called first.

    Missing/unresolvable includes are silently skipped.
    """
    pairs = []
    for m in _INCLUDE_PATTERN.finditer(raw_text):
        ns_and_name = m.group(1)
        lib_path = resolve_lib_path(ns_and_name, driver_path)
        if lib_path is None:
            continue
        if lib_path not in _lib_text_cache:
            try:
                _lib_text_cache[lib_path] = lib_path.read_text(encoding='utf-8')
            except OSError:
                _lib_text_cache[lib_path] = ''
        text = _lib_text_cache[lib_path]
        if text:
            pairs.append((lib_path, text))
    return pairs
