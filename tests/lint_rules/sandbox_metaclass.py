"""
sandbox_metaclass.py — RULE66: hub code must not read `metaClass` (BP31).

Newer Hubitat firmware rejects a `metaClass` read from driver or app code at RUN time:
``java.lang.SecurityException: Subscript property 'metaClass' is not allowed from app or
driver code``. Unlike RULE57's constructs the file still compiles, so the failure appears
only when the line runs. The parent's exception handlers probed ``e.metaClass.respondsTo(e,
'getResponse')``, so every failed poll or login threw this from inside its own catch block
and the real error was lost. The Spock harness does not enforce the sandbox, so this static
check is the guard for the read itself.

Predicate (authoritative): in a ``.groovy`` file whose repo-relative path starts with
``Drivers/``, after one quote-aware pass over the raw source blanks ``//`` and ``/* */``
comments that sit outside string literals, and the plain text of string literals
(interpolations in double-quoted strings stay, since they run: ``${...}`` and the brace-less
``$ident(.ident)*``, e.g. ``"$e.metaClass"``; an escaped ``\\$`` and single-quoted strings
are literal text; a non-triple-quoted string ends at its line's end unless a backslash
continues it):
  1. the identifier ``metaClass`` or ``getMetaClass`` anywhere in code. That covers
     ``x.metaClass``, ``x?.metaClass``, bare ``metaClass.foo`` (implicit ``this``) and
     ``getMetaClass()``;
  2. a string literal whose whole content is ``metaClass`` (``'metaClass'`` or
     ``"metaClass"``) in code position: the spelling of dynamic access such as
     ``x['metaClass']``, ``x."metaClass"`` or ``x.getProperty('metaClass')``.

Not flagged: the word in a ``//`` or ``/* */`` comment, inside a longer string literal
(``"avoid metaClass here"``), as part of a longer identifier (``myMetaClassFlag``), and
any file outside ``Drivers/`` (Spock specs and the harness use metaClass legitimately).
Out of reach: a name built at run time (``x[name]`` with ``name = 'meta' + 'Class'``),
slashy and dollar-slashy strings, and quotes nested inside ``${...}``.

No exemptions: there is no sandbox-legal ``metaClass`` read in hub code. To ask whether an
object has a method, call it inside ``try { ... } catch (ignored) { }``.
"""

import re
from lint_rules._helpers import make_finding, repo_relative

DRIVERS_PREFIX = "Drivers/"

# Groovy's brace-less GString interpolation: `$name` or `$name.prop.prop` (a dotted path).
_SHORTHAND_RE = re.compile(r'[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*')
# Every character str.splitlines() breaks on: never blanked, so both views split 1:1 with
# raw_text.splitlines() (= raw_lines).
_LINE_BREAKS = frozenset('\n\r\x0b\x0c\x1c\x1d\x1e\x85' + chr(0x2028) + chr(0x2029))


def _lex(text: str):
    """One quote-aware pass over raw Groovy source. Returns two views of the same length,
    line breaks kept, so offsets map 1:1:
      code    -- `//` and `/* */` comments blanked, but only outside string literals
                 (a `//` inside `'https://...'` is string text, not a comment);
      blanked -- the same, plus the plain text of string literals blanked, quotes kept.
    Inside double-quoted strings (single or triple) the live interpolations are kept in
    `blanked`: `${...}` (brace depth counted) and the brace-less `$ident(.ident)*`, whose
    `$` is blanked so the identifier check sees `$metaClass` as `metaClass`. An escaped
    char (`\\$`) is a pair, so `"\\$metaClass"` stays literal; single-quoted strings are
    never interpolated. A non-triple string ends at its line's end, so a stray quote cannot
    swallow later lines; a backslash before the line break continues it instead.

    RULE66's own lexer: groovy_lite's comment stripper and RULE57's blanker are left
    unchanged so their findings do not move."""
    code = list(text)
    blanked = list(text)
    n = len(text)

    def wipe(k, both):
        if text[k] not in _LINE_BREAKS:
            blanked[k] = ' '
            if both:
                code[k] = ' '

    i = 0
    while i < n:
        c = text[i]
        if text.startswith('//', i):
            while i < n and text[i] not in _LINE_BREAKS:
                wipe(i, True)
                i += 1
            continue
        if text.startswith('/*', i):
            end = text.find('*/', i + 2)
            end = n if end < 0 else end + 2
            for k in range(i, end):
                wipe(k, True)
            i = end
            continue
        if c not in ('"', "'"):
            i += 1
            continue
        triple = text.startswith(c * 3, i)
        delim = c * 3 if triple else c
        is_gstring = (c == '"')
        j = i + len(delim)
        while j < n:
            ch = text[j]
            if not triple and ch in _LINE_BREAKS:
                break
            if ch == '\\':
                # An escaped char is a pair. A backslash before a line break is Groovy's
                # line continuation: the break is kept and the string goes on (CRLF is one).
                wipe(j, False)
                j += 1
                if text.startswith('\r\n', j):
                    j += 2
                elif j < n:
                    wipe(j, False)
                    j += 1
                continue
            if text.startswith(delim, j):
                j += len(delim)
                break
            if is_gstring and text.startswith('${', j):
                depth = 0
                k = j
                while k < n and (triple or text[k] not in _LINE_BREAKS):
                    if text[k] == '{':
                        depth += 1
                    elif text[k] == '}':
                        depth -= 1
                        if depth == 0:
                            k += 1
                            break
                    k += 1
                j = k
                continue
            if is_gstring and ch == '$':
                m = _SHORTHAND_RE.match(text, j + 1)
                if m:
                    wipe(j, False)
                    j = m.end()
                    continue
            wipe(j, False)
            j += 1
        i = j
    return "".join(code), "".join(blanked)


_IDENT_RE = re.compile(r'(?<![\w$])(?:metaClass|getMetaClass)(?![\w$])')
# Quoted literal on the comment-blanked (not string-blanked) text; position-checked below.
_LITERAL_RE = re.compile(r'''(['"])metaClass\1''')


def _identifier_hits(line):
    return [m.group(0) for m in _IDENT_RE.finditer(line)]


def _literal_hits(code_line, blanked_line):
    """A quoted `metaClass` literal is code only when its own quotes survived the
    string blanker; inside a longer literal they are blanked to spaces."""
    hits = []
    for m in _LITERAL_RE.finditer(code_line):
        s, t = m.start(), m.end() - 1
        q = m.group(1)
        if (s < len(blanked_line) and t < len(blanked_line)
                and blanked_line[s] == q and blanked_line[t] == q
                and blanked_line[s + 1:t].strip() == ""):
            hits.append(m.group(0))
    return hits


def check_rule66_sandbox_metaclass(path, raw_lines, cleaned_lines, raw_text, config, rel_base):
    """RULE66: FAIL any `metaClass` read in hub code (Drivers/**/*.groovy)."""
    findings = []
    if path.suffix != '.groovy':
        return findings
    # Repo-relative, so an ancestor folder named Drivers does not pull in the specs;
    # repo_relative also nests a resolved path under a differently spelled root.
    file_rel = repo_relative(path, rel_base)
    if not file_rel.startswith(DRIVERS_PREFIX):
        return findings

    # Built from raw_text, not cleaned_lines: groovy_lite's comment stripper tracks only
    # double quotes, so a `//` inside 'https://...' would cut the line.
    code_text, blanked_text = _lex(raw_text)
    code_lines = code_text.splitlines()

    for idx, blanked in enumerate(blanked_text.splitlines(), 1):
        code = code_lines[idx - 1] if idx - 1 < len(code_lines) else ""
        hits = _identifier_hits(blanked) + _literal_hits(code, blanked)
        for hit in hits:
            findings.append(make_finding(
                severity='FAIL',
                rule_id='RULE66_sandbox_metaclass',
                title=f'`{hit}` read in hub code: the Hubitat sandbox throws SecurityException at run time',
                file_rel=file_rel,
                lineno=idx,
                raw_lines=raw_lines,
                why=(
                    'Newer Hubitat firmware rejects any metaClass read from driver or app code '
                    "(`Subscript property 'metaClass' is not allowed`). The file still compiles, "
                    'so the failure shows only when this line runs, often inside an error '
                    'handler where it hides the real error (BP31). The Spock harness does not '
                    'enforce the sandbox, so no spec catches it.'
                ),
                fix=(
                    'Remove the metaClass read. To use a method that may not exist (e.g. '
                    '`getResponse()` on an exception), call it inside '
                    '`try { ... } catch (ignored) { }`.'
                ),
            ))
    return findings


ALL_RULES = [check_rule66_sandbox_metaclass]
