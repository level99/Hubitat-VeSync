"""
groovy_lite.py — lightweight Groovy source helpers.

Does NOT attempt a full Groovy parse. Uses regex + brace-balance heuristics
to extract method bodies and strip comments well enough for the structural
checks this linter cares about.
"""

import re


def strip_line_comments(lines):
    """
    Return a list of lines with // single-line comments removed (text before //
    preserved, everything from // onward replaced by empty string).

    Does not handle // inside string literals — acceptable for our heuristics.
    """
    stripped = []
    for line in lines:
        # Simplistic: remove everything from first // that is not inside a string.
        # We handle the common case: optional leading whitespace, then code, then // comment.
        # Edge case (URL in string): tolerated as a false-preserve, not a false-flag.
        in_string = False
        result = []
        i = 0
        while i < len(line):
            ch = line[i]
            if ch == '"' and not in_string:
                in_string = True
                result.append(ch)
            elif ch == '"' and in_string:
                in_string = False
                result.append(ch)
            elif ch == '/' and not in_string and i + 1 < len(line) and line[i + 1] == '/':
                break  # rest of line is a comment
            else:
                result.append(ch)
            i += 1
        stripped.append(''.join(result))
    return stripped


def strip_block_comments(source):
    """
    Remove /* ... */ block comments from source text. Returns cleaned text.
    Preserves line count by replacing comment content with whitespace.
    """
    result = []
    i = 0
    in_block = False
    while i < len(source):
        if not in_block and source[i:i+2] == '/*':
            in_block = True
            result.append('  ')
            i += 2
        elif in_block and source[i:i+2] == '*/':
            in_block = False
            result.append('  ')
            i += 2
        elif in_block:
            # preserve newlines so line numbers stay accurate
            result.append('\n' if source[i] == '\n' else ' ')
            i += 1
        else:
            result.append(source[i])
            i += 1
    return ''.join(result)


def clean_source(raw_text):
    """
    Return (cleaned_text, cleaned_lines) with block comments stripped and
    line comments stripped. Both are used by different rule types.
    """
    no_blocks = strip_block_comments(raw_text)
    lines = no_blocks.splitlines()
    cleaned_lines = strip_line_comments(lines)
    return no_blocks, cleaned_lines


def blank_string_literals(source):
    """
    Return ``source`` with the CONTENTS of string literals replaced by spaces,
    keeping the delimiters and preserving line count. This lets structural
    regexes avoid matching code-looking text that is really string DATA — e.g.
    an assertion whose message contains ``x == x``, or a triple-quoted Groovy
    snippet that contains ``class X extends Y``. Handles ``"``, ``'``, and
    triple-quoted ``\"\"\"`` / ``'''`` strings, plus backslash escapes in the
    single-line forms. Call on comment-stripped text (delimiters inside a
    comment would otherwise be seen as a string opener).
    """
    out = []
    i, n = 0, len(source)
    while i < n:
        three = source[i:i + 3]
        if three == '"""' or three == "'''":
            out.append(three)
            i += 3
            while i < n and source[i:i + 3] != three:
                out.append('\n' if source[i] == '\n' else ' ')
                i += 1
            if i < n:                       # closing triple (absent = unterminated: fine)
                out.append(three)
                i += 3
            continue
        ch = source[i]
        if ch == '"' or ch == "'":
            out.append(ch)
            i += 1
            while i < n and source[i] != ch and source[i] != '\n':
                if source[i] == '\\' and i + 1 < n:   # escape: blank the pair, keep length
                    out.append('  ')
                    i += 2
                else:
                    out.append(' ')
                    i += 1
            if i < n and source[i] == ch:   # closing quote (newline/EOF = unterminated: fine)
                out.append(ch)
                i += 1
            continue
        out.append(ch)
        i += 1
    return ''.join(out)


def string_literal_spans(source):
    """
    Return a list of (start, end) char spans (end exclusive) covering every string
    literal in ``source`` — single ``"``/``'``, triple-quoted, delimiters included.
    Lets a rule tell whether an operator lies INSIDE a string (data) vs between two
    string operands (code), WITHOUT collapsing distinct literals the way blanking
    does — needed by RULE60, whose backreference match would otherwise treat two
    different equal-length literals (`"ab" == "cd"`) as an identical self-comparison.
    Call on comment-stripped text.
    """
    spans = []
    i, n = 0, len(source)
    while i < n:
        three = source[i:i + 3]
        if three == '"""' or three == "'''":
            start = i
            i += 3
            while i < n and source[i:i + 3] != three:
                i += 1
            if i < n:
                i += 3
            spans.append((start, i))
            continue
        ch = source[i]
        if ch == '"' or ch == "'":
            start = i
            i += 1
            while i < n and source[i] != ch and source[i] != '\n':
                i += 2 if (source[i] == '\\' and i + 1 < n) else 1
            if i < n and source[i] == ch:
                i += 1
            spans.append((start, i))
            continue
        i += 1
    return spans


def clean_source_and_strings(raw_text):
    """
    Like clean_source but ALSO blanks string-literal contents. Returns
    (cleaned_text, cleaned_lines) with block comments, string contents, and line
    comments all removed — the right input for structural rules that must not
    match code-looking text inside strings (spec_vacuity RULE60, spec_empty RULE61).
    """
    no_blocks = strip_block_comments(raw_text)
    blanked = blank_string_literals(no_blocks)
    cleaned_lines = strip_line_comments(blanked.splitlines())
    return blanked, cleaned_lines


def find_matching_brace(text, open_pos):
    """
    Given ``open_pos`` at (or before) an opening ``{`` in ``text``, return the
    index of its matching ``}`` via raw brace-balance counting, or -1 if there is
    no ``{`` at/after ``open_pos`` or the brace is unterminated.

    If ``open_pos`` is not itself on a ``{``, scans forward to the first ``{`` at
    or after it. Raw count — does NOT skip braces inside strings or comments;
    callers needing that must pre-clean the text. This is the single brace-balance
    primitive the structural rules share (RULE-12: replacing a rule's private
    walker with this must leave the lint corpus + fixtures byte-identical).
    """
    if open_pos < 0:
        open_pos = 0
    if open_pos >= len(text) or text[open_pos] != '{':
        open_pos = text.find('{', open_pos)
        if open_pos == -1:
            return -1
    depth = 0
    for i in range(open_pos, len(text)):
        ch = text[i]
        if ch == '{':
            depth += 1
        elif ch == '}':
            depth -= 1
            if depth == 0:
                return i
    return -1


def line_of(text, pos):
    """Return the 1-based line number of character position ``pos`` in ``text``."""
    return text.count('\n', 0, pos) + 1


def find_method_bodies(text, method_name):
    """
    Find zero or more method bodies whose def signature matches method_name.
    Returns list of (start_line_1based, body_text) tuples.

    Heuristic: looks for `def method_name(` (allowing args and return type),
    then captures the brace-balanced body.

    Works for typical Groovy driver method definitions. Does NOT handle:
    - Methods defined as closures assigned to variables
    - Methods split across unusual whitespace patterns
    """
    results = []
    # Pattern: optional access modifier + def + method_name + ( ... )
    # Anchored loosely to handle groovy's flexible syntax
    pattern = re.compile(
        r'def\s+' + re.escape(method_name) + r'\s*\(',
        re.MULTILINE
    )
    lines = text.splitlines()

    for m in pattern.finditer(text):
        # Find position in line-terms
        start_pos = m.start()
        start_line = text[:start_pos].count('\n')  # 0-based

        # Scan from match position for the opening brace
        open_brace_pos = text.find('{', m.end())
        if open_brace_pos == -1:
            continue

        # Brace-balance scan (shared primitive; falls back to the opening brace on
        # an unterminated body, preserving the prior inline-loop behavior exactly).
        body_start = open_brace_pos
        close = find_matching_brace(text, open_brace_pos)
        body_end = close if close != -1 else open_brace_pos

        body_text = text[body_start:body_end + 1]
        results.append((start_line + 1, body_text))

    return results


def get_definition_block(text):
    """
    Extract the contents of the top-level metadata { definition(...) { ... } } block.
    Returns the inner text between the outer braces, or empty string if not found.
    """
    m = re.search(r'metadata\s*\{', text)
    if not m:
        return ''
    start = text.find('{', m.start())
    if start == -1:
        return ''
    depth = 0
    for i in range(start, len(text)):
        if text[i] == '{':
            depth += 1
        elif text[i] == '}':
            depth -= 1
            if depth == 0:
                return text[start + 1:i]
    return ''


def find_first_line_matching(pattern, lines, start=0):
    """
    Return the 1-based line number of the first line matching a compiled regex,
    or None if not found. Searches lines[start:].
    """
    for i, line in enumerate(lines[start:], start=start + 1):
        if pattern.search(line):
            return i
    return None
