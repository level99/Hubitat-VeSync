"""
Every file in tests/pyvesync-fixtures/ must be pyvesync's, vendored by the tracker.

PyvesyncCoverageSpec and the virtual parent's FIXTURE_OPS treat these files as
pyvesync's canonical requests. A file that the refresh tool does not vendor can
claim to be pyvesync's while drifting from it, and the weekly tracker never
notices (LUH-O451S-WEU was a hand-built copy of the WUS fixture, pinned two
releases back and missing an op upstream had added). The class is "a fixture
file whose content does not come from tools/pyvesync-tracker/refresh.py at the
pinned tag", checked here as:

  1. every *.yaml in the directory is in refresh.py's FIXTURES, or in
     NOT_VENDORED with a reason (and an allow-listed file must not also be
     vendored, nor be missing);
  2. every FIXTURES entry has its file here (refresh.py silently skips a
     missing one);
  3. the README mapping table lists exactly the FIXTURES entries;
  4. every vendored file's header names the README's pinned tag and its
     FIXTURES upstream path (a stale file, or a hand-built one with a
     hand-written header, fails here; the body is trusted to refresh.py,
     since this test has no network access to compare it);
  5. no tools/virtual_parent_extensions.json entry duplicates a method the
     vendored fixture already supplies with the same key set (an extension
     that pyvesync has caught up with should be removed).

Each check is a pure function with must-catch and must-not-catch fixtures; the
final tests run them against the real repo. No network access.
"""

import ast
import json
import re
from pathlib import Path

import pytest
import yaml

REPO_ROOT = Path(__file__).resolve().parent.parent
FIXTURES_DIR = REPO_ROOT / "tests" / "pyvesync-fixtures"
README = FIXTURES_DIR / "README.md"
REFRESH_PY = REPO_ROOT / "tools" / "pyvesync-tracker" / "refresh.py"
EXTENSIONS_JSON = REPO_ROOT / "tools" / "virtual_parent_extensions.json"

# Files allowed in tests/pyvesync-fixtures/ without being vendored by refresh.py.
# Each needs a reason a reviewer can check. Keep this empty unless a file truly
# cannot come from upstream.
NOT_VENDORED: dict[str, str] = {}


# ---------------------------------------------------------------------------
# Readers
# ---------------------------------------------------------------------------

def read_refresh_fixtures(source: str) -> list[tuple[str, str]]:
    """The literal FIXTURES list from refresh.py, read by AST (no import, no network)."""
    for node in ast.parse(source).body:
        target = None
        if isinstance(node, ast.Assign) and len(node.targets) == 1:
            target = node.targets[0]
        elif isinstance(node, ast.AnnAssign):
            target = node.target
        if isinstance(target, ast.Name) and target.id == "FIXTURES":
            return [tuple(x) for x in ast.literal_eval(node.value)]
    raise AssertionError("refresh.py has no literal FIXTURES assignment")


README_ROW = re.compile(r"^\|\s*`src/tests/api/([^/`]+)/([^/`]+)\.yaml`\s*\|\s*`([^`]+)\.yaml`\s*\|\s*$")


def read_readme_rows(text: str) -> set[tuple[str, str]]:
    """(subdir, name) for every mapping-table row whose vendored name equals the upstream name."""
    rows = set()
    for line in text.splitlines():
        m = README_ROW.match(line.strip())
        if m:
            subdir, upstream, local = m.groups()
            rows.add((subdir, upstream) if upstream == local else (subdir, f"{upstream}->{local}"))
    return rows


def read_pinned_tag(readme_text: str) -> str:
    m = re.search(r"\*\*pyvesync tag:\s*(\S+)", readme_text)
    assert m, "README has no '**pyvesync tag: ...' line"
    return m.group(1)


# ---------------------------------------------------------------------------
# Checks (pure)
# ---------------------------------------------------------------------------

def unvendored_files(files: set[str], fixtures: list[tuple[str, str]], allow: dict[str, str]) -> list[str]:
    vendored = {f"{name}.yaml" for _, name in fixtures}
    problems = []
    for f in sorted(files):
        if f in vendored:
            continue
        reason = allow.get(f)
        if not (isinstance(reason, str) and reason.strip()):
            problems.append(f"{f}: not vendored by refresh.py and not in NOT_VENDORED with a reason")
    for f, reason in sorted(allow.items()):
        if f in vendored:
            problems.append(f"{f}: in NOT_VENDORED but refresh.py vendors it (remove the allow-list entry)")
        elif f not in files:
            problems.append(f"{f}: in NOT_VENDORED but no such file (remove the allow-list entry)")
    return problems


def missing_vendored_files(files: set[str], fixtures: list[tuple[str, str]]) -> list[str]:
    return [f"{name}.yaml: in refresh.py FIXTURES but missing here (refresh.py would skip it)"
            for _, name in fixtures if f"{name}.yaml" not in files]


def readme_table_drift(rows: set[tuple[str, str]], fixtures: list[tuple[str, str]]) -> list[str]:
    want = set(fixtures)
    problems = [f"README row {r} has no refresh.py FIXTURES entry" for r in sorted(rows - want)]
    problems += [f"refresh.py FIXTURES entry {r} has no README row" for r in sorted(want - rows)]
    return problems


def header_problems(name: str, subdir: str, text: str, pinned_tag: str) -> list[str]:
    header = []
    for line in text.splitlines():
        if line.startswith("#") or not line.strip():
            header.append(line)
            continue
        break
    tag = next((re.match(r"#\s*Tag:\s*(\S+)", h) for h in header if re.match(r"#\s*Tag:", h)), None)
    path = next((re.match(r"#\s*Original path:\s*(\S+)", h) for h in header
                 if re.match(r"#\s*Original path:", h)), None)
    problems = []
    if not tag or tag.group(1) != pinned_tag:
        problems.append(f"{name}.yaml: header Tag is {tag.group(1) if tag else 'missing'}, "
                        f"README pins {pinned_tag}")
    want_path = f"src/tests/api/{subdir}/{name}.yaml"
    if not path or path.group(1) != want_path:
        problems.append(f"{name}.yaml: header Original path is {path.group(1) if path else 'missing'}, "
                        f"expected {want_path}")
    return problems


def redundant_extensions(extensions: dict, fixture_texts: dict[str, str]) -> list[str]:
    """Extension methods the vendored fixture already supplies with an identical key set."""
    problems = []
    for fixture, entry in extensions.items():
        if fixture.startswith("_") or fixture not in fixture_texts:
            continue
        raw = yaml.safe_load(fixture_texts[fixture]) or {}
        canonical: dict[str, set] = {}
        for op in raw.values():
            payload = ((op or {}).get("json_object") or {}).get("payload") or {}
            if payload.get("method"):
                keys = tuple(sorted((payload.get("data") or {}).keys()))
                canonical.setdefault(payload["method"], set()).add(keys)
        for ext in entry.get("method_extensions", []):
            variants = ext.get("dataKeyVariants") or [ext.get("dataKeys", [])]
            ext_keys = {tuple(sorted(v)) for v in variants}
            if ext["method"] in canonical and ext_keys <= canonical[ext["method"]]:
                problems.append(f"{fixture}: extension {ext['method']} {sorted(ext_keys)} is already "
                                f"supplied by the vendored fixture; remove it")
    return problems


# ---------------------------------------------------------------------------
# Fixtures for the checks
# ---------------------------------------------------------------------------

FX = [("vesynchumidifier", "A"), ("vesyncfan", "B")]


@pytest.mark.parametrize("files, allow", [
    ({"A.yaml", "B.yaml", "C.yaml"}, {}),                          # C hand-built, unlisted
    ({"A.yaml", "B.yaml", "C.yaml"}, {"C.yaml": "  "}),            # blank reason
    ({"A.yaml", "B.yaml"}, {"A.yaml": "x"}),                       # allow-listed but vendored
    ({"A.yaml", "B.yaml"}, {"Z.yaml": "gone"}),                    # allow-listed but absent
])
def test_unvendored_must_catch(files, allow):
    assert unvendored_files(files, FX, allow)


@pytest.mark.parametrize("files, allow", [
    ({"A.yaml", "B.yaml"}, {}),
    ({"A.yaml", "B.yaml", "C.yaml"}, {"C.yaml": "derived from A for a variant upstream lacks"}),
    ({"A.yaml"}, {}),                                              # missing file is check 2's job
])
def test_unvendored_must_not_catch(files, allow):
    assert unvendored_files(files, FX, allow) == []


def test_missing_vendored_file():
    assert missing_vendored_files({"A.yaml"}, FX) == [
        "B.yaml: in refresh.py FIXTURES but missing here (refresh.py would skip it)"]
    assert missing_vendored_files({"A.yaml", "B.yaml", "extra.yaml"}, FX) == []


def test_readme_table_drift():
    good = "| `src/tests/api/vesynchumidifier/A.yaml` | `A.yaml` |\n| `src/tests/api/vesyncfan/B.yaml` | `B.yaml` |\n"
    assert readme_table_drift(read_readme_rows(good), FX) == []
    missing = "| `src/tests/api/vesynchumidifier/A.yaml` | `A.yaml` |\n"
    assert readme_table_drift(read_readme_rows(missing), FX)
    renamed = good.replace("| `B.yaml` |", "| `B2.yaml` |")
    assert readme_table_drift(read_readme_rows(renamed), FX)


GOOD_HEADER = ("# pyvesync canonical request fixtures — A\n# Source: https://github.com/webdjoe/pyvesync\n"
               "# Tag: 3.5.1 (commit abc — 2026-11-08)\n# Original path: src/tests/api/vesynchumidifier/A.yaml\n\n"
               "op:\n  json_object: {}\n")


def test_header_must_not_catch():
    assert header_problems("A", "vesynchumidifier", GOOD_HEADER, "3.5.1") == []


@pytest.mark.parametrize("text", [
    GOOD_HEADER.replace("3.5.1", "3.4.2"),                                       # stale tag
    GOOD_HEADER.replace("vesynchumidifier/A.yaml", "vesynchumidifier/A-WUS.yaml"),  # copied from a sibling
    GOOD_HEADER.replace("# Tag: 3.5.1 (commit abc — 2026-11-08)\n", ""),         # no tag
    "op:\n  json_object: {}\n",                                                  # no header at all
])
def test_header_must_catch(text):
    assert header_problems("A", "vesynchumidifier", text, "3.5.1")


FIXTURE_TEXT = ("op1:\n  json_object:\n    payload:\n      method: setLight\n"
                "      data: {a: 1, b: 2}\n")


@pytest.mark.parametrize("ext", [
    {"method": "setLight", "dataKeys": ["b", "a"]},
    {"method": "setLight", "dataKeyVariants": [["a", "b"]]},
])
def test_redundant_extension_must_catch(ext):
    assert redundant_extensions({"F": {"method_extensions": [ext]}}, {"F": FIXTURE_TEXT})


@pytest.mark.parametrize("ext", [
    {"method": "setOther", "dataKeys": ["a"]},           # method not in the fixture
    {"method": "setLight", "dataKeys": ["a", "c"]},      # same method, different keys
])
def test_redundant_extension_must_not_catch(ext):
    assert redundant_extensions({"F": {"method_extensions": [ext]}, "_comment": []},
                                {"F": FIXTURE_TEXT}) == []


# ---------------------------------------------------------------------------
# The real repo
# ---------------------------------------------------------------------------

def _repo():
    fixtures = read_refresh_fixtures(REFRESH_PY.read_text(encoding="utf-8"))
    files = {p.name for p in FIXTURES_DIR.glob("*.yaml")}
    readme = README.read_text(encoding="utf-8")
    return fixtures, files, readme


def test_repo_every_fixture_file_is_vendored():
    fixtures, files, _ = _repo()
    assert files, f"no fixtures found in {FIXTURES_DIR}"
    problems = unvendored_files(files, fixtures, NOT_VENDORED) + missing_vendored_files(files, fixtures)
    assert problems == [], "\n".join(problems)


def test_repo_readme_table_matches_refresh():
    fixtures, _, readme = _repo()
    problems = readme_table_drift(read_readme_rows(readme), fixtures)
    assert problems == [], "\n".join(problems)


def test_repo_vendored_headers_match_pinned_tag_and_path():
    fixtures, files, readme = _repo()
    pinned = read_pinned_tag(readme)
    problems = []
    for subdir, name in fixtures:
        if f"{name}.yaml" in files:
            problems += header_problems(name, subdir, (FIXTURES_DIR / f"{name}.yaml").read_text(encoding="utf-8"), pinned)
    assert problems == [], "\n".join(problems)


def test_repo_no_redundant_extensions():
    _, files, _ = _repo()
    extensions = json.loads(EXTENSIONS_JSON.read_text(encoding="utf-8"))
    texts = {Path(f).stem: (FIXTURES_DIR / f).read_text(encoding="utf-8") for f in files}
    problems = redundant_extensions(extensions, texts)
    assert problems == [], "\n".join(problems)
