"""
lib_hook_contract.py — RULE58: a driver that ``#include``s a shared library MUST provide the
host hooks that library calls back into, with an arity the library's call can bind to — either
defined in the driver itself, or supplied by another library the driver also includes — and MUST
include the libraries that library depends on.

WHY: the shared libs call back into host-provided "hook" methods (LevoitV2Air calls
``getValidModes()`` and ``applyStatus(status)``; LevoitCorePurifier calls ``getSpeedBands()`` /
``supportsAutoMode()`` / ``supportedFanSpeedsJson()``; LevoitChildBase's ``ensureSwitchOn()``
calls ``on()``). ``#include`` is a textual paste, so a driver that forgets a hook COMPILES fine and
then throws ``MissingMethodException`` on the first command a user issues — a BP1-class "silently
dead until used" bug, one level up. This rule turns that runtime crash into a build-time FAIL.

TWO HALVES, so the contract table can never drift from the libraries:
  1. Per DRIVER (a non-``library()`` ``.groovy`` under ``Drivers/Levoit/``): for every included
     library with a LIB_CONTRACTS row, each ``requires_libs`` entry must also be included, and each
     hook must be defined (top-level method, comments and string contents ignored) in the driver
     or in any library it includes, with a parameter list that accepts the hook's argument count.
  2. Per LIBRARY (a ``library()`` file under ``Drivers/Levoit/``): its row must exist and its
     ``hooks`` must equal the DERIVED set — every unqualified call ``name(...)`` in the library
     that no file in its include chain (the library itself plus its ``requires_libs``) defines,
     minus the library's own parameter/local-closure names and the Groovy keywords / Hubitat
     platform methods in PLATFORM_CALLS — with the arity the library calls it with. A library that
     starts calling a new host method therefore FAILs here until the row names it, and the per-
     driver half then holds every includer to it.
     By convention a library calls each hook with ONE argument count throughout, and the row
     records that count. A library that calls a hook at two counts FAILs even when one of them
     matches the row, and even though a host could accept both with an optional parameter
     (``def applyStatus(status = null)``): the per-driver half checks only the row's count, so a
     second count would go unchecked on every includer.

Definitions are found on text with comments stripped AND string contents blanked, at brace depth
0 only, so a hook name inside a (multiline) string, a commented-out ``def``, or a call statement is
never counted as a definition. Includes are read from comment-stripped text with the anchored
``^#include`` form, so a commented-out include is ignored. Library detection is
``_helpers.is_library_file()`` (an anchored ``library(`` line), so a driver whose history comment
says "shared library (Phase 2)" is still checked.

Calls counted by the derivation: ``name(`` and ``this.name(``; a handler named by string in
``runIn`` / ``runInMillis`` / ``schedule`` / ``runEvery*``; inside a method, a name that is one of
THAT method's parameters or local closures is a local call, not a host call.

Waivers: DRIVER_WAIVERS lists single (library, hook) or (library, "requires:<dep>") pairs per
driver file; everything else on that file is still checked, and an unused waiver FAILs.

Limits: a call made only inside a GString ``${...}`` is not seen by the derivation (string contents
are blanked); a hook defined via ``metaClass`` or a closure property is not recognised; a call
through another receiver (``parent.x(``, ``device.x(``) is not a host call and is not counted.
"""

import re
from pathlib import Path
from lint_rules._helpers import (
    make_finding_for_file, is_library_file, repo_relative, resolve_lib_path,
)
from lint_rules.groovy_lite import clean_source, clean_source_and_strings, find_matching_brace

DRIVER_DIR_FRAGMENT = "Drivers/Levoit/"

_BASE = ["LevoitDiagnostics", "LevoitChildBase"]

# library name (level99.<X>) -> the libraries it is written against, and the host hooks it calls
# (name -> the argument count of its call). Half 2 of this rule proves `hooks` equals what the
# library actually calls; update the row in the same diff as the library change.
LIB_CONTRACTS = {
    "LevoitDiagnostics":    {"requires_libs": [], "hooks": {}},
    "LevoitChildBase":      {"requires_libs": ["LevoitDiagnostics"], "hooks": {"on": 0}},
    "LevoitCorePurifier":   {"requires_libs": _BASE,
                             "hooks": {"getSpeedBands": 0, "supportsAutoMode": 0,
                                       "supportedFanSpeedsJson": 0}},
    "LevoitCoreAQPurifier": {"requires_libs": _BASE + ["LevoitCorePurifier"],
                             "hooks": {"getAutoModes": 0}},
    "LevoitV2Air":          {"requires_libs": _BASE,
                             "hooks": {"getValidModes": 0, "applyStatus": 1}},
    "LevoitVitalPurifier":  {"requires_libs": _BASE, "hooks": {"applyStatus": 1}},
    "LevoitFan":            {"requires_libs": _BASE, "hooks": {"applyStatus": 1}},
    "LevoitHumidifier":     {"requires_libs": _BASE,
                             "hooks": {"powerPayload": 1, "applyStatus": 1,
                                       "preservedStateKeys": 0, "afterPowerWrite": 1}},
}

# Per-driver waivers, each one specific requirement: (library, hook) for a host hook, or
# (library, "requires:<dep>") for a dependency library. Anything not listed is still checked, so
# a waived driver that later includes a family library is held to that library's full contract.
# A waiver that stops matching FAILs as stale.
DRIVER_WAIVERS = {
    # The virtual test parent includes LevoitChildBase only for its logging helpers (logDebug,
    # logInfo, logWarn, logError, logDebugOff, ensureDebugWatchdog). It never calls the ChildBase
    # methods that need on() (ensureSwitchOn) or LevoitDiagnostics' recordError() (httpOk,
    # reportWriteFailure, reportWriteError).
    "VeSyncIntegrationVirtual.groovy": {
        ("LevoitChildBase", "on"): "dev-tool parent; never calls ensureSwitchOn()",
        ("LevoitChildBase", "requires:LevoitDiagnostics"): "dev-tool parent; never calls httpOk/report helpers",
    },
}

# What a waived file must NOT call for its waivers to hold is derived each run (see
# waiver_preconditions): every method of the waived library that reaches a waived target (the
# hook, or the methods it takes from the waived dependency library) directly or through other
# methods of that library. The rule FAILs the file when it calls one, so a waiver cannot outlive
# its reason, and a new library helper that reaches the target is covered without editing a list.


def waiver_preconditions(file_name, drivers_dir):
    """Sorted names of the methods ``file_name`` must not call for its DRIVER_WAIVERS to hold."""
    out = set()
    by_lib = {}
    for (lib, req) in DRIVER_WAIVERS.get(file_name, {}):
        by_lib.setdefault(lib, set()).add(req)
    for lib, reqs in by_lib.items():
        lib_path = resolve_lib_path(f"level99.{lib}", drivers_dir / "x.groovy")
        text = _read(lib_path) if lib_path else None
        if not text:
            continue
        targets = {r for r in reqs if not r.startswith("requires:")}
        deps = {r[len("requires:"):] for r in reqs if r.startswith("requires:")}
        targets |= {name for dep, name in _dependency_calls(lib, lib_path) if dep in deps}
        graph = {}
        unqualified_calls(text, graph)
        reach = set()
        changed = True
        while changed:
            changed = False
            for method, callees in graph.items():
                if method not in reach and callees & (targets | reach):
                    reach.add(method)
                    changed = True
        out |= reach
    return sorted(out)

# Unqualified `name(` calls that are not host hooks: Groovy keywords that take a parenthesis, and
# the Hubitat driver-sandbox methods the libraries call. A library that starts calling another
# platform method FAILs half 2 until it is named here (or in the row's hooks, if it is a hook).
PLATFORM_CALLS = frozenset({
    "if", "for", "while", "switch", "catch", "return", "synchronized", "throw", "assert",
    "library", "now", "runIn", "runInMillis", "unschedule", "schedule", "sendEvent",
    "pauseExecution", "parseJson", "httpGet", "httpPost", "asynchttpPost", "asynchttpGet",
    "getChildDevice", "getChildDevices", "timeToday", "toDateTime", "location",
})

_INCLUDE_RE = re.compile(r'^[ \t]*#include\s+level99\.(\w+)\s*$', re.MULTILINE)
_LIB_NAME_RE = re.compile(r'^\s*library\s*\(.*?\bname\s*:\s*"(\w+)"', re.MULTILINE | re.DOTALL)

_MODS = r'(?:(?:private|public|protected|static|final|synchronized|abstract)\s+)'
_KEYWORDS = {"if", "else", "for", "while", "switch", "catch", "return", "new", "throw", "try",
             "synchronized", "case", "in", "instanceof", "assert", "def", "void", "import",
             "package"}
# `[mods] Type name(` / `[mods] def name(`; or `mods+ name(` (Groovy allows `private hubBypass(`).
_DEF_TYPED_RE = re.compile(
    r'^[ \t]*' + _MODS + r'*(?P<type>[A-Za-z_][\w.]*(?:<[^>\n]*>)?(?:\[\])?)\s+(?P<name>[A-Za-z_]\w*)\s*\(',
    re.MULTILINE)
_DEF_UNTYPED_RE = re.compile(r'^[ \t]*' + _MODS + r'+(?P<name>[A-Za-z_]\w*)\s*\(', re.MULTILINE)
# `name(` with no receiver, or `this.name(` (an explicit self call is still a host call).
_CALL_RE = re.compile(r'(?:(?<=\bthis\.)|(?<![\w.$@]))([a-z_]\w*)\s*\(')
_LOCAL_CLOSURE_RE = re.compile(r'\b(?:def|Closure)\s+([A-Za-z_]\w*)\s*=')
_HANDLER_RE = re.compile(r'\b(?:runIn|runInMillis|schedule|runEvery\w*)\s*\([^()"]*?"(\w+)"')


def _blank(text):
    """Comments stripped AND string contents blanked, line count preserved."""
    _, lines = clean_source_and_strings(text)
    return "\n".join(lines)


def _depths(text):
    """Brace depth before each character of ``text`` (strings/comments already blanked)."""
    out = [0] * (len(text) + 1)
    d = 0
    for i, ch in enumerate(text):
        out[i] = d
        if ch == '{':
            d += 1
        elif ch == '}':
            d = max(0, d - 1)
    out[len(text)] = d
    return out


def _split_top_level(s):
    parts, depth, cur = [], 0, ''
    for ch in s:
        if ch in '([{':
            depth += 1
        elif ch in ')]}':
            depth -= 1
        if ch == ',' and depth == 0:
            parts.append(cur)
            cur = ''
        else:
            cur += ch
    if cur.strip():
        parts.append(cur)
    return parts


def _paren_contents(text, open_pos):
    """Contents between ``text[open_pos] == '('`` and its matching ``)``, or None."""
    depth = 0
    for i in range(open_pos, len(text)):
        ch = text[i]
        if ch in '([{':
            depth += 1
        elif ch in ')]}':
            depth -= 1
            if depth == 0:
                return text[open_pos + 1:i]
    return None


def method_defs(text):
    """
    Top-level method definitions in Groovy ``text``: a list of ``(name, min_args, max_args,
    param_names, line)``. ``text`` is raw source; comments and string contents are removed first,
    and only depth-0 declarations count, so names inside strings or call statements never do.
    """
    blank = _blank(text)
    depth = _depths(blank)
    found = {}
    for rx in (_DEF_TYPED_RE, _DEF_UNTYPED_RE):
        for m in rx.finditer(blank):
            if depth[m.start()] != 0:
                continue
            name = m.group('name')
            typ = m.groupdict().get('type')
            if name in _KEYWORDS or (typ is not None and typ in _KEYWORDS - {"def", "void"}):
                continue
            open_pos = m.end() - 1
            params = _paren_contents(blank, open_pos)
            if params is None:
                continue
            # A definition has a body (`{`) or is abstract; a call statement does not.
            after = blank[open_pos + len(params) + 2:open_pos + len(params) + 200].lstrip()
            if not after.startswith('{') and not after.startswith('throws'):
                continue
            parts = _split_top_level(params)
            n = len(parts)
            optional = sum(1 for p in parts if '=' in p)
            varargs = any('...' in p for p in parts)
            names = []
            for p in parts:
                head = p.split('=', 1)[0].strip()
                tok = re.findall(r'[A-Za-z_]\w*', head)
                if tok:
                    names.append(tok[-1])
            found[m.start()] = (name, n - optional - (1 if varargs else 0),
                                10 ** 6 if varargs else n, names,
                                blank.count('\n', 0, m.start()) + 1)
    return [found[k] for k in sorted(found)]


def _calls_in(blank, start=0, end=None, exclude=()):
    """``{name: {arg_counts}}`` for calls ``name(`` / ``this.name(`` in ``blank[start:end]``,
    skipping names in ``exclude`` (the enclosing method's parameters and local closures)."""
    end = len(blank) if end is None else end
    calls = {}
    for m in _CALL_RE.finditer(blank, start, end):
        if m.group(1) in exclude:
            continue
        args = _paren_contents(blank, m.end() - 1)
        if args is None:
            continue
        calls.setdefault(m.group(1), set()).add(len(_split_top_level(args)))
    return calls


def _merge(into, calls):
    for name, counts in calls.items():
        into.setdefault(name, set()).update(counts)


def unqualified_calls(text, per_method=None):
    """
    (When ``per_method`` is a dict, it is also filled with ``{method: {callee names}}``.)
    ``{name: {arg_counts}}`` for every call a Groovy ``text`` makes to a method of its own host:
      - ``name(`` or ``this.name(``, where inside a method body a name that is one of THAT
        method's parameters or local closures (``def cb = {...}``) is a local call, not a host call;
      - a handler named by string in ``runIn`` / ``runInMillis`` / ``schedule`` / ``runEvery*``
        (the platform calls it by name later; arity 0).
    """
    blank = _blank(text)
    depth = _depths(blank)
    calls = {}
    covered = []
    for rx in (_DEF_TYPED_RE, _DEF_UNTYPED_RE):
        for m in rx.finditer(blank):
            if depth[m.start()] != 0 or m.group('name') in _KEYWORDS:
                continue
            params = _paren_contents(blank, m.end() - 1)
            if params is None:
                continue
            brace = blank.find('{', m.end() - 1 + len(params) + 2)
            if brace == -1 or blank[m.end() - 1 + len(params) + 2:brace].strip() not in ("", "throws"):
                continue
            close = find_matching_brace(blank, brace)
            if close == -1 or any(s <= brace <= e for s, e in covered):
                continue
            covered.append((m.start(), close))
            local = set()
            for p in _split_top_level(params):
                tok = re.findall(r'[A-Za-z_]\w*', p.split('=', 1)[0])
                if tok:
                    local.add(tok[-1])
            local.update(_LOCAL_CLOSURE_RE.findall(blank, brace, close))
            body_calls = _calls_in(blank, brace, close, local)
            _merge(calls, body_calls)
            if per_method is not None:
                per_method.setdefault(m.group('name'), set()).update(body_calls)
    # Code outside every method body (a library has little: its library(...) declaration).
    pos = 0
    for s, e in sorted(covered):
        _merge(calls, _calls_in(blank, pos, s))
        pos = e + 1
    _merge(calls, _calls_in(blank, pos))
    # String-named scheduler handlers: read from comment-free text with strings intact.
    code, _ = clean_source(text)
    for m in _HANDLER_RE.finditer(code):
        calls.setdefault(m.group(1), set()).add(0)
    return calls


def derive_required_hooks(lib_text, chain_texts):
    """
    ``{hook: {arg_counts}}`` a library calls but no file of its include chain defines:
    the host calls in ``lib_text`` (unqualified_calls) minus methods defined in ``lib_text`` +
    ``chain_texts``, minus PLATFORM_CALLS.
    """
    defined = set()
    for t in [lib_text] + list(chain_texts):
        for name, _lo, _hi, _params, _ln in method_defs(t):
            defined.add(name)
    return {name: counts for name, counts in unqualified_calls(lib_text).items()
            if name not in defined and name not in PLATFORM_CALLS}


def _read(path):
    try:
        return path.read_text(encoding='utf-8', errors='replace')
    except OSError:
        return None


def _included(text_blank, drivers_dir):
    """Ordered, de-duplicated ``[(lib_name, line, lib_path_or_None)]`` from comment-free text."""
    seen, out = set(), []
    for m in _INCLUDE_RE.finditer(text_blank):
        name = m.group(1)
        if name in seen:
            continue
        seen.add(name)
        out.append((name, text_blank.count('\n', 0, m.start()) + 1,
                    resolve_lib_path(f"level99.{name}", drivers_dir / "x.groovy")))
    return out


def _finding(file_rel, lineno, raw_lines, title, why, fix):
    ctx = raw_lines[lineno - 1].strip() if 0 < lineno <= len(raw_lines) else ""
    return make_finding_for_file(
        severity='FAIL', rule_id='RULE58_lib_hook_contract', title=title,
        file_str=file_rel, lineno=lineno, context=f"    {ctx}", why=why, fix=fix)


def _check_library(path, raw_lines, raw_text, file_rel):
    findings = []
    # Read from raw text: the name is a string literal, which _blank empties. The pattern is
    # anchored on a line that starts with `library(`, which a comment line never does.
    m = _LIB_NAME_RE.search(raw_text)
    if not m:
        return findings
    name = m.group(1)
    row = LIB_CONTRACTS.get(name)
    if row is None:
        return [_finding(file_rel, 1, raw_lines,
                         f"library '{name}' has no RULE58 LIB_CONTRACTS row",
                         "RULE58 can only hold drivers to a library's host-hook contract when the "
                         "contract is declared; an undeclared library's hooks go unchecked.",
                         f"Add a '{name}' row to LIB_CONTRACTS in tests/lint_rules/lib_hook_contract.py "
                         f"(requires_libs + the hooks it calls; this check then verifies the hooks).")]
    chain = []
    for dep in row["requires_libs"]:
        dep_path = resolve_lib_path(f"level99.{dep}", path)
        dep_text = _read(dep_path) if dep_path else None
        if dep_text is None:
            findings.append(_finding(file_rel, 1, raw_lines,
                                     f"LIB_CONTRACTS['{name}'] requires_libs names '{dep}', which "
                                     f"has no {dep}Lib.groovy beside it",
                                     "The derived hook set needs every library in the chain.",
                                     "Fix the requires_libs entry."))
            continue
        chain.append(dep_text)
    derived = derive_required_hooks(raw_text, chain)
    declared = row["hooks"]
    for hook, counts in sorted(derived.items()):
        if hook not in declared:
            findings.append(_finding(
                file_rel, 1, raw_lines,
                f"library '{name}' calls '{hook}()' but no file of its include chain defines it, "
                f"and LIB_CONTRACTS['{name}'] does not list it as a host hook",
                "Every includer must then define it or throw MissingMethodException at runtime; "
                "RULE58 only enforces hooks the row declares.",
                f"If '{hook}' is a host hook, add \"{hook}\": {min(counts)} to the row's hooks. If it "
                f"is a Groovy/Hubitat platform method, add it to PLATFORM_CALLS. If it belongs to "
                f"another library, add that library to requires_libs."))
        elif set(counts) != {declared[hook]}:
            # Every call must pass the declared count (hooks are single-arity by convention; see
            # the module docstring): the per-driver check holds a host's definition to that one
            # arity, so a call with any other count can fail to bind even when one call matches,
            # and an optional parameter on the host does not exempt the library.
            findings.append(_finding(
                file_rel, 1, raw_lines,
                f"LIB_CONTRACTS['{name}'] declares hook '{hook}' with {declared[hook]} argument(s), "
                f"but the library calls it with {sorted(counts)}",
                "The per-driver arity check would accept a definition the library cannot call.",
                f"By convention a library calls each hook with one argument count throughout: "
                f"call '{hook}' with one count everywhere, and set the row's '{hook}' arity to it "
                f"(an optional parameter on the host does not exempt the library)."))
    for hook in sorted(set(declared) - set(derived)):
        findings.append(_finding(
            file_rel, 1, raw_lines,
            f"LIB_CONTRACTS['{name}'] lists hook '{hook}', which the library no longer calls "
            f"(or now defines itself)",
            "A stale hook row forces every includer to define a method nothing calls.",
            f"Remove '{hook}' from the row."))
    return findings


def _dependency_calls(lib_name, lib_path):
    """``[(dep_lib, method)]``: methods ``lib_name`` calls that one of its requires_libs defines."""
    if lib_path is None:
        return []
    lib_text = _read(lib_path)
    if not lib_text:
        return []
    own = {d[0] for d in method_defs(lib_text)}
    called = set(unqualified_calls(lib_text))
    out = []
    for dep in LIB_CONTRACTS[lib_name]["requires_libs"]:
        dep_path = resolve_lib_path(f"level99.{dep}", lib_path)
        dep_text = _read(dep_path) if dep_path else None
        if not dep_text:
            continue
        for name in sorted({d[0] for d in method_defs(dep_text)} & called - own):
            out.append((dep, name))
            own.add(name)
    return out


def _check_driver(path, raw_lines, raw_text, file_rel):
    findings = []
    blank = _blank(raw_text)
    includes = _included(blank, path.parent)
    if not any(name in LIB_CONTRACTS for name, _l, _p in includes) and path.name not in DRIVER_WAIVERS:
        return findings
    included_names = {name for name, _l, _p in includes}
    defs = list(method_defs(raw_text))
    for _name, _line, lib_path in includes:
        if lib_path is not None:
            text = _read(lib_path)
            if text:
                defs.extend(method_defs(text))
    by_name = {}
    for name, lo, hi, _params, _ln in defs:
        by_name.setdefault(name, []).append((lo, hi))

    waivers = DRIVER_WAIVERS.get(path.name, {})
    used = set()
    for name in waiver_preconditions(path.name, path.parent):
        cm = re.search(r'(?<![\w.$@])(?:this\.)?' + re.escape(name) + r'\s*\(', blank)
        if cm:
            line = blank.count('\n', 0, cm.start()) + 1
            findings.append(_finding(
                file_rel, line, raw_lines,
                f"{path.name} calls {name}(), so its RULE58 waivers no longer hold",
                f"The waivers for this file rest on it never calling {name}(), which reaches the "
                f"waived on() / recordError(); with the call it can throw MissingMethodException.",
                "Define the waived hooks (or include LevoitDiagnostics) and remove the waivers."))
    for inc, line, lib_path in includes:
        row = LIB_CONTRACTS.get(inc)
        if row is None:
            continue
        # Methods the library takes from its requires_libs: the driver gets them by including
        # that library, or by defining them itself (LevoitGeneric defines its own recordError).
        missing = {}
        for dep, name in _dependency_calls(inc, lib_path):
            if dep not in included_names and name not in by_name:
                if (inc, f"requires:{dep}") in waivers:
                    used.add((inc, f"requires:{dep}"))
                    continue
                missing.setdefault(dep, []).append(name)
        for dep, names in missing.items():
            shown = ", ".join(f"{n}()" for n in names)
            findings.append(_finding(
                file_rel, line, raw_lines,
                f"driver #includes level99.{inc}, which calls {shown} from level99.{dep}, "
                f"but the driver neither includes level99.{dep} nor defines them",
                f"level99.{inc} is written against level99.{dep}; without it the driver "
                f"throws MissingMethodException at runtime.",
                f"Add `#include level99.{dep}` to this driver."))
        for hook, nargs in row["hooks"].items():
            sigs = by_name.get(hook)
            if not sigs and (inc, hook) in waivers:
                used.add((inc, hook))
                continue
            if not sigs:
                findings.append(_finding(
                    file_rel, line, raw_lines,
                    f"driver #includes level99.{inc} but neither it nor any included library "
                    f"provides the required host hook '{hook}()' — the library calls it, so the "
                    f"driver will throw MissingMethodException at runtime",
                    f"Library '{inc}' calls back into host-provided '{hook}()'. Define it in this "
                    f"driver (or ensure an included sibling lib provides it).",
                    f"Add `def {hook}(...) {{ ... }}` to this driver returning what level99.{inc} "
                    f"expects, or #include the sibling lib that provides it."))
            elif not any(lo <= nargs <= hi for lo, hi in sigs):
                findings.append(_finding(
                    file_rel, line, raw_lines,
                    f"host hook '{hook}' is defined, but no definition accepts the {nargs} "
                    f"argument(s) level99.{inc} passes",
                    "Groovy dispatches on arity: a definition with the wrong parameter count is "
                    "not a match, so the library's call throws MissingMethodException at runtime.",
                    f"Give '{hook}' a parameter list that accepts {nargs} argument(s)."))
    for key in sorted(set(waivers) - used):
        findings.append(_finding(
            file_rel, 1, raw_lines,
            f"RULE58 waiver {key} for {path.name} no longer matches anything",
            "A waiver that matches nothing is stale and would silently cover a future gap.",
            "Remove it from DRIVER_WAIVERS in tests/lint_rules/lib_hook_contract.py."))
    return findings


def check_rule58_lib_hook_contract(path, raw_lines, cleaned_lines, raw_text, config, rel_base):
    if path.suffix != '.groovy':
        return []
    if DRIVER_DIR_FRAGMENT not in str(path).replace('\\', '/'):
        return []
    file_rel = repo_relative(path, rel_base)
    # Comment-stripped, so a comment line that happens to begin with "library (" is not a
    # library declaration.
    if is_library_file("\n".join(cleaned_lines)):
        return _check_library(path, raw_lines, raw_text, file_rel)
    return _check_driver(path, raw_lines, raw_text, file_rel)


ALL_RULES = [check_rule58_lib_hook_contract]
