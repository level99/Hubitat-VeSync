"""
blocked_terms.py — RULE62: install-specific terms must not appear in any committable file.

WHY: device labels (often carrying a family member's name), room names and real
hub device/driver/app ids are install-specific. In this public repo they are a
privacy leak, and the shapes are open-ended (a label is free text), so no public
regex can enumerate them. The terms themselves cannot be listed in the public
config either: naming them there would publish them. They live in the gitignored
local overlay tests/lint_config.local.yaml under `blocked_terms:`, merged by
lint.load_config(); the public tests/lint_config.yaml keeps `blocked_terms: []`.

MATCH: each term is matched case-insensitively as a whole word or phrase: no word
character directly before or after it, and any run of whitespace (newlines
included) between its words. The whole file text is searched, so a two-word
label wrapped across two lines of markdown is caught; the finding points at the
line where the match starts. A numeric id "9999" does not match inside "99991"
or "v9999".

SCOPE: every file git would commit: tracked files plus untracked files that are
not gitignored (`git ls-files --cached --others --exclude-standard`), so a new
file is checked before it is staged. That is wider than lint's per-file scan
set: docs/, .github/, ROADMAP.md etc. are covered, while gitignored
maintainer-local notes (TODO*.md, PERSONAL.md) are not. pii_allow_patterns do
not apply: those exempt placeholder emails, never a real label. The overlay that
was actually loaded (beside whichever --config is in use) is never scanned for
terms (its matches would echo the blocklist into lint output); instead, if it is
itself committable (tracked, staged, e.g. force-added, or untracked and not
gitignored), RULE62_overlay_committable FAILs naming only its path. Encoding and
binary detection go by content (see decode_text), never by file suffix.

NO TERMS: the rule is silent when no terms load and the overlay never meant to
supply any: no overlay at all (a contributor clone, CI), or an overlay that only
configures other keys (e.g. blocked_domains alone). When the overlay names
blocked_terms, or a near-miss of it (blocked_term, blockedTerms, ...), yet no
terms load, an empty list or a misspelled key would otherwise turn the rule off
silently, so the user sees:
  - for a misspelled key: a stderr note from lint.load_config() at load ("key ...
    is not overlay-mergeable; ignored") plus one RULE62_no_blocked_terms WARN;
  - for an empty `blocked_terms: []`: the WARN only.
The load-time note stays because it is the generic notice for any unknown overlay
key and is printed whether or not this rule runs. lint.load_config() records the
overlay's path and top-level keys as config['_local_overlay'] /
config['_local_overlay_keys'].

The finding title never repeats the term; the line context does, and only on the
machine that holds the overlay.
"""

import codecs
import difflib
import re
import subprocess
from pathlib import Path
from lint_rules._helpers import make_finding_for_file, malformed_string_list, config_file_label

# Byte-order marks, longest first: the UTF-32-LE BOM starts with the UTF-16-LE one.
_BOMS = (
    (codecs.BOM_UTF32_LE, "utf-32"),
    (codecs.BOM_UTF32_BE, "utf-32"),
    (codecs.BOM_UTF8, "utf-8-sig"),
    (codecs.BOM_UTF16_LE, "utf-16"),
    (codecs.BOM_UTF16_BE, "utf-16"),
)


_SNIFF_BYTES = 4096
_UTF16_NUL_SHARE = 0.9        # share of NULs on one byte parity
_UTF16_PRINTABLE_SHARE = 0.8  # share of printable ASCII (or tab/CR/LF) on the other


def _printable_share(b: bytes) -> float:
    return sum(1 for c in b if c in (9, 10, 13) or 32 <= c < 127) / len(b)


def _bomless_utf16_codec(data: bytes):
    """'utf-16-le' / 'utf-16-be' for BOM-less UTF-16 text, else None.

    Mostly-ASCII UTF-16 puts a NUL on every other byte: odd positions for LE
    ("Z\\0e\\0"), even positions for BE ("\\0Z\\0e"). Require that on over 90% of one
    parity in the first 4 KB AND mostly printable ASCII on the other, so binary
    with scattered NULs is not mistaken for text.
    """
    sample = data[:_SNIFF_BYTES]
    if len(sample) < 4:
        return None
    even, odd = sample[0::2], sample[1::2]
    if odd.count(0) / len(odd) > _UTF16_NUL_SHARE and _printable_share(even) > _UTF16_PRINTABLE_SHARE:
        return "utf-16-le"
    if even.count(0) / len(even) > _UTF16_NUL_SHARE and _printable_share(odd) > _UTF16_PRINTABLE_SHARE:
        return "utf-16-be"
    return None


def decode_text(data: bytes):
    """Decide by content, not file suffix, how to read a file; None means binary (skip).

    - a UTF-8/16/32 BOM: decode with that codec (a UTF-16 file read as UTF-8 would
      interleave NULs between letters and silently match nothing);
    - no BOM but NULs on alternating bytes with ASCII between them: BOM-less
      UTF-16 LE/BE (see _bomless_utf16_codec);
    - any other NUL byte: binary, skipped;
    - otherwise UTF-8, falling back to cp1252 for legacy 8-bit text.
    So text with any extension (.svg, .txt, an extension-less script) is scanned.
    """
    for bom, codec in _BOMS:
        if data.startswith(bom):
            return data.decode(codec, errors="replace")
    if b"\0" in data:
        codec = _bomless_utf16_codec(data)
        return data.decode(codec, errors="replace") if codec else None
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return data.decode("cp1252", errors="replace")


def compile_terms(terms):
    """One case-insensitive whole-word/phrase pattern per term (a list; see malformed_string_list)."""
    if terms is not None and not isinstance(terms, list):
        raise TypeError(f"blocked_terms must be a list, got {type(terms).__name__}")
    patterns = []
    for term in terms or []:
        words = str(term).split()
        if not words:
            continue
        body = r'\s+'.join(re.escape(w) for w in words)
        patterns.append(re.compile(r'(?<!\w)' + body + r'(?!\w)', re.IGNORECASE))
    return patterns


def scan_text(text, patterns):
    """Sorted 1-based line numbers where any pattern's match starts.

    Searches the whole text (not line by line) so a phrase whose words are split
    by a newline still matches; each match offset is mapped to its line.
    """
    hits = set()
    for p in patterns:
        for m in p.finditer(text):
            hits.add(text.count("\n", 0, m.start()) + 1)
    return sorted(hits)


def _committable_files(repo_root: Path):
    """Tracked files plus untracked, non-ignored ones (what `git add -A` would pick up)."""
    out = subprocess.check_output(["git", "-C", str(repo_root), "ls-files", "-z",
                                   "--cached", "--others", "--exclude-standard"])
    return sorted({p for p in out.decode("utf-8").split("\0") if p})


def _normalized(key: str) -> str:
    return re.sub(r"[^a-z]", "", key.lower())


def overlay_meant_terms(overlay_keys) -> list:
    """Overlay keys that are blocked_terms or a near miss of it (case, separators, a
    dropped/extra letter): blocked_term, blockedTerms, Blocked-Terms, blocked_trems."""
    target = _normalized("blocked_terms")
    meant = []
    for key in overlay_keys or []:
        n = _normalized(str(key))
        if n == target or difflib.SequenceMatcher(None, n, target).ratio() >= 0.85:
            meant.append(str(key))
    return meant


def _overlay_location(repo_root: Path, config: dict):
    """(repo-relative path or None, absolute Path or None) of the overlay actually loaded.

    Taken from config['_local_overlay'], which lint.load_config() sets from the
    config file in use, so `--config tests/custom.yaml` excludes tests/custom.local.yaml.
    """
    loaded = config.get('_local_overlay')
    if not loaded:
        return None, None
    abs_path = Path(loaded).resolve()
    try:
        return abs_path.relative_to(repo_root.resolve()).as_posix(), abs_path
    except ValueError:
        return None, abs_path  # outside the repo, or a different spelling of the same path


def _is_overlay(repo_root: Path, rel: str, overlay_rel, overlay_abs) -> bool:
    if overlay_rel is not None:
        return rel == overlay_rel
    if overlay_abs is None or Path(rel).name != overlay_abs.name:
        return False
    try:
        return (repo_root / rel).samefile(overlay_abs)
    except OSError:
        return False


def _overlay_publish_findings(repo_root: Path, overlay_rel, overlay_abs=None):
    """One FAIL when the loaded overlay itself would be published: it is tracked, staged, or
    untracked but not gitignored. The finding names the path only, never the file's contents.

    The overlay is identified the same way the term scan excludes it (_is_overlay): by its
    repo-relative path, or, when the loaded path is a different spelling of a repo file (a
    mapped drive vs its UNC target, a link), by samefile against the committable files."""
    if overlay_rel is None and overlay_abs is not None:
        overlay_rel = next((rel for rel in _committable_files(repo_root)
                            if _is_overlay(repo_root, rel, None, overlay_abs)), None)
    if overlay_rel is None:
        return []  # no overlay, or one outside this repo (git cannot publish it from here)
    tracked = subprocess.check_output(
        ["git", "-C", str(repo_root), "ls-files", "-z", "--cached", "--", overlay_rel])
    if tracked.strip(b"\0"):
        state = "tracked or staged in git"
    elif overlay_rel in _committable_files(repo_root):
        state = "untracked but not gitignored, so `git add -A` would stage it"
    else:
        return []
    return [make_finding_for_file(
        severity="FAIL",
        rule_id="RULE62_overlay_committable",
        title=f"The loaded local lint overlay {overlay_rel} is {state}",
        file_str=overlay_rel, lineno=0, context="",
        why="RULE62: the overlay holds the private blocklist (install-specific terms and "
            "domains). Committing it publishes exactly what the rule exists to keep out of this "
            "public repo, and the term scan skips the overlay, so nothing else would flag it.",
        fix=f"`git rm --cached {overlay_rel}` (keep the file), and make sure .gitignore "
            f"lists it.",
    )]


def check_rule62_blocked_terms(repo_root: Path, config: dict):
    problem = malformed_string_list(config.get('blocked_terms'))
    if problem:
        shown = config_file_label(config, repo_root)
        return [make_finding_for_file(
            severity="FAIL",
            rule_id="RULE62_bad_blocked_terms",
            title=f"blocked_terms in {shown} is malformed",
            file_str=shown, lineno=0, context="",
            why=f"RULE62: blocked_terms {problem}. The rule cannot run on it, and iterating "
                "a bare string would turn each letter into a pattern.",
            fix="Write blocked_terms as a YAML list (`blocked_terms: []` publicly; real "
                "terms as `- \"...\"` entries only in the gitignored local overlay).",
        )]
    patterns = compile_terms(config.get('blocked_terms'))
    overlay_rel, overlay_abs = _overlay_location(repo_root, config)
    findings = _overlay_publish_findings(repo_root, overlay_rel, overlay_abs)
    if not patterns:
        meant = overlay_meant_terms(config.get('_local_overlay_keys'))
        if overlay_abs is None or not meant:
            return findings  # no overlay, or an overlay that never configures terms
        shown = overlay_rel or str(overlay_abs)
        return findings + [make_finding_for_file(
            severity="WARN",
            rule_id="RULE62_no_blocked_terms",
            title="Local lint overlay names blocked_terms but no terms loaded",
            file_str=shown, lineno=0, context="",
            why=f"RULE62: {shown} has key(s) {meant} for install-specific "
                "terms, but no blocked_terms loaded: the list is empty or the key is "
                "misspelled. The rule is silently doing nothing.",
            fix="Spell the key exactly `blocked_terms:` and give it at least one term, or "
                "remove that key if no terms are meant to be enforced (other overlay keys, "
                "such as blocked_domains, keep working either way).",
        )]
    for rel in _committable_files(repo_root):
        if _is_overlay(repo_root, rel, overlay_rel, overlay_abs):
            continue
        try:
            data = (repo_root / rel).read_bytes()
        except OSError:
            continue  # tracked but deleted (or a directory entry) in the working tree
        text = decode_text(data)
        if text is None:
            continue  # binary content
        # Split on "\n" only, matching scan_text's offset-to-line mapping.
        lines = text.split("\n")
        for lineno in scan_text(text, patterns):
            findings.append(make_finding_for_file(
                severity="FAIL",
                rule_id="RULE62_blocked_term",
                title="Install-specific term from the local blocked_terms overlay",
                file_str=rel, lineno=lineno, context=lines[lineno - 1].strip()[:200],
                why="RULE62: this committable (tracked or untracked, not ignored) file contains "
                    "a term listed in the gitignored "
                    "tests/lint_config.local.yaml blocked_terms (a device label, a name in "
                    "one, or a real hub id). This is a public repo.",
                fix="Replace it with the model name or a neutral placeholder "
                    "(e.g. 'a Core 200S', 'device <id>').",
            ))
    return findings


REPO_LEVEL_RULES = [check_rule62_blocked_terms]
