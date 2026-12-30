#!/usr/bin/env python3
# /// script
# requires-python = ">=3.12"
# dependencies = ["pyyaml"]
# ///
"""
lint.py — Static structural linter for the level99/Hubitat-VeSync driver pack.

Checks driver source files for structural bug patterns and hygiene issues
that can be detected without running the code. Complements the Spock unit
test harness, which tests behavior at runtime.

Usage:
    uv run --python 3.12 tests/lint.py [options]

    Options:
      --paths PATH [PATH ...]   Files or directories to lint (default: Drivers/ + tests/)
      --strict                  Treat WARN as FAIL (used in CI)
      --json                    Machine-readable JSON output
      --config PATH             Lint config file (default: tests/lint_config.yaml)

Exit codes:
    0  PASS  — no FAIL findings (WARNs allowed in non-strict mode)
    1  FAIL  — one or more FAIL findings, OR any finding in --strict mode
    2  WARN  — no FAILs but one or more WARNs (non-strict mode only)
"""

import argparse
import json
import os
import sys
from pathlib import Path


# ---------------------------------------------------------------------------
# Exemption handling
# ---------------------------------------------------------------------------

def _validate_exemptions(exemptions: list) -> None:
    """
    Validate exemption entries from config. Raises ValueError on bad entries.
    Each entry must have rule_id (str), file (str), and reason (non-empty str).
    """
    for i, entry in enumerate(exemptions):
        if not isinstance(entry, dict):
            raise ValueError(f"Exemption #{i} is not a mapping: {entry!r}")
        rule_id = entry.get('rule_id', '')
        file_ = entry.get('file', '')
        reason = entry.get('reason', '')
        if not rule_id:
            raise ValueError(f"Exemption #{i} missing required field 'rule_id'")
        if not file_:
            raise ValueError(f"Exemption #{i} missing required field 'file'")
        if not reason or not str(reason).strip():
            raise ValueError(
                f"Exemption #{i} ({rule_id!r} on {file_!r}) has empty 'reason'. "
                "Every exemption must have a substantive explanation."
            )


def _build_exemption_set(config: dict) -> set:
    """
    Parse exemptions from config, validate them, and return a set of
    (rule_id, normalized_file) pairs. File paths are normalized to forward
    slashes for cross-platform comparison.
    Also validates that rule_ids look plausible (non-empty string).
    Returns empty set and prints a warning if validation fails.
    """
    raw = config.get('exemptions', [])
    if not raw:
        return set()
    try:
        _validate_exemptions(raw)
    except ValueError as e:
        print(f"[ERROR] lint_config.yaml exemptions invalid: {e}", file=sys.stderr)
        sys.exit(1)
    result = set()
    for entry in raw:
        rule_id = str(entry['rule_id']).strip()
        file_ = str(entry['file']).replace('\\', '/').strip()
        result.add((rule_id, file_))
    return result


def _assert_all_severities_valid(findings: list) -> None:
    """
    Hard-check: every finding MUST have severity in ('FAIL', 'WARN').

    This is the choke-point that closes the dead-gate class.  It is called
    once at the genuinely-final position in finding collection — after ALL
    post-exemption appends (LINT_UNUSED_EXEMPTION etc.) and before the sort
    and exit-code computation.  Placing it here means it covers every finding
    that will ever appear in output, including harness-internal findings
    appended by lint.py itself.

    Raises RuntimeError on the first finding whose severity is missing or
    not in ('FAIL', 'WARN').  Callers must not catch RuntimeError from this
    function — a bad severity is a programmer error in a rule module and
    must abort the run loudly.
    """
    for f in findings:
        sev = f.get('severity')
        if sev not in ('FAIL', 'WARN'):
            raise RuntimeError(
                f"lint internal error: rule {f.get('rule_id')!r} emitted invalid severity "
                f"{sev!r} (must be 'FAIL' or 'WARN'). Check the rule implementation."
            )


def _apply_exemptions(findings: list, exemption_set: set, repo_root: Path) -> tuple:
    """
    Filter findings that match an exemption (rule_id, file) pair.
    Returns (kept_findings, exempted_count, unused_exemptions).
    File paths in findings are normalized to forward slashes for comparison.
    unused_exemptions is the subset of exemption_set that matched nothing —
    callers should warn about these (likely stale or mistyped entries).
    """
    if not exemption_set:
        return findings, 0, set()
    kept = []
    exempted = 0
    matched_exemptions = set()
    for f in findings:
        file_str = str(f.get('file', '')).replace('\\', '/')
        rule_id = f.get('rule_id', '')
        key = (rule_id, file_str)
        if key in exemption_set:
            exempted += 1
            matched_exemptions.add(key)
        else:
            kept.append(f)
    unused_exemptions = exemption_set - matched_exemptions
    return kept, exempted, unused_exemptions

# ---------------------------------------------------------------------------
# Load config
# ---------------------------------------------------------------------------

# Keys a gitignored local overlay may contribute. An overlay may only ADD to
# privacy enforcement lists, so a local run is stricter than CI (it enforces
# private values CI never sees) and never looser. It may not add exemptions,
# allow-patterns, or change any other rule's configuration; any other key is
# warned about and ignored.
OVERLAY_MERGE_KEYS = ('blocked_domains', 'blocked_terms')


def local_overlay_path(config_path: Path) -> Path:
    """Sibling overlay for a config file: lint_config.yaml -> lint_config.local.yaml."""
    return config_path.with_name(f"{config_path.stem}.local{config_path.suffix}")


def load_config(config_path: Path) -> dict:
    """Load the public config, then merge the gitignored local overlay if present.

    The overlay (``<stem>.local.yaml`` beside the config) holds values that must
    be enforced locally but never published, such as the maintainer's private
    domains. Only keys in OVERLAY_MERGE_KEYS are merged (list union, public
    entries first); any other overlay key is reported on stderr and ignored. A
    missing overlay is the normal case for a contributor clone.

    An overlay that exists but cannot be used (YAML parse error, not a mapping,
    empty, or a merge key that is not a list of non-empty strings) exits lint
    non-zero naming the file: carrying on would silently drop the local
    enforcement the file exists to provide.
    """
    config = _load_yaml_file(config_path)
    # Rules that validate a public value name the file it came from.
    config['_config_path'] = str(config_path)
    overlay_path = local_overlay_path(config_path)
    if overlay_path.exists():
        # Lets a rule tell "no overlay" (silent) from "overlay with nothing for me" (WARN).
        config['_local_overlay'] = str(overlay_path)
        overlay = _load_overlay_strict(overlay_path)
        # The overlay's own top-level keys (merged or not), so a rule can tell a
        # misspelled key for it from an overlay that never meant to configure it.
        config['_local_overlay_keys'] = [str(k) for k in overlay.keys()]
        for key, value in overlay.items():
            if key not in OVERLAY_MERGE_KEYS:
                print(f"[WARN] {overlay_path.name}: key {key!r} is not overlay-mergeable; ignored",
                      file=sys.stderr)
                continue
            if not isinstance(value, list) or not all(isinstance(v, str) and v.strip() for v in value):
                _overlay_fail(overlay_path, f"{key!r} must be a list of non-empty strings, "
                                            f"got {type(value).__name__}: {value!r}")
            public = config.get(key)
            if public is not None and not isinstance(public, list):
                # A malformed public value (e.g. a bare string, which list() would split
                # into letters) is left as-is for the owning rule to report as a FAIL.
                continue
            merged = list(public or [])
            for item in value:
                if item not in merged:
                    merged.append(item)
            config[key] = merged
    return config


def _overlay_fail(overlay_path: Path, problem: str):
    raise SystemExit(
        f"[ERROR] local lint overlay {overlay_path}: {problem}. Fix or delete the file; "
        f"lint will not run with its private entries silently dropped."
    )


def _load_overlay_strict(overlay_path: Path) -> dict:
    """Parse the local overlay, exiting non-zero on any problem instead of returning {}."""
    try:
        import yaml
    except ImportError:
        _overlay_fail(overlay_path, "pyyaml is not available to read it")
    try:
        with open(overlay_path, encoding='utf-8') as f:
            overlay = yaml.safe_load(f)
    except (OSError, yaml.YAMLError) as e:
        _overlay_fail(overlay_path, f"cannot be read or parsed ({e})")
    if not isinstance(overlay, dict) or not overlay:
        _overlay_fail(overlay_path, "must be a non-empty YAML mapping (e.g. blocked_domains: [...])")
    return overlay


def _load_yaml_file(config_path: Path) -> dict:
    """Load one YAML config file, falling back to empty dict if pyyaml unavailable."""
    if not config_path.exists():
        return {}
    try:
        import yaml
        with open(config_path, encoding='utf-8') as f:
            return yaml.safe_load(f) or {}
    except ImportError:
        # pyyaml not available — try JSON fallback (shouldn't happen with uv)
        try:
            with open(config_path.with_suffix('.json'), encoding='utf-8') as f:
                return json.load(f)
        except (FileNotFoundError, json.JSONDecodeError):
            return {}
    except Exception:
        return {}


# ---------------------------------------------------------------------------
# Rule registry + per-file runners
# ---------------------------------------------------------------------------

def _collect_per_file_rules():
    """Import all rule modules and return a flat list of per-file rule functions."""
    from lint_rules import (
        bug_patterns, logging_discipline, sandbox_safety, pii_scan, reentrance,
        driver_app_only_api, agent_pointer_integrity, bp16_watchdog_call_site,
        groovy_javadoc_terminator, bp18_null_guard, captureDiagnostics_presence,
        library_no_top_block_comment, direct_log_calls,
        bp24_state_switch_dead_branch, bp24_auto_on_guard_missing,
        bp25_case_sensitivity,
        bp14_poll_persistence, bp17_poll_health, bp22_network_breaker,
        bp26_unsafe_int_coercion,
        bp28_level_off_ambiguity,
        bp29_noon_write_feedback,
        bp6_speed_level_power_gate,
        bool_coercion_as_integer,
        process_token_scrub,
        changelog_tmi,
        device_shorthand_leak,
        malformed_capability,
        recordError_key_style,
        capability_coherence,
        bp30_single_threaded,
        bp30_dedup_after_delegation,
        bp30_dedup_clear_on_failure,
        result_map_guard,
        private_scheduled_handler,
        power_write_reporter,
        switch_toggle_sync,
        bare_bool_flag_eq,
        temperature_scale_emit,
        sandbox_forbidden_calls,
        sandbox_metaclass,
        lib_hook_contract,
        bp29_emit_after_write,
    )
    rules = []
    for module in [
        bug_patterns, logging_discipline, sandbox_safety, pii_scan, reentrance,
        driver_app_only_api, agent_pointer_integrity, bp16_watchdog_call_site,
        groovy_javadoc_terminator, bp18_null_guard, captureDiagnostics_presence,
        library_no_top_block_comment, direct_log_calls,
        bp24_state_switch_dead_branch, bp24_auto_on_guard_missing,
        bp25_case_sensitivity,
        bp14_poll_persistence, bp17_poll_health, bp22_network_breaker,
        bp26_unsafe_int_coercion,
        bp28_level_off_ambiguity,
        bp29_noon_write_feedback,
        bp6_speed_level_power_gate,
        bool_coercion_as_integer,
        process_token_scrub,
        changelog_tmi,
        device_shorthand_leak,
        malformed_capability,
        recordError_key_style,
        capability_coherence,
        bp30_single_threaded,
        bp30_dedup_after_delegation,
        bp30_dedup_clear_on_failure,
        result_map_guard,
        private_scheduled_handler,
        power_write_reporter,
        switch_toggle_sync,
        bare_bool_flag_eq,
        temperature_scale_emit,
        sandbox_forbidden_calls,
        sandbox_metaclass,
        lib_hook_contract,
        bp29_emit_after_write,
    ]:
        rules.extend(module.ALL_RULES)
    return rules


def _collect_repo_level_rules():
    """Return list of (check_fn, needs_repo_root) for repo-wide checks."""
    from lint_rules import (manifest_consistency, doc_sync, version_lockstep, readme_devices_sync,
                            whitelist_parity, docverify, spec_vacuity, spec_empty, blocked_terms,
                            pii_scan, dtype_registry, readme_lib_parity)
    return [
        pii_scan.check_rule16_blocked_domains_shape,
        blocked_terms.check_rule62_blocked_terms,
        manifest_consistency.check_rule18_manifest_consistency,
        doc_sync.check_rule19_doc_sync,
        version_lockstep.check_rule20_version_lockstep,
        readme_devices_sync.check_rule21_readme_devices_sync,
        whitelist_parity.check_rule22_whitelist_parity,
        docverify.check_rule59_docverify,
        spec_vacuity.check_rule60_spec_vacuity,
        spec_empty.check_rule61_spec_empty,
        dtype_registry.check_rule64_dtype_registry,
        readme_lib_parity.check_rule65_readme_lib_parity,
    ]


# ---------------------------------------------------------------------------
# File collection
# ---------------------------------------------------------------------------

# Extensions scanned by per-file rules
SCANNED_EXTENSIONS = {
    '.groovy', '.md', '.json', '.yaml', '.yml', '.txt', '.gradle', '.xml', '.html', '.py',
}

# Directories to always skip
SKIP_DIRS = {
    '.git', '.gradle', 'build', '.gemini', 'gradle',
    '__pycache__', '.pytest_cache', 'node_modules',
}

# Files to always skip (relative path fragments)
SKIP_FILE_FRAGMENTS = {
    'gradlew', 'gradlew.bat', 'gradle-wrapper.jar',
}


def collect_files(paths: list[Path], repo_root: Path) -> list[Path]:
    """
    Walk each path; collect files appropriate for per-file linting.
    Returns deduplicated sorted list of absolute Paths.
    """
    collected = set()
    for p in paths:
        if p.is_file():
            collected.add(p.resolve())
        elif p.is_dir():
            for root, dirs, files in os.walk(p):
                root_path = Path(root)
                # Prune skip dirs
                dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
                for fname in files:
                    fpath = root_path / fname
                    ext = fpath.suffix.lower()
                    if ext not in SCANNED_EXTENSIONS:
                        continue
                    if fname in SKIP_FILE_FRAGMENTS:
                        continue
                    collected.add(fpath.resolve())

    return sorted(collected)


# ---------------------------------------------------------------------------
# Per-file lint runner
# ---------------------------------------------------------------------------

def lint_file(path: Path, rules: list, config: dict, repo_root: Path) -> list[dict]:
    """Run all per-file rules against a single file. Returns list of findings."""
    from lint_rules._helpers import repo_relative
    try:
        raw_text = path.read_text(encoding='utf-8', errors='replace')
    except (OSError, IOError) as e:
        return [{
            "severity": "WARN",
            "rule_id": "LINT_READ_ERROR",
            "title": f"Cannot read file: {e}",
            "file": repo_relative(path, repo_root),
            "line": 0,
            "context": "",
            "why": "Lint tool cannot read this file.",
            "fix": "Check file permissions.",
        }]

    raw_lines = raw_text.splitlines()

    from lint_rules.groovy_lite import clean_source
    _, cleaned_lines = clean_source(raw_text)

    findings = []
    for rule_fn in rules:
        try:
            result = rule_fn(
                path=path,
                raw_lines=raw_lines,
                cleaned_lines=cleaned_lines,
                raw_text=raw_text,
                config=config,
                rel_base=repo_root,
            )
            findings.extend(result)
        except Exception as e:
            findings.append({
                "severity": "WARN",
                "rule_id": "LINT_RULE_ERROR",
                "title": f"Rule {rule_fn.__name__} crashed: {e}",
                "file": repo_relative(path, repo_root),
                "line": 0,
                "context": "",
                "why": "Bug in the lint rule itself — please report.",
                "fix": "Check the lint rule implementation.",
            })

    return findings


# ---------------------------------------------------------------------------
# Output formatting
# ---------------------------------------------------------------------------

def format_human(findings: list[dict], files_scanned: int, strict: bool,
                 exemptions_applied: int = 0) -> str:
    """Format findings as human-readable text. Returns the full output string."""
    lines = []

    for f in findings:
        sev = f.get('severity')
        rule = f.get('rule_id', '?')
        title = f.get('title', '(no title)')
        fpath = f.get('file', '?')
        lineno = f.get('line', 0)
        context = f.get('context', '')
        why = f.get('why', '')
        fix = f.get('fix', '')

        lines.append(f"\n[{sev}] {rule}: {title}")
        lines.append(f"  File: {fpath}:{lineno}")
        if context.strip():
            lines.append(f"  Source:")
            lines.append(context)
        if why:
            lines.append(f"  Why: {why}")
        if fix:
            lines.append(f"  Fix: {fix}")

    # Summary
    fail_count = sum(1 for f in findings if f.get('severity') == 'FAIL')
    warn_count = sum(1 for f in findings if f.get('severity') == 'WARN')

    if strict:
        effective_fail = fail_count + warn_count
        result_str = "FAIL" if effective_fail > 0 else "PASS"
        count_str = f"{effective_fail} finding(s) (strict mode: WARNs treated as FAILs)"
    else:
        if fail_count > 0:
            result_str = "FAIL"
        elif warn_count > 0:
            result_str = "WARN"
        else:
            result_str = "PASS"
        count_str = f"{fail_count} FAIL, {warn_count} WARN"

    lines.append(f"\nLint result: {result_str}")
    lines.append(f"  {count_str} across {files_scanned} files scanned.")
    if exemptions_applied > 0:
        lines.append(f"  {exemptions_applied} finding(s) suppressed by lint_config.yaml exemptions.")
    if findings:
        lines.append("Run with --json for machine-readable output.")

    return '\n'.join(lines)


def format_json(findings: list[dict], files_scanned: int, strict: bool,
                exemptions_applied: int = 0) -> str:
    """Format findings as JSON."""
    fail_count = sum(1 for f in findings if f.get('severity') == 'FAIL')
    warn_count = sum(1 for f in findings if f.get('severity') == 'WARN')

    if strict:
        result_str = "FAIL" if (fail_count + warn_count) > 0 else "PASS"
    else:
        if fail_count > 0:
            result_str = "FAIL"
        elif warn_count > 0:
            result_str = "WARN"
        else:
            result_str = "PASS"

    output = {
        "result": result_str,
        "files_scanned": files_scanned,
        "fail_count": fail_count,
        "warn_count": warn_count,
        "exemptions_applied": exemptions_applied,
        "findings": findings,
    }
    return json.dumps(output, indent=2)


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main():
    parser = argparse.ArgumentParser(
        description="Static structural linter for level99/Hubitat-VeSync driver pack.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        '--paths', nargs='+', type=Path,
        help="Files or directories to lint. Default: Drivers/ and tests/ subdirectories.",
    )
    parser.add_argument(
        '--strict', action='store_true',
        help="Treat WARN as FAIL (used in CI).",
    )
    parser.add_argument(
        '--json', action='store_true',
        help="Machine-readable JSON output.",
    )
    parser.add_argument(
        '--config', type=Path,
        help="Path to lint_config.yaml (default: tests/lint_config.yaml next to this script). "
             "A gitignored <stem>.local.yaml beside it is merged if present.",
    )
    args = parser.parse_args()

    # Locate repo root (parent of tests/). Resolved, because collect_files() resolves every
    # scanned path: on Windows a mapped drive (Z:\...) resolves to its UNC target
    # (\\server\share\...), and an unresolved root would then not contain the resolved files,
    # so every `path.relative_to(repo_root)` in the rules would raise ValueError.
    script_dir = Path(__file__).resolve().parent
    repo_root = script_dir.parent

    # Add tests/ to sys.path so lint_rules imports work
    if str(script_dir) not in sys.path:
        sys.path.insert(0, str(script_dir))

    # Load config
    config_path = args.config or (script_dir / 'lint_config.yaml')
    config = load_config(config_path)

    # Determine scan paths
    if args.paths:
        scan_paths = [p if p.is_absolute() else (repo_root / p) for p in args.paths]
    else:
        scan_paths = [
            repo_root / 'Drivers',
            repo_root / 'levoitManifest.json',
            repo_root / 'README.md',
            repo_root / 'CLAUDE.md',
            repo_root / 'CHANGELOG.md',
            repo_root / 'TODO.md',
            repo_root / '.claude',
            repo_root / '.gemini',
        ]
        # Add tests/ dir itself (for lint hygiene checks on test files)
        tests_dir = repo_root / 'tests'
        if tests_dir.exists():
            scan_paths.append(tests_dir)

    # Load rule modules
    per_file_rules = _collect_per_file_rules()
    repo_level_rules = _collect_repo_level_rules()

    # Build exemption set from config (validates on load; exits if malformed)
    exemption_set = _build_exemption_set(config)

    # Collect files
    files = collect_files([p for p in scan_paths if p.exists()], repo_root)
    files_scanned = len(files)

    all_findings = []

    # Per-file rules
    for path in files:
        findings = lint_file(path, per_file_rules, config, repo_root)
        all_findings.extend(findings)

    # Repo-level rules (manifest, doc sync)
    for rule_fn in repo_level_rules:
        try:
            findings = rule_fn(repo_root=repo_root, config=config)
            all_findings.extend(findings)
        except Exception as e:
            all_findings.append({
                "severity": "WARN",
                "rule_id": "LINT_RULE_ERROR",
                "title": f"Repo-level rule {rule_fn.__name__} crashed: {e}",
                "file": "(repo-level)",
                "line": 0,
                "context": "",
                "why": "Bug in the lint rule itself — please report.",
                "fix": "Check the lint rule implementation.",
            })

    # Apply per-rule exemptions from lint_config.yaml
    all_findings, exemptions_applied, unused_exemptions = _apply_exemptions(
        all_findings, exemption_set, repo_root
    )

    # Warn about exemptions that matched no findings (stale or mistyped rule_id/file)
    for (rule_id, file_) in sorted(unused_exemptions):
        print(
            f"[WARN] Unused exemption in lint_config.yaml: rule_id={rule_id!r} file={file_!r} "
            f"matched no findings. Check for typo or stale entry.",
            file=sys.stderr,
        )
        # Add a WARN finding so it shows in --json output too
        all_findings.append({
            "severity": "WARN",
            "rule_id": "LINT_UNUSED_EXEMPTION",
            "title": f"Unused exemption: {rule_id!r} on {file_!r}",
            "file": "(lint-config)",
            "line": 0,
            "context": "",
            "why": "An exemption in lint_config.yaml matched no findings. Either the rule_id "
                   "is misspelled, the file path is wrong, or the exemption is stale (the "
                   "underlying issue was fixed and the exemption no longer needed).",
            "fix": f"Remove or correct the exemption for rule_id={rule_id!r} file={file_!r} "
                   "in tests/lint_config.yaml.",
        })

    # Final hard-check: every finding (including LINT_UNUSED_EXEMPTION appended above)
    # MUST have severity in ('FAIL', 'WARN').  This is the genuine choke-point — placed
    # after all post-exemption appends so it covers harness-internal findings too.
    _assert_all_severities_valid(all_findings)

    # Sort findings: FAILs first, then WARNs; within each, by file+line
    all_findings.sort(key=lambda f: (
        0 if f.get('severity') == 'FAIL' else 1,
        f.get('file', ''),
        f.get('line', 0),
    ))

    # Output
    if args.json:
        print(format_json(all_findings, files_scanned, args.strict, exemptions_applied))
    else:
        print(format_human(all_findings, files_scanned, args.strict, exemptions_applied))

    # Exit code
    fail_count = sum(1 for f in all_findings if f.get('severity') == 'FAIL')
    warn_count = sum(1 for f in all_findings if f.get('severity') == 'WARN')

    if args.strict:
        sys.exit(1 if (fail_count + warn_count) > 0 else 0)
    else:
        if fail_count > 0:
            sys.exit(1)
        elif warn_count > 0:
            sys.exit(2)
        else:
            sys.exit(0)


if __name__ == '__main__':
    main()
