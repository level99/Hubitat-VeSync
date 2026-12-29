"""
sandbox_metaclass.py — RULE66: hub code must not read `metaClass` (BP31).

Newer Hubitat firmware rejects a `metaClass` read from driver or app code at RUN time:
``java.lang.SecurityException: Subscript property 'metaClass' is not allowed from app or
driver code``. Unlike RULE57's constructs the file still compiles, so the failure appears
only when the line runs. The parent's exception handlers probed ``e.metaClass.respondsTo(e,
'getResponse')``, so every failed poll or login threw this from inside its own catch block
and the real error was lost. The Spock harness does not enforce the sandbox, so this static
check is the guard for the read itself.

Predicate (authoritative): in a ``.groovy`` file under ``Drivers/``, with comments and the
plain text of string literals blanked (interpolations in double-quoted strings stay, since
they run: ``${...}`` and the brace-less ``$ident(.ident)*``, e.g. ``"$e.metaClass"``; an
escaped ``\\$`` and single-quoted strings are literal text):
  1. the identifier ``metaClass`` or ``getMetaClass`` anywhere in code. That covers
     ``x.metaClass``, ``x?.metaClass``, bare ``metaClass.foo`` (implicit ``this``) and
     ``getMetaClass()``;
  2. a string literal whose whole content is ``metaClass`` (``'metaClass'`` or
     ``"metaClass"``) in code position: the spelling of dynamic access such as
     ``x['metaClass']``, ``x."metaClass"`` or ``x.getProperty('metaClass')``.

Not flagged: the word in a ``//`` or ``/* */`` comment, inside a longer string literal
(``"avoid metaClass here"``), as part of a longer identifier (``myMetaClassFlag``), and
any file outside ``Drivers/`` (Spock specs and the harness use metaClass legitimately).
Out of reach: a name built at run time (``x[name]`` with ``name = 'meta' + 'Class'``).

No exemptions: there is no sandbox-legal ``metaClass`` read in hub code. To ask whether an
object has a method, call it inside ``try { ... } catch (ignored) { }``.
"""

import re
from lint_rules._helpers import make_finding

DRIVERS_DIR_FRAGMENT = "Drivers/"

# Groovy's brace-less GString interpolation: `$name` or `$name.prop.prop` (a dotted path).
_SHORTHAND_RE = re.compile(r'[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*')


def _blank_string_literals(text: str) -> str:
    """Blank the plain-text content of Groovy string literals with spaces, keeping quotes,
    length and newlines so offsets map 1:1 to lines. Inside double-quoted strings (single
    or triple), the live interpolations are kept: `${...}` blocks (brace depth counted)
    and the brace-less `$ident(.ident)*` form, whose `$` sigil is blanked so the identifier
    check sees `$metaClass` as `metaClass`. An escaped char (`\\$`) is skipped as a pair,
    so `"\\$metaClass"` stays literal text; single-quoted strings are never interpolated.

    RULE66's own copy: RULE57's blanker (sandbox_forbidden_calls.py) keeps only `${...}`
    and is left unchanged so its findings do not move."""
    out = list(text)
    n = len(text)
    i = 0
    while i < n:
        c = text[i]
        if c not in ('"', "'"):
            i += 1
            continue
        triple = text[i:i + 3] in ('"""', "'''")
        delim = c * 3 if triple else c
        dlen = len(delim)
        is_gstring = (c == '"')
        j = i + dlen
        while j < n:
            if text[j] == '\\':
                for k in (j, j + 1):
                    if k < n and out[k] != '\n':
                        out[k] = ' '
                j += 2
                continue
            if text[j:j + dlen] == delim:
                j += dlen
                break
            if is_gstring and text[j:j + 2] == '${':
                depth = 0
                k = j
                while k < n:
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
            if is_gstring and text[j] == '$':
                m = _SHORTHAND_RE.match(text, j + 1)
                if m:
                    out[j] = ' '
                    j = m.end()
                    continue
            if out[j] != '\n':
                out[j] = ' '
            j += 1
        i = j
    return "".join(out)

_IDENT_RE = re.compile(r'(?<![\w$])(?:metaClass|getMetaClass)(?![\w$])')
# Quoted literal on the comment-blanked (not string-blanked) text; position-checked below.
_LITERAL_RE = re.compile(r'''(['"])metaClass\1''')


def _identifier_hits(line):
    return [m.group(0) for m in _IDENT_RE.finditer(line)]


def _literal_hits(cleaned_line, blanked_line):
    """A quoted `metaClass` literal is code only when its own quotes survived the
    string blanker; inside a longer literal they are blanked to spaces."""
    hits = []
    for m in _LITERAL_RE.finditer(cleaned_line):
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
    if DRIVERS_DIR_FRAGMENT not in str(path).replace('\\', '/'):
        return findings

    file_rel = str(path.relative_to(rel_base)).replace('\\', '/')
    blanked_lines = _blank_string_literals("\n".join(cleaned_lines)).split("\n")

    for idx, blanked in enumerate(blanked_lines, 1):
        cleaned = cleaned_lines[idx - 1] if idx - 1 < len(cleaned_lines) else ""
        hits = _identifier_hits(blanked) + _literal_hits(cleaned, blanked)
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
