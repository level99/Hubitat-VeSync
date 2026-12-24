"""
bp29_emit_after_write.py — RULE63: a state event that reports the result of a write must be
emitted only once that write is confirmed.

WHY (BP29 family: a child decides a write's outcome from ``httpOk``): the boolean write helpers
(``setMode`` / ``setSpeed`` / ``setFanSpeed`` / ``handleSpeed`` / ...) return whether the cloud
accepted the write. A caller that emits ``speed`` / ``level`` / ``mode`` / ``fanSpeed`` right after
calling one, without gating the emit on its result, shows the new value even when the cloud
refused the write (or a duplicate-write guard dropped it). The shipped instance was Vital's
``setSpeed("sleep")``::

    if (!setMode("sleep")) clearDuplicateWrite("speed")
    device.sendEvent(name:"speed", value:"on")

where the failure branch did its cleanup and then fell through to the emit. The fix gates the
emit: ``if (setMode("sleep")) device.sendEvent(name:"speed", value:"on")``.

PREDICATE: in a ``.groovy`` file under ``Drivers/Levoit/``, an EMIT statement for an ``<attr>`` in
EMIT_ATTRS is FLAGGED when the nearest preceding statement in the same block, skipping other
emits, ``state.x = ...`` assignments and log statements, is one of the shapes below. An emit is
``sendEvent(name: "<attr>"`` (optionally ``device.``) or a call of an emit wrapper:
``handleEvent("<attr>", ...)`` (the Core line) or ``sendLevelEvent(...)`` (``level``); see
NAMED_EMIT_WRAPPERS / FIXED_EMIT_WRAPPERS. A WRITE HELPER is a ``set*`` / ``handle*`` /
``doSet*`` method that is a write method (write_methods: its body calls ``hubBypass(`` /
``sendBypassRequest(`` or, transitively, another write method, anywhere in the driver directory).
  (a) a bare call of a write helper whose result is discarded, e.g. ``setMode("sleep")``;
  (b) ``<var> = <helper>(...)``: the result is captured, but the emit does not look at it;
  (c) ``if (!<helper>(...)) <statement>`` whose body is not a ``return`` / ``throw`` (a single
      statement, or a ``{ ... }`` block whose last statement is not one), so the failure path
      falls through to the emit.
A ``case ...:`` label in front of a statement is ignored. Comments are stripped and string
contents blanked for the structure; the attribute name is read from the unblanked text.

Not covered: an emit separated from the write by unrelated statements; a write whose result
is checked through a variable assigned earlier than the preceding statement; an emit written
inline as the body of an `if` on the same line (`if (x) sendEvent(...)`); and a write result
assigned to a typed local other than `def` / `boolean` / `Boolean` (e.g. `Object ok = setMode(...)`).
"""

import re

from lint_rules._helpers import make_finding_for_file, repo_relative
from lint_rules.groovy_lite import blank_string_literals, strip_block_comments, strip_line_comments

DRIVER_DIR_FRAGMENT = "Drivers/Levoit/"

# Attributes that report what a write just set.
EMIT_ATTRS = ("speed", "level", "mode", "fanSpeed", "mistLevel", "warmMistLevel", "targetHumidity")

# Emit wrappers: methods that emit an attribute event for their caller. A NAMED wrapper takes the
# attribute name as its first argument (`handleEvent("speed", s)`); a FIXED wrapper always emits
# one attribute (`sendLevelEvent(m)` emits `level`). test_emit_wrapper_table_is_complete derives
# both kinds from the driver corpus and fails when a wrapper is missing from these tables.
NAMED_EMIT_WRAPPERS = ("handleEvent",)
FIXED_EMIT_WRAPPERS = {"sendLevelEvent": "level"}

_HELPER = r'(?:this\.)?(?P<helper>(?:set|handle|doSet)[A-Z]\w*)'
_SEND_EVENT_RE = re.compile(r'^(?:device\.)?sendEvent\s*\(\s*name\s*:\s*"(?P<attr>\w+)"')
_NAMED_WRAPPER_RE = re.compile(r'^(?:this\.)?(?:' + "|".join(NAMED_EMIT_WRAPPERS) + r')\s*\(\s*"(?P<attr>\w+)"')
_FIXED_WRAPPER_RE = re.compile(r'^(?:this\.)?(?P<w>' + "|".join(FIXED_EMIT_WRAPPERS) + r')\s*\(')
_BARE_CALL_RE = re.compile(r'^' + _HELPER + r'\s*\(')
_ASSIGN_CALL_RE = re.compile(r'^(?:(?:def|boolean|Boolean)\s+)?\w+\s*=\s*' + _HELPER + r'\s*\(')
_IF_NOT_CALL_RE = re.compile(r'^if\s*\(\s*!\s*' + _HELPER + r'\s*\(')
_STATE_ASSIGN_RE = re.compile(r'^state\.\w+\s*=[^=]')
# Log statements carry no state; the walk back from an emit steps over them.
_LOG_RE = re.compile(r'^(?:log\.\w+|logInfo|logDebug|logWarn|logError|logAlways|logTrace)\b')
_LABEL_RE = re.compile(r'^(?:case\s+[^:]+|default)\s*:\s*')
# A failure branch that leaves the statement list (return / throw, or break / continue out of a
# switch case or loop) does not fall through to the emit after it.
_EXIT_RE = re.compile(r'^(?:return|throw|break|continue)\b')
_ELSE_RE = re.compile(r'^else\s+')
# A top-level method definition with its body brace (for the write-method set).
_DEF_RE = re.compile(r'^[ \t]*(?:(?:private|public|protected|static|final)\s+)*'
                     r'(?:def|void|boolean|Boolean|[A-Z]\w*)\s+(\w+)\s*\([^)]*\)\s*\{', re.MULTILINE)
_WRITE_SEED_RE = re.compile(r'\b(?:hubBypass|sendBypassRequest)\s*\(')


def emit_attr(raw_stmt):
    """The attribute a statement emits (sendEvent or an emit wrapper), or None."""
    s = _strip_label(raw_stmt)
    m = _SEND_EVENT_RE.match(s) or _NAMED_WRAPPER_RE.match(s)
    if m:
        return m.group("attr")
    m = _FIXED_WRAPPER_RE.match(s)
    return FIXED_EMIT_WRAPPERS[m.group("w")] if m else None


def _blank_code(source):
    return blank_string_literals("\n".join(strip_line_comments(strip_block_comments(source).splitlines())))


def method_bodies(source):
    """``{name: [body, ...]}`` for the top-level methods of Groovy ``source``."""
    blank = _blank_code(source)
    out = {}
    for m in _DEF_RE.finditer(blank):
        open_pos = m.end() - 1
        depth = 0
        for i in range(open_pos, len(blank)):
            if blank[i] == "{":
                depth += 1
            elif blank[i] == "}":
                depth -= 1
                if depth == 0:
                    out.setdefault(m.group(1), []).append(blank[open_pos:i + 1])
                    break
    return out


_corpus_cache = {}


def write_methods(source, corpus_dir):
    """
    Names of the WRITE methods visible to ``source``: a method whose body calls hubBypass( /
    sendBypassRequest(, or (transitively) another write method. Built over ``source`` plus every
    other ``.groovy`` file in ``corpus_dir`` (its includes and siblings). Only these count as write
    helpers, so a non-write `setDefaults()` / `setX` utility never triggers RULE63.
    """
    key = str(corpus_dir)
    if key not in _corpus_cache:
        files = {}
        for p in sorted(corpus_dir.glob("*.groovy")) if corpus_dir.is_dir() else []:
            try:
                files[p.name] = method_bodies(p.read_text(encoding="utf-8", errors="replace"))
            except OSError:
                pass
        _corpus_cache[key] = files
    bodies = {}
    for per_file in _corpus_cache[key].values():
        for name, bs in per_file.items():
            bodies.setdefault(name, []).extend(bs)
    for name, bs in method_bodies(source).items():
        bodies.setdefault(name, []).extend(bs)
    writes = {n for n, bs in bodies.items() if any(_WRITE_SEED_RE.search(b) for b in bs)}
    changed = True
    while changed:
        changed = False
        call_re = re.compile(r'(?<![\w.])(?:this\.)?(?:' + "|".join(map(re.escape, sorted(writes))) + r')\s*\(') \
            if writes else None
        for n, bs in bodies.items():
            if n not in writes and call_re and any(call_re.search(b) for b in bs):
                writes.add(n)
                changed = True
    return writes


class _Stmt:
    __slots__ = ("text", "raw", "start", "kind", "last")

    def __init__(self, text, raw, start, kind="simple", last=None):
        self.text, self.raw, self.start, self.kind, self.last = text, raw, start, kind, last


def _strip_label(s):
    return _LABEL_RE.sub("", s, count=1)


def _match_paren(text, open_pos):
    depth = 0
    for i in range(open_pos, len(text)):
        ch = text[i]
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth -= 1
            if depth == 0:
                return i
    return -1


def _block_lists(blank, code):
    """
    Split comment-free ``blank`` (string contents blanked) into one statement list per block,
    every block of the file included. A ``{...}`` block is one 'block' item in its parent's list,
    whose text is the block's head (``if (...)``) and whose ``last`` is its last inner statement.
    ``code`` is the same text with strings intact (same offsets).
    """
    lists = []
    stack = [[]]
    heads = []
    depth = 0
    cur_start = 0

    def flush(end):
        nonlocal cur_start
        seg = blank[cur_start:end]
        text = seg.strip()
        if text:
            s = cur_start + (len(seg) - len(seg.lstrip()))
            stack[-1].append(_Stmt(text, code[s:s + len(text)], s))
        cur_start = end + 1

    i, n = 0, len(blank)
    while i < n:
        ch = blank[i]
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        elif depth == 0 and ch == ";":
            flush(i)
        elif depth == 0 and ch == "\n":
            nxt = blank[i + 1:i + 40].lstrip()
            prev = blank[cur_start:i].rstrip()
            continued = (nxt.startswith((".", "?.", "&&", "||", "?", ":")) or
                         prev.endswith(("&&", "||", ",", "=", "+", "-", "?", ":", "(")))
            if not continued:
                flush(i)
        elif ch == "{":
            seg = blank[cur_start:i]
            hs = cur_start + (len(seg) - len(seg.lstrip()))
            heads.append((seg.strip(), hs, depth))
            stack.append([])
            cur_start = i + 1
            depth = 0
        elif ch == "}":
            flush(i)
            inner = stack.pop() if len(stack) > 1 else []
            lists.append(inner)
            head, hs, outer_depth = heads.pop() if heads else ("", i, 0)
            depth = outer_depth
            stack[-1].append(_Stmt(head, code[hs:hs + len(head)], hs, kind="block",
                                   last=inner[-1] if inner else None))
            cur_start = i + 1
        i += 1
    flush(n)
    lists.extend(stack)
    return lists


def _ungated_write(prev):
    """The helper name if ``prev`` is a write whose result does not gate what follows, else None.
    A leading `else` is dropped, so `} else if (!setMode(...)) { ... }` is read like `if (...)`."""
    text = _ELSE_RE.sub("", _strip_label(prev.text), count=1)
    if prev.kind == "block":
        m = _IF_NOT_CALL_RE.match(text)
        if not m:
            return None
        close = _match_paren(text, text.index("("))
        if close == -1 or text[close + 1:].strip():
            return None
        last = prev.last
        if last is not None and last.kind == "simple" and _EXIT_RE.match(_strip_label(last.text)):
            return None            # the failure branch exits: the emit only runs on success
        return m.group("helper")
    m = _BARE_CALL_RE.match(text)
    if m:
        close = _match_paren(text, text.index("("))
        return m.group("helper") if close != -1 and not text[close + 1:].strip() else None
    m = _ASSIGN_CALL_RE.match(text)
    if m:
        return m.group("helper")
    m = _IF_NOT_CALL_RE.match(text)
    if m:
        close = _match_paren(text, text.index("("))
        body = text[close + 1:].strip() if close != -1 else ""
        if body and not _EXIT_RE.match(body):
            return m.group("helper")
    return None


def find_ungated_emits(source, writes):
    """``[(offset, attr, helper)]`` for every flagged emit in Groovy ``source`` (raw text), where
    ``writes`` is the set of write-method names (see write_methods). Offsets index the
    comment-stripped text, whose line count equals the raw file's."""
    code = "\n".join(strip_line_comments(strip_block_comments(source).splitlines()))
    blank = blank_string_literals(code)
    hits = []
    for stmts in _block_lists(blank, code):
        for idx, s in enumerate(stmts):
            if s.kind != "simple":
                continue
            attr = emit_attr(s.raw)
            if attr not in EMIT_ATTRS:
                continue
            j = idx - 1
            while j >= 0 and stmts[j].kind == "simple" and (
                    emit_attr(stmts[j].raw) is not None or
                    _STATE_ASSIGN_RE.match(_strip_label(stmts[j].text)) or
                    _LOG_RE.match(_strip_label(stmts[j].text))):
                j -= 1
            helper = _ungated_write(stmts[j]) if j >= 0 else None
            if helper and helper in writes:
                hits.append((s.start, attr, helper))
    return sorted(hits)


def check_rule63_bp29_emit_after_write(path, raw_lines, cleaned_lines, raw_text, config, rel_base):
    if path.suffix != ".groovy" or DRIVER_DIR_FRAGMENT not in str(path).replace("\\", "/"):
        return []
    file_rel = repo_relative(path, rel_base)
    code = "\n".join(strip_line_comments(strip_block_comments(raw_text).splitlines()))
    findings = []
    for offset, attr, helper in find_ungated_emits(raw_text, write_methods(raw_text, path.parent)):
        lineno = code.count("\n", 0, offset) + 1
        ctx = raw_lines[lineno - 1].strip() if lineno <= len(raw_lines) else ""
        findings.append(make_finding_for_file(
            severity="FAIL",
            rule_id="RULE63_bp29_emit_after_write",
            title=f"'{attr}' event emitted after {helper}(...) without being gated on its result",
            file_str=file_rel, lineno=lineno, context=f"    {ctx}",
            why=f"RULE63 (BP29 family): {helper}() reports whether the cloud accepted the write. "
                f"Emitting '{attr}' regardless shows the new value even when the write was refused "
                f"or dropped, and the attribute stays wrong until the next poll.",
            fix=f"Gate the emit on the write: `if ({helper}(...)) device.sendEvent(name:\"{attr}\", ...)`, "
                f"or make the failure branch `return` before the emit.",
        ))
    return findings


ALL_RULES = [check_rule63_bp29_emit_after_write]
