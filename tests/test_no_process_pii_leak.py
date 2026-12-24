"""Closed-mechanism guard against outbound-text hygiene leaks in shipped source.

Three leak classes are gated across the WHOLE tracked tree — driver/library source,
the Spock specs, and the lint runner/rules:

  1. This-fork PROCESS TOKENS — "cluster N" (the campaign nomenclature) AND the
     broader fork/MCP-pipeline tokens (Tier N, Sweep N, Round N, PR #N, Issue #N,
     Lead-Finding-N, <agent>-N). Like a "PR #N" reference, these are meaningless
     once the work merges and must not live in code, spec, or test comments / method
     names. The behavioural invariant (the BP catalog entry, the neutral description)
     is the durable artifact; the process label that prompted the fix belongs only in
     the commit message. RULE38 (tests/lint_rules/process_token_scrub.py) gates these
     in Drivers/Levoit + tests/ with comment-scoping + an external-provenance
     allowlist, but lint.py does NOT scan src/test/groovy — the Spock specs — so this
     pytest is the layer that covers them there.

  2. INSTALL-SPECIFIC DEVICE IDs — "device 1234", "dev1234" (a hub's own id) and
     "<model> 1234" ("Vital 200S 1234", "Air Purifier 1234"). A maintainer's hub
     device/driver/app numbers are install-specific and have no place in shipped
     source OR in the docs, agent definitions and workflows, so this class is
     scanned more widely than the process tokens (see _tracked_device_id_files).
     Free-text device labels can't be pattern-matched; RULE62 (blocked_terms in
     the gitignored local lint overlay) covers those and any id these shapes miss.

Accepted exceptions (kept passing):
  - "Phase N Round M" driver-header release-history lines (a changelog-in-header
    convention) — the Round match is exempt when the line also carries "Phase".
  - External upstream citations "pyvesync PR #N" / "HA issue #N" / webdjoe/github/
    Homebridge/... — real references that must stay explicit, not scrubbed.
  - PR/Issue tokens in Drivers/Levoit/*.groovy driver source are ALL external
    upstream citations (mirrors RULE38); PR/Issue is not checked there.

Why a pytest rather than a lint rule: lint.py's file discovery only walks
Drivers/Levoit and tests/, NOT src/test/groovy — but the Spock specs were the
predominant leak site (cluster-N comments + method names, install device ids). A
git-ls-files sweep covers what lint.py structurally cannot.

The example ids in this file (1234, 4321, ...) are placeholders; the file
excludes itself from every scan because it must contain each shape.

Scope note — user-assigned device LABELS / room names (e.g. a real room name used
as a fixture deviceName) are handled by the scrub itself plus the spec-fixture
"use a generic Test* / model-code name" convention, NOT by a name deny-list here:
hard-coding the real labels into this public test would re-introduce the very leak
it guards against. Reviewers keep watch for that class; these two mechanical
patterns cover the enumerable ones.
"""
import pathlib
import re
import subprocess
import sys

REPO = pathlib.Path(__file__).resolve().parent.parent

# Files are decoded the way RULE62 decodes them (BOM, BOM-less UTF-16 sniff, UTF-8,
# cp1252; binary skipped), so a UTF-16 doc is not read as NUL-interleaved noise that
# matches nothing. One decoder, shared, so the two guards can't drift apart.
_TESTS_DIR = str(pathlib.Path(__file__).resolve().parent)
if _TESTS_DIR not in sys.path:
    sys.path.insert(0, _TESTS_DIR)
from lint_rules.blocked_terms import decode_text  # noqa: E402


def _read_text(path):
    """Decoded text of a file, or None for binary content."""
    return decode_text(path.read_bytes())


def _display(path):
    try:
        return path.relative_to(REPO).as_posix()
    except ValueError:
        return path.as_posix()

# "cluster 3", "cluster 3b", "cluster3", "cluster-3" (case-insensitive). Deliberately
# scoped to the campaign "cluster" nomenclature only, so the v2.4 driver-header
# phase/release history lines remain a legitimate changelog-in-header convention
# (a must-not-catch fixture below pins that boundary).
CLUSTER_RE = re.compile(r"\bcluster[\s#-]*\d", re.IGNORECASE)

# "<hub object> 1234" — a hub object class (device / driver / app / hub / instance),
# optionally followed by an id label ("ID", "id", "-id", "Id", "no.", "number", a hash
# sign) and a colon or equals sign, then a 3-4 digit id, bare or in a backtick/quote:
# "device 1234", "device ID 1234", "device-id: 1234", "deviceId=1234", "device no. 1234",
# "driver 1234", "app 1234", "hub 1234", "instance 1234", "device `1234`".
# Not flagged (same boundary as the model shape below): versions and dotted firmware,
# dates, paths/ports/ranges, quantities with a unit, HTTP-style "<n> error/response",
# years (skipped in code), and prose ("the device state", "300 devices").
_HUB_OBJECT = r"(?:device|driver|app|hub|instance)"
_ID_LABEL = r"(?:[\s_-]*(?:id|no\.?|number|#))?"
# Shared tail: the id must not run into a word char, % : / -, or a ".<digit>" (version),
# nor be followed by a unit or an HTTP-ish word.
_UNITS = (r"(?:ms|s|sec|secs|seconds|min|mins|minutes|h|hours|rpm|ml|mL|W|V|x|lines|bytes|KB|MB"
          r"|errors?|response|status|code)")
_ID_TAIL = r"(?P<id>\d{3,4})(?![\w%:/-]|\.\d)(?!\s*" + _UNITS + r"\b)"
DEVICE_ID_RE = re.compile(
    # A ":"/"=" must be attached to the word ("deviceId: 1234"); a detached one is a port
    # (" :8080"), so otherwise whitespace is required before the id.
    r"\b" + _HUB_OBJECT + _ID_LABEL + r"(?:[:=]\s*|\s+)[`'\"#]?" + _ID_TAIL, re.IGNORECASE
)


def hub_object_id_hit(line):
    """True if the line carries a "<hub object> <id>" that is not a year."""
    return any(not _YEAR.match(m.group("id")) for m in DEVICE_ID_RE.finditer(line))

# "dev1234" — a hub's own device id in the "dev<id>" form. "dev-2" (an agent
# token), "/dev/null", "devices" and "dev12345" do not match; a year ("dev2026",
# a dev-cycle tag) is skipped in code like the other id shapes.
DEV_HUB_ID_RE = re.compile(r"\bdev(?P<id>\d{3,4})\b", re.IGNORECASE)


def dev_hub_id_hit(line):
    """True if the line carries a "dev<id>" that is not a year."""
    return any(not _YEAR.match(m.group("id")) for m in DEV_HUB_ID_RE.finditer(line))

# "<model-ish word> 1234" — a model name, model code or device-kind noun directly
# followed by a bare 3-4 digit id ("Vital 200S 1234", "Air Purifier 1234",
# "LAP-V201S 1234"). Not flagged:
#   - model numbers themselves ("Core 300S", "Superior 6000S": the digits run into S);
#   - versions, dates, error codes, ports and ranges: the id must not be followed by
#     a word character, one of % : / -, or a "." plus digit (so "1234.5", "2026-05-04",
#     "8080/tcp" and "Fan 1200-1500" pass, while a sentence-ending "1234." is caught);
#   - quantities with a unit ("Fan 1200 rpm", "Purifier 400 ms");
#   - years: a 19xx/20xx value is skipped in code (_YEAR). This is the one known gap
#     shared by all three id shapes (hub object, dev<id>, model): a real id in that
#     range is left to RULE62.
# Brand names and device nouns match in any case ("core 200S 1234"); model CODES stay
# upper-case so lower-case hyphenated prose before a number is not read as a model code.
_MODELISH = (
    r"(?:"
    r"(?i:Core|Vital|Superior|Classic|Dual|OasisMist|Sprout|EverestAir|LV)\s?\d{2,4}(?i:S)?"
    r"|[A-Z]{3}-[A-Z0-9]{3,}(?:-[A-Z0-9]+)*"                     # LAP-V201S, LUH-O451S-WEU
    r"|(?i:Purifier|Humidifier|Fan|Nightlight|Light|Tile|Parent|Integration)"
    r")"
)
MODEL_ID_RE = re.compile(r"\b" + _MODELISH + r"\s+#?" + _ID_TAIL)
_YEAR = re.compile(r"^(?:19|20)\d\d$")

# A real VeSync device cid used as the child's device network id: "vs" + two
# letters + a long hex run (the observed shape, e.g. "vsaq" + 28 hex). Spec and
# fixture cids are synthetic ("test-cid-001", "<MODEL>-CID") and do not match.
VESYNC_CID_RE = re.compile(r"\bvs[a-z]{2}[0-9a-f]{20,}\b", re.IGNORECASE)


def model_id_hit(line):
    """True if the line carries a "<model-ish word> <id>" that is not a year."""
    return any(not _YEAR.match(m.group("id")) for m in MODEL_ID_RE.finditer(line))

# --- Extended fork/MCP process tokens (broader forms of the process-token class) ----
# Each becomes meaningless once its cycle closes (same rationale as "cluster N").
_TIER_RE         = re.compile(r"\bTier[\s#-]*\d", re.IGNORECASE)   # Tier 22 / Tier-25 / Tier#3
_SWEEP_RE        = re.compile(r"\bSweep[\s#-]*\d", re.IGNORECASE)  # Sweep 16 / Sweep #16
_ROUND_RE        = re.compile(r"\bRound\s+\d", re.IGNORECASE)      # Round 3 (spelled out)
_LEAD_FINDING_RE = re.compile(r"\bLead-Finding-?\d", re.IGNORECASE)
_AGENT_RE        = re.compile(r"\b(?:dev|qa|tester)-\d")           # dev-2 / qa-1 / tester-3
_PR_ISSUE_RE     = re.compile(r"\b(?:PR|[Ii]ssue)\s*#\s*\d")       # PR #167 / Issue #42

# "Phase N Round M" driver-header release-history lines are an accepted convention —
# a Round match on a line that also carries "Phase" is exempt.
_PHASE_RE = re.compile(r"\bPhase\b", re.IGNORECASE)

# External upstream citations are allowed for PR #N / Issue #N (they stay explicit).
_EXTERNAL_MARKERS = (
    "pyvesync", "ha pr", "ha issue", "home assistant",
    "homebridge", "smartthings", "webdjoe", "niklas", "github",
)

# Files that legitimately CONTAIN these token forms as documentation / test fixtures,
# so they must not be scanned for the process-token class: the RULE38 rule module (its
# docstring enumerates every form) and the lint test suite (fixture strings that embed
# every token form on purpose). This guard file self-excludes below.
_PROCESS_TOKEN_SKIP_BASENAMES = ("process_token_scrub.py", "lint_test.py")


def _tracked_source_files():
    out = subprocess.check_output(
        ["git", "-C", str(REPO), "ls-files",
         "Drivers/Levoit/*.groovy",
         "src/test/groovy",
         "tests/*.py",
         "tests/lint_rules/*.py"],
        text=True,
    )
    files = []
    for rel in out.splitlines():
        if not rel.strip():
            continue
        # This guard file legitimately contains the patterns (regexes + fixtures).
        if rel.endswith("test_no_process_pii_leak.py"):
            continue
        p = REPO / rel
        if p.suffix in (".groovy", ".py"):
            files.append(p)
    return files


def _tracked_device_id_files():
    """The source files plus docs, agent/command definitions, top-level docs and workflows."""
    out = subprocess.check_output(
        ["git", "-C", str(REPO), "ls-files",
         ":(glob)docs/**/*.md",
         ":(glob).claude/**/*.md",
         ":(glob)*.md",
         ":(glob).github/**"],
        text=True,
    )
    extra = [REPO / rel for rel in out.splitlines()
             if rel.strip() and not rel.endswith("test_no_process_pii_leak.py")]
    return sorted(set(_tracked_source_files()) | set(extra))


def _scan(pattern, files=None):
    """pattern: a compiled regex, or a callable line -> bool."""
    match = pattern if callable(pattern) and not hasattr(pattern, "search") else pattern.search
    hits = []
    for f in (files if files is not None else _tracked_source_files()):
        text = _read_text(f)
        if text is None:
            continue  # binary
        for lineno, line in enumerate(text.splitlines(), 1):
            if match(line):
                hits.append(f"{_display(f)}:{lineno}: {line.strip()[:90]}")
    return hits


def test_no_cluster_process_token_in_source():
    hits = _scan(CLUSTER_RE)
    assert not hits, (
        "Campaign 'cluster N' process-token leaked into shipped source "
        "(use the BP catalog ref / a neutral description; the cluster belongs in the "
        "commit message):\n  " + "\n  ".join(hits)
    )


def test_no_install_device_id_in_source():
    files = _tracked_device_id_files()
    hits = (_scan(hub_object_id_hit, files) + _scan(dev_hub_id_hit, files) + _scan(model_id_hit, files)
            + _scan(VESYNC_CID_RE, files))
    assert not hits, (
        "Install-specific hub id ('device <id>', 'dev<id>', '<model> <id>', a real VeSync "
        "cid/DNI) leaked into a "
        "tracked file (replace with the model name or a neutral 'a live device'):\n  "
        + "\n  ".join(hits)
    )


def test_device_id_scan_covers_docs_agents_and_workflows():
    rels = {f.relative_to(REPO).as_posix() for f in _tracked_device_id_files()}
    for must in ("docs/BUG-PATTERNS.md", "CLAUDE.md", ".github/workflows/lint.yml",
                 ".claude/commands/cut-release.md", "Drivers/Levoit/LevoitCore200S.groovy"):
        assert must in rels, must
    assert not any(r.endswith("test_no_process_pii_leak.py") for r in rels)


# --- must-catch / must-not-catch fixtures (make the guard non-vacuous) -----------

def test_cluster_pattern_catches_known_forms():
    for s in ("// v2.10 cluster 1 (result.code crash class)",
              'def "off() ... (BP29 - cluster 3b)"()',
              "Cluster 3 (v2.10): on()/off() ...",
              "cluster-4", "cluster#2", "cluster3"):
        assert CLUSTER_RE.search(s), s


def test_cluster_pattern_does_not_overmatch():
    for s in ("2026-05-03: v2.4.2 Phase 4 Round 5 - migrated to lib",   # Round, not cluster
              "BP29 gate: off() must gate the optimistic emit",
              "clustered index",                                        # no adjacent digit
              "state.auto_mode change gate"):
        assert not CLUSTER_RE.search(s), s


def test_device_id_pattern_catches_and_does_not_overmatch():
    for s in ("both payload guesses refuted on device 1234 (HTTP 200)",
              "verification (device 1234, 2026-05-01)",
              "Parent device `1234` observed generating spam",
              "on device #4321",
              # id labels between the class word and the id
              "device ID 1234", "device id 1234", "device-id 1234", "device_id=1234",
              "deviceId: 1234", "device no. 1234", "device number 4321", "Device ID: '1234'",
              # the other hub object classes
              "driver 1234 updated", "driver ID 1234", "app 1234", "appId=4321",
              "the hub 1234", "instance 1234", "app id 1234."):
        assert hub_object_id_hit(s), s
    for s in ('deviceType: "LAP-V102S-WUS"',      # model literal
              "the device state is unchanged",      # prose
              "device.currentValue('switch')",      # api call
              "300 devices",                        # digits before 'device'
              "app 2.4.1 release", "hub 2.5.0.126 firmware",   # versions
              "Hubitat hub firmware", "Hubitat 2.4.4.156",     # 'Hubitat' is not 'hub'
              "the app 404 response", "hub 500 error",         # HTTP-ish
              "driver 2026-05-04 change", "app 2026 roadmap",  # date / year
              "hub 8080/tcp", "instance :8080",                # ports
              "device 1200-1500 range", "device 250 ms",       # range / unit
              "app 5.6.60", "device 12345678"):                # version / long number
        assert not hub_object_id_hit(s), s


import pytest  # noqa: E402


@pytest.mark.parametrize("encode", [
    lambda s: b"\xff\xfe" + s.encode("utf-16-le"),   # UTF-16-LE with a BOM
    lambda s: s.encode("utf-16-le"),                  # BOM-less UTF-16-LE
    lambda s: s.encode("utf-8"),                      # plain UTF-8 still works
])
def test_scan_decodes_non_utf8_docs(tmp_path, encode):
    """must-catch: a hub id in a UTF-16 doc is found (read as UTF-8 it would be missed)."""
    doc = tmp_path / "notes.md"
    doc.write_bytes(encode("intro line\npost-deploy on dev1234 and device ID 4321\n"))
    files = [doc]
    assert len(_scan(dev_hub_id_hit, files)) == 1
    assert len(_scan(hub_object_id_hit, files)) == 1


def test_scan_skips_binary(tmp_path):
    """must-not-catch: binary content (NULs, no UTF-16 shape) is skipped, not decoded."""
    blob = tmp_path / "blob.bin"
    blob.write_bytes(b"\x89PNG\r\n\x1a\n\x00\x00dev1234\x00\x07\x00")
    assert _scan(dev_hub_id_hit, [blob]) == []


def test_dev_hub_id_pattern():
    for s in ("post-deploy on dev1234", "Dev4321 logs", "(dev123)",
              "dev2026 build and dev1234"):         # a year beside a real id still hits
        assert dev_hub_id_hit(s), s
    for s in ("resumed dev-2 with fixes",   # agent token
              "redirect to /dev/null",
              "300 devices online",
              "dev12345 build",             # 5 digits: not a hub id shape
              "devDependencies", "dev<id>",
              "the dev2026 cycle", "DEV2027 branch"):   # years
        assert not dev_hub_id_hit(s), s


def test_vesync_cid_pattern():
    assert VESYNC_CID_RE.search("(DNI `vsab0123456789abcdef0123456789ab`)")
    for s in ("test-cid-001", "LUH-O451S-WEU-CID", "vsaq",
              "0123456789abcdef0123456789abcdef",          # hex without the vs.. prefix
              "vsCodeExtensionSettings"):
        assert not VESYNC_CID_RE.search(s), s


def test_model_id_pattern_catches_known_forms():
    for s in ("verified on Vital 200S 1234 + Superior 6000S 4321 deploys",
              "verified on Air Purifier 1234",
              "Core 200S #1234 thrashed",
              "seen on the purifier 1234 last night",
              "LAP-V201S 1234 refreshed",
              "LUH-O451S-WEU 4321, then",
              "Nightlight 1234.",
              "core 200S 1234 thrashed", "VITAL 200s 4321",   # brand names in any case
              "superior 6000S 1234"):
        assert model_id_hit(s), s


def test_model_id_pattern_does_not_overmatch():
    for s in ("Core 300S and Superior 6000S support",   # model numbers
              "OasisMist 1000S humidifier",
              "LV600S Hub Connect",
              "Vital 200S v2.4 release",                # version
              "Fan 2.5 firmware",
              "Humidifier 2026-05-04 incident",         # date
              "Tower Fan 2026 roadmap",                 # bare year (skipped in code)
              "Integration 8080/tcp",                   # port with protocol
              "Integration :8080",
              "Fan 1200 rpm max",                       # unit
              "Purifier 400 ms debounce",
              "Fan 1200-1500 range",                    # range
              "error -11012022 from login",             # error code, no model word
              "LUH-O451S-WEU.yaml fixture",
              "Vital 200S <id> + Superior 6000S <id>"):  # placeholders
        assert not model_id_hit(s), s


# --- Extended fork/MCP process-token guard ---------------------------------------

def _has_external_marker(line):
    low = line.lower()
    return any(m in low for m in _EXTERNAL_MARKERS)


def _is_levoit_driver(path):
    return "Drivers/Levoit/" in path.as_posix() and path.suffix == ".groovy"


def _scan_process_tokens():
    """Scan the tracked tree for the broader fork/MCP process tokens, applying the
    documented exceptions (Phase-Round, external PR/Issue citations, driver-source
    PR/Issue). Returns a list of "file:line: [token] snippet" hit strings."""
    hits = []
    for f in _tracked_source_files():
        if f.name in _PROCESS_TOKEN_SKIP_BASENAMES:
            continue
        is_driver = _is_levoit_driver(f)
        text = _read_text(f)
        if text is None:
            continue  # binary
        for lineno, line in enumerate(text.splitlines(), 1):
            for label, rx in (("Tier", _TIER_RE), ("Sweep", _SWEEP_RE),
                              ("Lead-Finding", _LEAD_FINDING_RE), ("agent", _AGENT_RE)):
                if rx.search(line):
                    hits.append(f"{f.relative_to(REPO).as_posix()}:{lineno}: [{label}] {line.strip()[:90]}")
            # Round: exempt the "Phase N Round M" driver-header release-history line.
            if _ROUND_RE.search(line) and not _PHASE_RE.search(line):
                hits.append(f"{f.relative_to(REPO).as_posix()}:{lineno}: [Round] {line.strip()[:90]}")
            # PR/Issue: driver .groovy refs are all external upstream citations (skip);
            # elsewhere, a same-line external marker (pyvesync/HA/...) is allowed.
            if not is_driver and _PR_ISSUE_RE.search(line) and not _has_external_marker(line):
                hits.append(f"{f.relative_to(REPO).as_posix()}:{lineno}: [PR/Issue] {line.strip()[:90]}")
    return hits


def test_no_extended_process_token_in_source():
    hits = _scan_process_tokens()
    assert not hits, (
        "Fork/MCP process token (Tier N / Sweep N / Round N / PR #N / Issue #N / "
        "Lead-Finding-N / <agent>-N) leaked into shipped source or specs. Replace with "
        "the BP catalog ref or a neutral description; keep external pyvesync/HA citations "
        "explicit (e.g. 'pyvesync PR #505'):\n  " + "\n  ".join(hits)
    )


# --- must-catch / must-not-catch fixtures for the extended patterns ---------------

def test_extended_pattern_catches_known_forms():
    assert _TIER_RE.search("// Tier 22 guard: ...")
    assert _TIER_RE.search("Post-fix (Tier-25): recover the speed")
    assert _SWEEP_RE.search("Sweep #16 remediation")
    assert _SWEEP_RE.search("sweep 17 finding")
    assert _ROUND_RE.search("// Round 3 fix: added null guard")
    assert _LEAD_FINDING_RE.search("Lead-Finding-1: parity guard")
    assert _AGENT_RE.search("resumed dev-2 with fixes")
    assert _AGENT_RE.search("qa-1 flagged this")
    assert _PR_ISSUE_RE.search("upstream maintainer asked for PR #167 rework")
    assert _PR_ISSUE_RE.search("this-fork issue #42 leaked into a spec")


def test_extended_pattern_respects_exceptions():
    # "Phase N Round M" driver-header release-history line — Round match is exempt via Phase.
    phase_line = "2026-05-03: v2.4.2  Phase 4 Round 5 — migrated to LevoitHumidifierLib"
    assert _ROUND_RE.search(phase_line) and _PHASE_RE.search(phase_line)  # exempted at scan time
    # External pyvesync / HA PR/issue citations are allowed (marker present on the line).
    for line in ("per pyvesync PR #505 (EU firmware auto alias)",
                 "HA issue #160387 references LUH-D301S-WUSR",
                 "https://github.com/webdjoe/pyvesync/issues/295 (issue #295)"):
        assert _PR_ISSUE_RE.search(line) and _has_external_marker(line)
    # Prose / non-token uses must NOT match.
    assert not _TIER_RE.search("the tier list is unrelated")   # no adjacent digit
    assert not _ROUND_RE.search("round-trip latency budget")   # no digit after Round
    assert not _AGENT_RE.search("device.currentValue('switch')")
    assert not _PR_ISSUE_RE.search("the issue is transient")   # no # + digit
