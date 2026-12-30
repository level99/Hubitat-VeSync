#!/usr/bin/env python3
# /// script
# requires-python = ">=3.12"
# dependencies = ["pytest", "pyyaml"]
# ///
"""
lint_test.py — pytest tests for each lint rule.

Tests use in-memory Groovy snippets to verify rules fire on known-bad code
and stay silent on known-good code. No real driver files are modified.

Run:
    uv run --python 3.12 tests/lint_test.py -v
    # or from repo root:
    uv run --python 3.12 -m pytest tests/lint_test.py -v
"""

import json
import os
import subprocess
import sys
import tempfile
import textwrap
from pathlib import Path

import pytest

# Add tests/ directory to path so lint_rules imports work
TESTS_DIR = Path(__file__).parent
REPO_ROOT = TESTS_DIR.parent
if str(TESTS_DIR) not in sys.path:
    sys.path.insert(0, str(TESTS_DIR))


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def make_fake_path(name: str) -> Path:
    """Return a fake path under Drivers/Levoit/ for rel_base calculations."""
    if not name.endswith('.groovy') and not name.endswith('.md') and not name.endswith('.json') and not name.endswith('.py'):
        name = name + '.groovy'
    return REPO_ROOT / "Drivers" / "Levoit" / name


def run_rule(rule_fn, src: str, fname: str = "TestDriver.groovy", config: dict = None):
    """
    Invoke a single per-file rule function against the given source string.
    Returns the list of findings.
    """
    from lint_rules.groovy_lite import clean_source
    config = config or {}
    path = make_fake_path(fname)
    raw_lines = src.splitlines()
    _, cleaned_lines = clean_source(src)
    return rule_fn(
        path=path,
        raw_lines=raw_lines,
        cleaned_lines=cleaned_lines,
        raw_text=src,
        config=config,
        rel_base=REPO_ROOT,
    )


def severities(findings):
    return [f['severity'] for f in findings]


def rule_ids(findings):
    return [f['rule_id'] for f in findings]


# ---------------------------------------------------------------------------
# Import all rules at module level (avoids class-binding pitfalls)
# ---------------------------------------------------------------------------

from lint_rules.bp16_watchdog_call_site import check_rule25_bp16_watchdog_call_site
from lint_rules.groovy_javadoc_terminator import check_rule26_javadoc_terminator
from lint_rules.bp18_null_guard import check_rule27_bp18_null_guard
from lint_rules.captureDiagnostics_presence import check_rule28_capturediagnostics_presence
from lint_rules.bp30_single_threaded import check_rule48_single_threaded
from lint_rules.result_map_guard import check_rule51_result_map_guard
from lint_rules.private_scheduled_handler import check_rule52_private_scheduled_handler
from lint_rules.power_write_reporter import check_rule53_power_write_reporter
from lint_rules.switch_toggle_sync import check_rule54_switch_toggle_sync
from lint_rules.bare_bool_flag_eq import check_rule55_bare_bool_flag_eq
from lint_rules.temperature_scale_emit import check_rule56_temperature_scale_emit
from lint_rules.sandbox_forbidden_calls import check_rule57_sandbox_forbidden_calls
from lint_rules.sandbox_metaclass import check_rule66_sandbox_metaclass
from lint_rules.library_no_top_block_comment import check_rule29_library_no_top_block_comment
from lint_rules.direct_log_calls import check_rule30_direct_log_in_driver
from lint_rules.bp24_state_switch_dead_branch import check_rule31_state_switch_dead_branch
from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
from lint_rules.bug_patterns import (
    check_bp1_missing_2arg_update,
    check_bp2_hardcoded_purifier_method,
    check_bp3_envelope_peel,
    check_bp4_setlevel_field_names,
    check_bp5_manual_via_setPurifierMode,
    check_bp7_currentvalue_race,
    check_bp9_driver_name_frozen,
    check_bp10_smartthings_icons,
    check_bp11_documentation_link,
    check_bp12_pref_seed,
)
from lint_rules.logging_discipline import (
    check_rule13_direct_log_in_parent,
    check_rule14_bare_settings_ref,
    check_rule15_auto_disable_wiring,
)
from lint_rules.sandbox_safety import check_rule17_sandbox_forbidden
from lint_rules.pii_scan import check_rule16_pii_scan
from lint_rules.reentrance import check_rule20_reentrance_guards
from lint_rules.whitelist_parity import (
    _extract_regex_prefix_cases,
    _all_regex_cases_are_prefix_anchored,
)


# ---------------------------------------------------------------------------
# BP1 — Missing 2-arg update
# ---------------------------------------------------------------------------

class TestBP1Missing2ArgUpdate:
    GOOD = textwrap.dedent("""\
        def update() { refresh() }
        def update(status) { applyStatus(status) }
        def update(status, nightLight) { applyStatus(status); return true }
    """)

    BAD_NO_2ARG = textwrap.dedent("""\
        def update() { refresh() }
        def update(status) { applyStatus(status) }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp1_missing_2arg_update, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_missing_2arg_fails(self):
        findings = run_rule(check_bp1_missing_2arg_update, self.BAD_NO_2ARG, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP1_missing_2arg_update' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings)

    def test_not_checked_for_parent(self):
        # Parent driver is not in POLLED_CHILD_DRIVERS — not checked
        findings = run_rule(check_bp1_missing_2arg_update, self.BAD_NO_2ARG, "VeSyncIntegration")
        assert findings == []


# ---------------------------------------------------------------------------
# BP2 — Hardcoded getPurifierStatus in parent
# ---------------------------------------------------------------------------

class TestBP2HardcodedPurifierMethod:
    # v2.3+: BP2 is now a positive assertion — updateDevices() MUST call deviceMethodFor().
    # Pre-v2.3 GOOD snippet used typeName.contains(); that pattern is now the BAD case.
    GOOD = textwrap.dedent("""\
        def updateDevices() {
            String method = deviceMethodFor(dev)
            sendBypassRequest(dev, ["method": method, "data": {}])
        }
    """)

    # Missing deviceMethodFor() — inline hardcoded method (old pattern, regression risk)
    BAD_HARDCODED = textwrap.dedent("""\
        def updateDevices() {
            sendBypassRequest(dev, ["method": "getPurifierStatus", "data": {}])
        }
    """)

    # Missing deviceMethodFor() — old typeName.contains() pattern (also bad: re-inlines routing)
    BAD_TYPENAME_CONTAINS = textwrap.dedent("""\
        def updateDevices() {
            String method = typeName.contains("Humidifier") ? "getHumidifierStatus" : "getPurifierStatus"
            sendBypassRequest(dev, ["method": method, "data": {}])
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp2_hardcoded_purifier_method, self.GOOD, "VeSyncIntegration")
        assert findings == []

    def test_bad_hardcoded_fails(self):
        findings = run_rule(check_bp2_hardcoded_purifier_method, self.BAD_HARDCODED, "VeSyncIntegration")
        assert any(f['rule_id'] == 'BP2_missing_deviceMethodFor_call' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP2_missing_deviceMethodFor_call')

    def test_bad_typename_contains_fails(self):
        # The old "correct" pattern is now also a violation — it re-inlines routing
        findings = run_rule(check_bp2_hardcoded_purifier_method, self.BAD_TYPENAME_CONTAINS, "VeSyncIntegration")
        assert any(f['rule_id'] == 'BP2_missing_deviceMethodFor_call' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP2_missing_deviceMethodFor_call')

    def test_not_checked_for_children(self):
        findings = run_rule(check_bp2_hardcoded_purifier_method, self.BAD_HARDCODED, "LevoitVital200S")
        assert findings == []


# ---------------------------------------------------------------------------
# BP3 — Envelope peel
# ---------------------------------------------------------------------------

class TestBP3EnvelopePeel:
    # must-not-catch: inline while-loop shape (status quo on most v2.8 drivers).
    GOOD_INLINE = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status?.result ?: [:]
            int peelGuard = 0
            while (r instanceof Map && r.containsKey('code') && r.containsKey('result')
                   && r.result instanceof Map && peelGuard < 4) {
                r = r.result
                peelGuard++
            }
            if (settings?.debugOutput) log.debug "applyStatus raw r (after peel=${peelGuard}) keys=${r?.keySet()}, values=${r}"
        }
    """)

    # must-not-catch: helper-call shape (Task #140 Phase 2+ migration).
    # Equivalent contract via peelEnvelope() from LevoitChildBaseLib.
    GOOD_HELPER = textwrap.dedent("""\
        def applyStatus(status) {
            def r = peelEnvelope(status)
            if (settings?.debugOutput) log.debug "applyStatus raw r keys=${r?.keySet()}, values=${r}"
        }
    """)

    # must-not-catch: lib-inheritance shape (Task #142 Phase 2b+ centerpiece migration).
    # The driver has no applyStatus body locally — it inherits one from the lib.
    # The lib's body must contain a complete applyStatus method with either the
    # inline peel or the peelEnvelope() call inside.
    #
    # No production driver currently inherits applyStatus via lib (V2-line drivers
    # all define their own; Core line uses update() not applyStatus). The rule
    # supports this for future lib-extraction phases. The fixture below stages
    # a synthetic lib on disk to exercise the resolution path.
    GOOD_LIB_INHERITANCE = textwrap.dedent("""\
        #include level99.LevoitSyntheticTestLib

        // Driver inherits applyStatus + envelope-peel from the synthetic lib
        // staged at Drivers/Levoit/LevoitSyntheticTestLibLib.groovy.
    """)

    # Synthetic lib content that the lib-inheritance test stages on disk.
    SYNTHETIC_LIB_NAME = "LevoitSyntheticTestLib"
    SYNTHETIC_LIB_CONTENT = textwrap.dedent("""\
        // Synthetic lib file used by test_good_lib_inheritance_passes.
        // Provides applyStatus with peelEnvelope() helper call so the BP3 rule
        // finds the contract satisfied via #include lookup.
        def applyStatus(status) {
            def r = peelEnvelope(status)
            if (settings?.debugOutput) log.debug "applyStatus raw r keys=${r?.keySet()}"
        }
    """)

    # must-catch: neither inline loop NOR helper call — bug class still flagged.
    BAD = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status?.result ?: [:]
            // no peel loop, no helper call
            def mode = r.workMode
        }
    """)

    # Backward-compat alias so any out-of-class reference to GOOD keeps working.
    GOOD = GOOD_INLINE

    def test_good_inline_passes(self):
        # Direction B (inline shape): rule accepts inline while-loop pattern.
        findings = run_rule(check_bp3_envelope_peel, self.GOOD_INLINE, "LevoitVital200S")
        assert findings == []

    def test_good_helper_passes(self):
        # Direction B (helper shape): rule accepts peelEnvelope() helper call.
        findings = run_rule(check_bp3_envelope_peel, self.GOOD_HELPER, "LevoitVital200S")
        assert findings == []

    def test_good_lib_inheritance_passes(self, tmp_path):
        # Direction B (lib-inheritance shape, Task #142 Phase 2b-pre): rule accepts
        # a driver that inherits applyStatus + envelope peel from an #include'd lib.
        # Resolves via tests/lint_rules/_helpers.py:included_lib_texts which reads
        # the lib file sibling-of-driver from disk. We stage a synthetic lib in
        # Drivers/Levoit/ for the duration of this test (real path required; the
        # _helpers.py:_lib_text_cache caches by Path, and the test uses a unique
        # synthetic lib name to avoid collisions with real libs).
        lib_path = REPO_ROOT / "Drivers" / "Levoit" / f"{self.SYNTHETIC_LIB_NAME}Lib.groovy"
        lib_path.write_text(self.SYNTHETIC_LIB_CONTENT, encoding='utf-8')
        try:
            findings = run_rule(check_bp3_envelope_peel, self.GOOD_LIB_INHERITANCE, "LevoitVital200S")
            assert findings == []
        finally:
            try:
                lib_path.unlink()
            except FileNotFoundError:
                pass
            # Evict the per-path cache entry so subsequent tests don't see stale data.
            from lint_rules._helpers import _lib_text_cache
            _lib_text_cache.pop(lib_path, None)

    def test_bad_fails(self):
        # Direction A: rule still catches the bug class when neither shape present.
        findings = run_rule(check_bp3_envelope_peel, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP3_missing_envelope_peel' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP3_missing_envelope_peel')

    def test_not_checked_for_core_drivers(self):
        # Core drivers don't use V2 envelope — not checked
        findings = run_rule(check_bp3_envelope_peel, self.BAD, "LevoitCore400S")
        assert findings == []


# ---------------------------------------------------------------------------
# BP4 — setLevel field names
# ---------------------------------------------------------------------------

class TestBP4SetLevelFieldNames:
    GOOD = textwrap.dedent("""\
        def setSpeedLevel(Integer level) {
            hubBypass("setLevel", [levelIdx: 0, levelType: "wind", manualSpeedLevel: level], "setLevel")
        }
    """)

    BAD_SWITCHIDX = textwrap.dedent("""\
        def setSpeedLevel(Integer level) {
            hubBypass("setLevel", [switchIdx: 0, levelType: "wind", manualSpeedLevel: level], "setLevel")
        }
    """)

    BAD_TYPE = textwrap.dedent("""\
        def setSpeedLevel(Integer level) {
            hubBypass("setLevel", [levelIdx: 0, type: "wind", manualSpeedLevel: level], "setLevel")
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp4_setlevel_field_names, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_switchidx_fails(self):
        findings = run_rule(check_bp4_setlevel_field_names, self.BAD_SWITCHIDX, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP4_switchIdx_in_setLevel' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP4_switchIdx_in_setLevel')

    def test_bad_type_instead_of_leveltype_fails(self):
        findings = run_rule(check_bp4_setlevel_field_names, self.BAD_TYPE, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP4_type_instead_of_levelType' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP4_type_instead_of_levelType')

    def test_not_checked_for_core_drivers(self):
        findings = run_rule(check_bp4_setlevel_field_names, self.BAD_SWITCHIDX, "LevoitCore400S")
        assert findings == []


# ---------------------------------------------------------------------------
# BP5 — Manual mode via setPurifierMode
# ---------------------------------------------------------------------------

class TestBP5ManualViaPurifierMode:
    GOOD = textwrap.dedent("""\
        def setMode(mode) {
            if (mode == "manual") {
                setSpeedLevel(mapSpeedToInteger(state.speed ?: "low"))
            } else {
                hubBypass("setPurifierMode", [workMode: mode], "setPurifierMode")
            }
        }
    """)

    BAD = textwrap.dedent("""\
        def setMode(mode) {
            hubBypass("setPurifierMode", [workMode: "manual"], "setPurifierMode")
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp5_manual_via_setPurifierMode, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_fails(self):
        findings = run_rule(check_bp5_manual_via_setPurifierMode, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP5_manual_via_setPurifierMode' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP5_manual_via_setPurifierMode')

    def test_not_checked_for_core_drivers(self):
        findings = run_rule(check_bp5_manual_via_setPurifierMode, self.BAD, "LevoitCore400S")
        assert findings == []

    def test_not_checked_for_everestair(self):
        # EverestAir correctly uses setPurifierMode("manual") — BP5 is V201S-specific
        findings = run_rule(check_bp5_manual_via_setPurifierMode, self.BAD, "LevoitEverestAir")
        assert findings == [], (
            "BP5 must not fire on EverestAir: it uses setPurifierMode for manual mode correctly"
        )

    def test_not_checked_for_sproutair(self):
        # SproutAir same as EverestAir — V2-air class, setPurifierMode("manual") is correct
        findings = run_rule(check_bp5_manual_via_setPurifierMode, self.BAD, "LevoitSproutAir")
        assert findings == [], (
            "BP5 must not fire on SproutAir: it uses setPurifierMode for manual mode correctly"
        )


# ---------------------------------------------------------------------------
# BP7 — currentValue race
# ---------------------------------------------------------------------------

class TestBP7CurrentValueRace:
    GOOD = textwrap.dedent("""\
        def applyStatus(status) {
            String aq = "good"
            device.sendEvent(name: "airQuality", value: aq)
            def html = "<br>Air Quality: ${aq}"
        }
    """)

    BAD = textwrap.dedent("""\
        def applyStatus(status) {
            device.sendEvent(name: "airQuality", value: "good")
            def html = "<br>Air Quality: ${device.currentValue('airQuality')}"
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp7_currentvalue_race, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_warns(self):
        findings = run_rule(check_bp7_currentvalue_race, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP7_currentvalue_race' for f in findings)
        assert all(f['severity'] == 'WARN'
                   for f in findings if f['rule_id'] == 'BP7_currentvalue_race')


# ---------------------------------------------------------------------------
# BP9 — Driver name frozen
# ---------------------------------------------------------------------------

class TestBP9DriverNameFrozen:
    GOOD = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson") {}
        }
    """)

    BAD = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Vital 200S Air Purifier (NEW)", namespace: "NiklasGustafsson") {}
        }
    """)

    CONFIG = {"frozen_driver_names": {"LevoitVital200S.groovy": "Levoit Vital 200S Air Purifier"}}

    def test_good_passes(self):
        findings = run_rule(check_bp9_driver_name_frozen, self.GOOD, "LevoitVital200S", self.CONFIG)
        assert findings == []

    def test_bad_fails(self):
        findings = run_rule(check_bp9_driver_name_frozen, self.BAD, "LevoitVital200S", self.CONFIG)
        assert any(f['rule_id'] == 'BP9_driver_name_changed' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP9_driver_name_changed')

    def test_unknown_file_skipped(self):
        # File not in frozen list — skipped
        findings = run_rule(check_bp9_driver_name_frozen, self.BAD, "SomeNewDriver", self.CONFIG)
        assert findings == []


# ---------------------------------------------------------------------------
# BP10 — SmartThings icons
# ---------------------------------------------------------------------------

class TestBP10SmartThingsIcons:
    GOOD = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Core200S Air Purifier", namespace: "NiklasGustafsson") {}
        }
    """)

    BAD_ICON_URL = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Core200S Air Purifier",
                iconUrl: "https://s3.amazonaws.com/smartapp-icons/Convenience/Cat-Convenience.png") {}
        }
    """)

    BAD_MY_APPS = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Core200S Air Purifier", category: "My Apps") {}
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp10_smartthings_icons, self.GOOD, "LevoitCore200S")
        assert findings == []

    def test_icon_url_fails(self):
        findings = run_rule(check_bp10_smartthings_icons, self.BAD_ICON_URL, "LevoitCore200S")
        assert any(f['rule_id'] == 'BP10_smartthings_icon' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP10_smartthings_icon')

    def test_my_apps_category_fails(self):
        findings = run_rule(check_bp10_smartthings_icons, self.BAD_MY_APPS, "LevoitCore200S")
        assert any(f['rule_id'] == 'BP10_smartthings_icon' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP10_smartthings_icon')


# ---------------------------------------------------------------------------
# BP11 — documentationLink
# ---------------------------------------------------------------------------

class TestBP11DocumentationLink:
    GOOD = textwrap.dedent("""\
        definition(documentationLink: "https://github.com/level99/Hubitat-VeSync") {}
    """)

    BAD = textwrap.dedent("""\
        definition(documentationLink: "https://github.com/dcmeglio/hubitat-bond") {}
    """)

    def test_good_passes(self):
        findings = run_rule(check_bp11_documentation_link, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_fails(self):
        findings = run_rule(check_bp11_documentation_link, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP11_wrong_documentation_link' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP11_wrong_documentation_link')


# ---------------------------------------------------------------------------
# BP12 — Pref seed
# ---------------------------------------------------------------------------

class TestBP12PrefSeed:
    # must-not-catch: inline state.prefsSeeded gate (status quo on most v2.8 drivers).
    GOOD_INLINE = textwrap.dedent("""\
        def applyStatus(status) {
            if (!state.prefsSeeded) {
                if (settings?.descriptionTextEnable == null) {
                    device.updateSetting("descriptionTextEnable", [type:"bool", value:true])
                }
                state.prefsSeeded = true
            }
        }
    """)

    # must-not-catch: helper-call shape (Task #140 Phase 2+ migration).
    # Equivalent contract via seedPrefs() from LevoitChildBaseLib.
    GOOD_HELPER = textwrap.dedent("""\
        def applyStatus(status) {
            seedPrefs()
            def r = peelEnvelope(status)
        }
    """)

    # must-not-catch: lib-inheritance shape (Task #142 Phase 2b+ centerpiece migration).
    # The driver has no pref-seed pattern locally — it inherits a method (e.g.
    # update(status, nightLight)) from an #include'd lib whose body has the pattern.
    # Resolves to the real LevoitChildBaseLib.groovy on disk via _helpers.py:
    # included_lib_texts (the lib contains both the inline-gate and helper-call shapes).
    #
    # Fixture is intentionally bare — no comment or code containing the inline
    # token "state.prefsSeeded" or helper-call token "seedPrefs(" — otherwise the
    # rule's regex would match the fixture text itself and the test would pass for
    # the wrong reason (defeating the non-vacuity proof that the lib lookup matters).
    GOOD_LIB_INHERITANCE = textwrap.dedent("""\
        #include level99.LevoitChildBase

        // Driver inherits pref-seed via a method defined in the lib body.
    """)

    # must-catch: neither inline gate NOR helper call — bug class still flagged.
    BAD = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status?.result ?: [:]
        }
    """)

    # Backward-compat alias so any out-of-class reference to GOOD keeps working.
    GOOD = GOOD_INLINE

    def test_good_inline_passes(self):
        # Direction B (inline shape): rule accepts state.prefsSeeded gate.
        findings = run_rule(check_bp12_pref_seed, self.GOOD_INLINE, "LevoitVital200S")
        assert findings == []

    def test_good_helper_passes(self):
        # Direction B (helper shape): rule accepts seedPrefs() helper call.
        findings = run_rule(check_bp12_pref_seed, self.GOOD_HELPER, "LevoitVital200S")
        assert findings == []

    def test_good_lib_inheritance_passes(self):
        # Direction B (lib-inheritance shape, Task #142 Phase 2b-pre): rule accepts
        # a driver that inherits the pref-seed pattern from an #include'd lib.
        # Resolves via tests/lint_rules/_helpers.py:included_lib_texts which reads
        # the real LevoitChildBaseLib.groovy from disk.
        findings = run_rule(check_bp12_pref_seed, self.GOOD_LIB_INHERITANCE, "LevoitVital200S")
        assert findings == []

    def test_bad_fails(self):
        # Direction A: rule still catches the bug class when neither shape present.
        findings = run_rule(check_bp12_pref_seed, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP12_missing_pref_seed' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'BP12_missing_pref_seed')


# ---------------------------------------------------------------------------
# Rule 13 — Direct log.X in parent
# ---------------------------------------------------------------------------

class TestRule13DirectLogInParent:
    GOOD = textwrap.dedent("""\
        def logInfo(msg)  { if (settings?.descriptionTextEnable) log.info sanitize(msg) }
        def logDebug(msg) { if (settings?.debugOutput) log.debug sanitize(msg) }
        def logError(msg) { log.error sanitize(msg) }

        def someMethod() {
            logInfo "Hello"
            logDebug "Debug"
        }
    """)

    BAD = textwrap.dedent("""\
        def logInfo(msg) { if (settings?.descriptionTextEnable) log.info sanitize(msg) }

        def someMethod() {
            log.info "This leaks credentials"
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_rule13_direct_log_in_parent, self.GOOD, "VeSyncIntegration")
        assert findings == []

    def test_bad_fails(self):
        findings = run_rule(check_rule13_direct_log_in_parent, self.BAD, "VeSyncIntegration")
        assert any(f['rule_id'] == 'RULE13_direct_log_in_parent' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE13_direct_log_in_parent')

    def test_not_checked_for_children(self):
        # Children don't hold credentials; rule only applies to parent
        findings = run_rule(check_rule13_direct_log_in_parent, self.BAD, "LevoitVital200S")
        assert findings == []


# ---------------------------------------------------------------------------
# Rule 14 — Bare settings reference
# ---------------------------------------------------------------------------

class TestRule14BareSettingsRef:
    GOOD = textwrap.dedent("""\
        private logDebug(msg) { if (settings?.debugOutput) log.debug msg }
    """)

    BAD = textwrap.dedent("""\
        def someMethod() {
            if (debugOutput) log.debug "something"
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_rule14_bare_settings_ref, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_fails(self):
        findings = run_rule(check_rule14_bare_settings_ref, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE14_bare_settings_ref' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE14_bare_settings_ref')


# ---------------------------------------------------------------------------
# Rule 15 — Auto-disable wiring
# ---------------------------------------------------------------------------

class TestRule15AutoDisableWiring:
    GOOD = textwrap.dedent("""\
        def updated() {
            if (settings?.debugOutput) runIn(1800, "logDebugOff")
        }
        void logDebugOff() {
            if (settings?.debugOutput) device.updateSetting("debugOutput", [type:"bool", value:false])
        }
    """)

    BAD_NO_RUNIN = textwrap.dedent("""\
        def updated() {
            // forgot auto-disable
        }
        void logDebugOff() {
            device.updateSetting("debugOutput", [type:"bool", value:false])
        }
    """)

    BAD_NO_METHOD = textwrap.dedent("""\
        def updated() {
            if (settings?.debugOutput) runIn(1800, "logDebugOff")
        }
        // forgot logDebugOff method
    """)

    def test_good_passes(self):
        findings = run_rule(check_rule15_auto_disable_wiring, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_no_runin_fails(self):
        findings = run_rule(check_rule15_auto_disable_wiring, self.BAD_NO_RUNIN, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE15_missing_runin_1800' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE15_missing_runin_1800')

    def test_bad_no_method_fails(self):
        findings = run_rule(check_rule15_auto_disable_wiring, self.BAD_NO_METHOD, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE15_missing_logdebugoff_method' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE15_missing_logdebugoff_method')

    # --- Library-include-aware cases (Phase 1 migration) ---

    # Driver that delegates logDebugOff to LevoitChildBase: has #include + runIn(1800)
    # but no local void logDebugOff() definition.  Rule must resolve the lib and pass.
    MIGRATED_VIA_LIB = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase
        def updated() {
            if (settings?.debugOutput) runIn(1800, "logDebugOff")
        }
        // logDebugOff provided by LevoitChildBase library -- no local definition
    """)

    # Driver that claims to use a lib but the lib doesn't exist (unknown include).
    # The method is also absent from the driver source.  Rule must still FAIL.
    UNKNOWN_LIB_NO_METHOD = textwrap.dedent("""\
        #include level99.SomeNonExistentLib
        def updated() {
            if (settings?.debugOutput) runIn(1800, "logDebugOff")
        }
        // logDebugOff not present anywhere
    """)

    def test_lib_include_satisfies_logdebugoff_check(self):
        # LevoitChildBaseLib.groovy exists on disk and defines void logDebugOff().
        # A migrated driver referencing it via #include must pass RULE15.
        findings = run_rule(
            check_rule15_auto_disable_wiring, self.MIGRATED_VIA_LIB, "LevoitVital200S"
        )
        assert not any(f['rule_id'] == 'RULE15_missing_logdebugoff_method' for f in findings), \
            "RULE15 should not fire when logDebugOff() is provided by an #included library"

    def test_lib_include_does_not_satisfy_missing_runin(self):
        # The library provides logDebugOff() but cannot supply runIn(1800, ...) —
        # that call must appear in the driver's own updated().  Confirm still fails.
        src_no_runin = textwrap.dedent("""\
            #include level99.LevoitChildBase
            def updated() {
                // forgot runIn
            }
        """)
        findings = run_rule(
            check_rule15_auto_disable_wiring, src_no_runin, "LevoitVital200S"
        )
        assert any(f['rule_id'] == 'RULE15_missing_runin_1800' for f in findings), \
            "RULE15_missing_runin_1800 must still fire even when lib provides logDebugOff()"

    def test_unknown_lib_include_still_fails_when_method_absent(self):
        # An #include for an unknown/non-existent library is silently skipped.
        # If logDebugOff() is absent from both driver and lib, rule must FAIL.
        findings = run_rule(
            check_rule15_auto_disable_wiring, self.UNKNOWN_LIB_NO_METHOD, "LevoitVital200S"
        )
        assert any(f['rule_id'] == 'RULE15_missing_logdebugoff_method' for f in findings), \
            "Unknown #include must not mask a genuinely missing logDebugOff()"


# ---------------------------------------------------------------------------
# Rule 17 — Sandbox safety
# ---------------------------------------------------------------------------

class TestRule17SandboxSafety:
    GOOD = textwrap.dedent("""\
        import groovy.json.JsonSlurper
        import java.security.MessageDigest

        def someMethod() {
            def slurper = new JsonSlurper()
        }
    """)

    BAD_IMPORT = textwrap.dedent("""\
        import java.io.File
        import java.lang.Runtime
    """)

    BAD_EVAL = textwrap.dedent("""\
        def dangerousMethod() {
            Eval.me("println 'bad'")
        }
    """)

    BAD_CLASS_FOR_NAME = textwrap.dedent("""\
        def load(className) {
            return Class.forName(className).newInstance()
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_rule17_sandbox_forbidden, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_bad_import_fails(self):
        findings = run_rule(check_rule17_sandbox_forbidden, self.BAD_IMPORT, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE17_forbidden_import' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE17_forbidden_import')

    def test_eval_fails(self):
        findings = run_rule(check_rule17_sandbox_forbidden, self.BAD_EVAL, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE17_forbidden_reflection' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE17_forbidden_reflection')

    def test_class_for_name_fails(self):
        findings = run_rule(check_rule17_sandbox_forbidden, self.BAD_CLASS_FOR_NAME, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE17_forbidden_reflection' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE17_forbidden_reflection')


# ---------------------------------------------------------------------------
# Rule 16 — PII scan
# ---------------------------------------------------------------------------

class TestRule16PIIScan:
    GOOD = textwrap.dedent("""\
        // No PII here
        def someMethod() {
            logInfo "All clean"
        }
    """)

    BAD_IP = "def hubIp = '10.99.99.99'"
    BAD_EMAIL = "// Contact: test@example.invalid"
    BAD_MAC = "// Device: AA:BB:CC:DD:EE:FF"

    def test_good_passes(self):
        findings = run_rule(check_rule16_pii_scan, self.GOOD, "VeSyncIntegration")
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == []

    def test_bad_ip_fails(self):
        # PII scan uses REPO_ROOT-relative path check; use a plain filename
        findings = run_rule(check_rule16_pii_scan, self.BAD_IP, "README.md")
        assert any(f['rule_id'] == 'RULE16_lan_ip' for f in findings)

    def test_bad_email_fails(self):
        findings = run_rule(check_rule16_pii_scan, self.BAD_EMAIL, "CLAUDE.md")
        assert any(f['rule_id'] == 'RULE16_email' for f in findings)

    def test_bad_mac_fails(self):
        findings = run_rule(check_rule16_pii_scan, self.BAD_MAC, "SomeFile.groovy")
        assert any(f['rule_id'] == 'RULE16_mac_address' for f in findings)

    def test_placeholder_email_passes(self):
        findings = run_rule(check_rule16_pii_scan, "// Use your@email.com to log in", "README.md")
        email_findings = [f for f in findings if f['rule_id'] == 'RULE16_email']
        assert email_findings == []

    def test_allowed_email_passes(self):
        findings = run_rule(
            check_rule16_pii_scan,
            "noreply@anthropic.com is the co-author",
            "CLAUDE.md",
            config={"pii_allow_patterns": ["noreply@anthropic\\.com"]},
        )
        email_findings = [f for f in findings if f['rule_id'] == 'RULE16_email']
        assert email_findings == []


class TestRule16PrivateDomainOverlay:
    """
    RULE16_personal_domain enforcement through the gitignored local overlay.

    The public tests/lint_config.yaml must not name a private domain (doing so
    publishes it), so private entries live in a sibling lint_config.local.yaml
    that lint.load_config() merges in. These tests drive lint.main() end to end
    against a temp config + temp overlay, so they exercise the real load path
    and never depend on (or name) the maintainer's actual overlay contents.
    """

    # A domain that appears ONLY in the temp overlay, never in a public list.
    OVERLAY_ONLY_ENTRY = "*.overlay-only.invalid"
    HOST_LINE = "Point the client at hub.overlay-only.invalid for the test.\n"
    PUBLIC_CFG = "blocked_domains: []\n"

    def _run_lint(self, monkeypatch, capsys, tmp_path, public_cfg, overlay, file_text):
        """
        Build a throwaway repo in tmp_path (tests/lint.py copied verbatim, the
        config at its default location, an optional overlay beside it, one file
        to scan) and run main() with no --config, so the default config path and
        the overlay discovery are both the production code paths.
        """
        import importlib.util
        import shutil
        tests_dir = tmp_path / "tests"
        tests_dir.mkdir()
        shutil.copy(TESTS_DIR / "lint.py", tests_dir / "lint.py")
        (tests_dir / "lint_config.yaml").write_text(public_cfg, encoding="utf-8")
        if overlay is not None:
            (tests_dir / "lint_config.local.yaml").write_text(overlay, encoding="utf-8")
        target = tmp_path / "docs" / "notes.md"
        target.parent.mkdir()
        target.write_text(file_text, encoding="utf-8")

        spec = importlib.util.spec_from_file_location("lint_overlay_t", tests_dir / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        monkeypatch.setattr(lint_mod, '_collect_per_file_rules', lambda: [check_rule16_pii_scan])
        monkeypatch.setattr(lint_mod, '_collect_repo_level_rules', lambda: [])
        monkeypatch.setattr(sys, 'argv', ['lint.py', '--json', '--paths', str(target)])
        with pytest.raises(SystemExit) as exc:
            lint_mod.main()
        if isinstance(exc.value.code, str):
            # A message exit (an unusable overlay) aborts before any findings; let the caller see it.
            raise exc.value
        out = json.loads(capsys.readouterr().out)
        return [f for f in out["findings"] if f["rule_id"] == "RULE16_personal_domain"]

    def test_overlay_only_domain_is_flagged(self, monkeypatch, capsys, tmp_path):
        """must-catch: a domain listed only in the overlay is enforced."""
        overlay = f'blocked_domains:\n  - "{self.OVERLAY_ONLY_ENTRY}"\n'
        hits = self._run_lint(monkeypatch, capsys, tmp_path, self.PUBLIC_CFG, overlay,
                              self.HOST_LINE)
        assert len(hits) == 1, hits
        assert hits[0]["severity"] == "FAIL"

    def test_overlay_match_is_case_insensitive(self, monkeypatch, capsys, tmp_path):
        """must-catch: the config documents the match as case-insensitive."""
        overlay = f'blocked_domains:\n  - "{self.OVERLAY_ONLY_ENTRY}"\n'
        hits = self._run_lint(monkeypatch, capsys, tmp_path, self.PUBLIC_CFG, overlay,
                              self.HOST_LINE.upper())
        assert len(hits) == 1, hits

    def test_overlay_merges_with_public_list(self, monkeypatch, capsys, tmp_path):
        """must-catch: a public entry still fires when an overlay is also present."""
        public = 'blocked_domains:\n  - "*.public-entry.invalid"\n'
        overlay = f'blocked_domains:\n  - "{self.OVERLAY_ONLY_ENTRY}"\n'
        hits = self._run_lint(monkeypatch, capsys, tmp_path, public, overlay,
                              "see hub.public-entry.invalid\n")
        assert len(hits) == 1, hits

    def test_no_overlay_does_not_flag(self, monkeypatch, capsys, tmp_path):
        """must-not-catch: without the overlay the same file is clean for this rule."""
        hits = self._run_lint(monkeypatch, capsys, tmp_path, self.PUBLIC_CFG, None,
                              self.HOST_LINE)
        assert hits == []

    def test_placeholder_prose_not_flagged_by_public_config(self, monkeypatch, capsys, tmp_path):
        """must-not-catch: the public config's placeholder examples are not enforced."""
        public = (TESTS_DIR / "lint_config.yaml").read_text(encoding="utf-8")
        hits = self._run_lint(monkeypatch, capsys, tmp_path, public, None,
                              'Example entry: "*.example.internal" or host.example.internal\n')
        assert hits == []

    def test_overlay_cannot_add_other_keys(self, monkeypatch, capsys, tmp_path):
        """An overlay may only add blocked_domains; anything else is ignored."""
        import importlib.util
        spec = importlib.util.spec_from_file_location("lint_overlay_k", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        cfg = tmp_path / "lint_config.yaml"
        cfg.write_text("pii_allow_patterns: []\n", encoding="utf-8")
        (tmp_path / "lint_config.local.yaml").write_text(
            'pii_allow_patterns: [".*"]\nblocked_domains: ["*.x.invalid"]\n', encoding="utf-8")
        loaded = lint_mod.load_config(cfg)
        assert loaded["pii_allow_patterns"] == []
        assert loaded["blocked_domains"] == ["*.x.invalid"]
        assert "not overlay-mergeable" in capsys.readouterr().err

    @pytest.mark.parametrize("overlay_text, expect", [
        # Parse error: must not be swallowed (it would silently disable local enforcement).
        ('blocked_domains: ["*.x.invalid"\n', "cannot be read or parsed"),
        # Non-list values.
        ("blocked_domains: 5\n", "must be a list of non-empty strings"),
        ('blocked_domains: "*.x.invalid"\n', "must be a list of non-empty strings"),
        ("blocked_domains: [5]\n", "must be a list of non-empty strings"),
        ('blocked_domains: [""]\n', "must be a list of non-empty strings"),
        ("blocked_domains:\n", "must be a list of non-empty strings"),
        # Not a usable mapping.
        ("", "must be a non-empty YAML mapping"),
        ("- just\n- a list\n", "must be a non-empty YAML mapping"),
    ])
    def test_unusable_overlay_fails_loudly(self, monkeypatch, capsys, tmp_path, overlay_text, expect):
        """An overlay that exists but can't be used exits non-zero naming the file."""
        with pytest.raises(SystemExit) as exc:
            self._run_lint(monkeypatch, capsys, tmp_path, self.PUBLIC_CFG, overlay_text,
                           self.HOST_LINE)
        msg = str(exc.value.code)
        assert exc.value.code not in (0, None)
        assert "lint_config.local.yaml" in msg, msg
        assert expect in msg, msg

    @pytest.mark.parametrize("overlay_text", [
        "blocked_terms: 9999\n",
        'blocked_terms: "Zebra Lamp"\n',
        "blocked_terms: [9999]\n",
        'blocked_terms: ["  "]\n',
    ])
    def test_unusable_blocked_terms_fail_loudly(self, monkeypatch, capsys, tmp_path, overlay_text):
        """blocked_terms gets the same strict validation as blocked_domains."""
        with pytest.raises(SystemExit) as exc:
            self._run_lint(monkeypatch, capsys, tmp_path, self.PUBLIC_CFG, overlay_text,
                           self.HOST_LINE)
        msg = str(exc.value.code)
        assert "lint_config.local.yaml" in msg and "'blocked_terms' must be a list" in msg, msg

    @pytest.mark.parametrize("public, overlay", [
        ("blocked_domains: '*.x.invalid'\n", None),                       # bare string
        ("blocked_domains: '*.x.invalid'\n", 'blocked_domains: ["*.y.invalid"]\n'),  # + overlay
        ("blocked_domains: [5]\n", None),                                 # non-string entry
        ('blocked_domains: [""]\n', None),                                # empty string
    ])
    def test_malformed_public_domains_is_one_fail(self, tmp_path, public, overlay):
        """A malformed public blocked_domains is one FAIL naming the config file, and the
        per-file scan does not iterate it character by character."""
        import importlib.util
        from lint_rules.pii_scan import check_rule16_blocked_domains_shape
        tests_dir = tmp_path / "tests"
        tests_dir.mkdir()
        (tests_dir / "lint_config.yaml").write_text(public, encoding="utf-8")
        if overlay:
            (tests_dir / "lint_config.local.yaml").write_text(overlay, encoding="utf-8")
        spec = importlib.util.spec_from_file_location("lint_dom_shape", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        config = lint_mod.load_config(tests_dir / "lint_config.yaml")
        shape = check_rule16_blocked_domains_shape(repo_root=tmp_path, config=config)
        assert [(f["severity"], f["rule_id"], f["file"]) for f in shape] == [
            ("FAIL", "RULE16_bad_blocked_domains", "tests/lint_config.yaml")]
        per_file = run_rule(check_rule16_pii_scan, "a . x * - invalid y hub.x.invalid\n",
                            "README.md", config=config)
        assert [f for f in per_file if f["rule_id"] == "RULE16_personal_domain"] == []

    def test_well_formed_domains_pass_shape_check(self):
        from lint_rules.pii_scan import check_rule16_blocked_domains_shape
        for cfg in ({}, {"blocked_domains": []}, {"blocked_domains": ["*.x.invalid"]}):
            assert check_rule16_blocked_domains_shape(repo_root=REPO_ROOT, config=cfg) == []

    def test_public_blocked_domains_are_placeholders_only(self):
        """
        The committed list must never name a real domain: every entry must sit
        under a reserved / non-routable suffix (RFC 2606 / RFC 6761 / .internal).
        """
        import yaml
        cfg = yaml.safe_load((TESTS_DIR / "lint_config.yaml").read_text(encoding="utf-8")) or {}
        placeholder_suffixes = ('.invalid', '.example', '.test', '.localhost', '.local',
                                '.internal', '.example.com', '.example.org', '.example.net')
        offenders = [d for d in (cfg.get('blocked_domains') or [])
                     if not str(d).lower().endswith(placeholder_suffixes)]
        assert offenders == [], (
            f"tests/lint_config.yaml blocked_domains names non-placeholder domain(s) {offenders}; "
            "private domains belong in the gitignored tests/lint_config.local.yaml"
        )


class TestRule62BlockedTerms:
    """
    RULE62: terms from the gitignored overlay's blocked_terms are flagged in any
    committable file (tracked, or untracked and not ignored). Synthetic terms only;
    the real ones live in the local overlay.
    """

    def _repo(self, tmp_path, overlay, files):
        """A throwaway git repo with tests/lint_config.yaml (+ optional overlay) and files.
        Like the real repo, .gitignore lists the overlay, so `git add -A` leaves it out."""
        import subprocess
        (tmp_path / "tests").mkdir()
        (tmp_path / "tests" / "lint_config.yaml").write_text("blocked_terms: []\n", encoding="utf-8")
        if overlay is not None:
            (tmp_path / "tests" / "lint_config.local.yaml").write_text(overlay, encoding="utf-8")
        files = dict(files)
        files[".gitignore"] = files.get(".gitignore", "") + "tests/lint_config.local.yaml\n"
        for rel, text in files.items():
            p = tmp_path / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            if isinstance(text, bytes):
                p.write_bytes(text)
            else:
                p.write_text(text, encoding="utf-8")
        subprocess.run(["git", "init", "-q", str(tmp_path)], check=True)
        subprocess.run(["git", "-C", str(tmp_path), "add", "-A"], check=True)
        return tmp_path

    def _run(self, tmp_path, overlay, files):
        import importlib.util
        from lint_rules.blocked_terms import check_rule62_blocked_terms
        spec = importlib.util.spec_from_file_location("lint_terms_t", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        root = self._repo(tmp_path, overlay, files)
        config = lint_mod.load_config(root / "tests" / "lint_config.yaml")
        return check_rule62_blocked_terms(repo_root=root, config=config)

    OVERLAY = 'blocked_terms:\n  - "Zebra Lamp"\n  - "9999"\n'

    def test_overlay_term_in_doc_is_flagged(self, tmp_path):
        """must-catch: an overlay-only phrase in a tracked doc (outside lint's per-file scan set)."""
        hits = self._run(tmp_path, self.OVERLAY, {"docs/notes.md": "Seen on the Zebra Lamp purifier.\n"})
        assert [(h["rule_id"], h["file"], h["line"]) for h in hits] == [
            ("RULE62_blocked_term", "docs/notes.md", 1)]
        assert "Zebra" not in hits[0]["title"]

    def test_mixed_case_and_wrapped_phrase_flagged(self, tmp_path):
        """must-catch: case-insensitive, and whitespace between words may vary."""
        hits = self._run(tmp_path, self.OVERLAY, {"README.md": "zEBRA   lamp test\n"})
        assert len(hits) == 1

    def test_numeric_id_flagged_as_whole_word(self, tmp_path):
        """must-catch: a numeric id standing alone (e.g. after 'device' or '#')."""
        hits = self._run(tmp_path, self.OVERLAY, {".github/x.yml": "# seen on id 9999 and #9999\n"})
        assert len(hits) == 1

    def test_no_overlay_is_noop(self, tmp_path):
        """must-not-catch: without the overlay (a contributor clone, CI) nothing is emitted,
        not even the no-terms WARN."""
        assert self._run(tmp_path, None, {"docs/notes.md": "Zebra Lamp 9999\n"}) == []

    @pytest.mark.parametrize("text", [
        "build 99991 and v9999 and 19999\n",     # numeric id inside a longer token
        "ZebraLamp and Zebra Lamps\n",            # phrase as part of a longer word
        "a zebra crossing near the lamp\n",       # the words apart
    ])
    def test_partial_matches_not_flagged(self, tmp_path, text):
        """must-not-catch: no whole-word/phrase occurrence."""
        assert self._run(tmp_path, self.OVERLAY, {"docs/notes.md": text}) == []

    def _recheck(self, root):
        """Re-run RULE62 on an existing throwaway repo (after files changed post-`git add`)."""
        import importlib.util
        from lint_rules.blocked_terms import check_rule62_blocked_terms
        spec = importlib.util.spec_from_file_location("lint_terms_t2", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        config = lint_mod.load_config(root / "tests" / "lint_config.yaml")
        return check_rule62_blocked_terms(repo_root=root, config=config)

    def test_ignored_note_and_overlay_not_scanned(self, tmp_path):
        """must-not-catch: a gitignored note and the overlay itself are out of scope."""
        root = tmp_path
        hits = self._run(root, self.OVERLAY, {"README.md": "clean\n", ".gitignore": "TODO*.md\n"})
        assert hits == []
        (root / "TODO.md").write_text("Zebra Lamp\n", encoding="utf-8")   # ignored, never staged
        assert self._recheck(root) == []

    def test_excludes_the_overlay_of_the_config_actually_loaded(self, tmp_path):
        """With --config tests/custom.yaml the overlay is tests/custom.local.yaml: that file is
        never term-scanned, but force-added it FAILs as committable (path only, no contents),
        while a stray lint_config.local.yaml that was NOT loaded is an ordinary committable
        file and is scanned."""
        import importlib.util
        import subprocess
        from lint_rules.blocked_terms import check_rule62_blocked_terms
        root = tmp_path
        (root / "tests").mkdir()
        (root / "tests" / "custom.yaml").write_text("blocked_terms: []\n", encoding="utf-8")
        (root / "tests" / "custom.local.yaml").write_text(self.OVERLAY, encoding="utf-8")
        (root / "tests" / "lint_config.local.yaml").write_text("old note: Zebra Lamp\n", encoding="utf-8")
        (root / "README.md").write_text("clean\n", encoding="utf-8")
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["git", "-C", str(root), "add", "-A", "-f"], check=True)
        spec = importlib.util.spec_from_file_location("lint_terms_t3", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        config = lint_mod.load_config(root / "tests" / "custom.yaml")
        assert config["blocked_terms"] == ["Zebra Lamp", "9999"]
        hits = check_rule62_blocked_terms(repo_root=root, config=config)
        assert [(h["rule_id"], h["file"]) for h in hits] == [
            ("RULE62_overlay_committable", "tests/custom.local.yaml"),
            ("RULE62_blocked_term", "tests/lint_config.local.yaml")]
        overlay_hit = hits[0]
        assert overlay_hit["severity"] == "FAIL" and overlay_hit["context"] == ""
        for field in ("title", "why", "fix", "context"):
            assert "Zebra" not in overlay_hit[field] and "9999" not in overlay_hit[field]

    @pytest.mark.parametrize("how", ["force_added", "staged_then_ignored", "not_ignored"])
    def test_committable_overlay_fails_without_echoing_it(self, tmp_path, how):
        """must-catch: the loaded overlay itself would be published (force-added, staged before
        the ignore line existed, or never gitignored) -> one FAIL naming only its path."""
        import subprocess
        root = self._repo(tmp_path, self.OVERLAY, {"README.md": "clean\n"})
        overlay = "tests/lint_config.local.yaml"
        if how == "force_added":
            subprocess.run(["git", "-C", str(root), "add", "-f", overlay], check=True)
        elif how == "staged_then_ignored":
            (root / ".gitignore").write_text("", encoding="utf-8")
            subprocess.run(["git", "-C", str(root), "add", overlay], check=True)
            (root / ".gitignore").write_text(overlay + "\n", encoding="utf-8")
        else:
            (root / ".gitignore").write_text("", encoding="utf-8")
        hits = self._recheck(root)
        assert [(h["severity"], h["rule_id"], h["file"]) for h in hits] == [
            ("FAIL", "RULE62_overlay_committable", overlay)], hits
        for field in ("title", "why", "fix", "context"):
            assert "Zebra" not in hits[0][field] and "9999" not in hits[0][field]

    def test_committable_overlay_without_terms_still_fails(self, tmp_path):
        """must-catch: a force-added overlay that only holds blocked_domains is still published."""
        import subprocess
        root = self._repo(tmp_path, 'blocked_domains: ["*.x.invalid"]\n', {"README.md": "clean\n"})
        subprocess.run(["git", "-C", str(root), "add", "-f", "tests/lint_config.local.yaml"], check=True)
        hits = self._recheck(root)
        assert [h["rule_id"] for h in hits] == ["RULE62_overlay_committable"]

    def test_ignored_untracked_overlay_is_silent(self, tmp_path):
        """must-not-catch: the normal case, an overlay that git ignores and never tracked."""
        hits = self._run(tmp_path, self.OVERLAY, {"README.md": "clean\n"})
        assert hits == []

    @pytest.mark.parametrize("public, overlay", [
        ("blocked_terms: Zebra Lamp\n", None),                 # scalar, no overlay
        ("blocked_terms: Zebra Lamp\n", 'blocked_terms: ["9999"]\n'),  # scalar + overlay
        ("blocked_terms: [5]\n", None),                        # non-string entry
    ])
    def test_malformed_public_terms_is_one_fail(self, tmp_path, public, overlay):
        """A scalar in the public config is a single FAIL naming the file, not one-letter patterns."""
        import importlib.util
        import subprocess
        from lint_rules.blocked_terms import check_rule62_blocked_terms
        root = tmp_path
        (root / "tests").mkdir()
        (root / "tests" / "lint_config.yaml").write_text(public, encoding="utf-8")
        if overlay:
            (root / "tests" / "lint_config.local.yaml").write_text(overlay, encoding="utf-8")
        (root / "README.md").write_text("a e i o u Zebra Lamp 9999\n", encoding="utf-8")
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["git", "-C", str(root), "add", "-A"], check=True)
        spec = importlib.util.spec_from_file_location("lint_terms_t4", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)
        config = lint_mod.load_config(root / "tests" / "lint_config.yaml")
        hits = check_rule62_blocked_terms(repo_root=root, config=config)
        assert [(h["severity"], h["rule_id"], h["file"]) for h in hits] == [
            ("FAIL", "RULE62_bad_blocked_terms", "tests/lint_config.yaml")]

    def test_compile_terms_refuses_a_string(self):
        from lint_rules.blocked_terms import compile_terms
        with pytest.raises(TypeError):
            compile_terms("Zebra Lamp")

    def test_untracked_unignored_file_is_flagged(self, tmp_path):
        """must-catch: a brand-new file not yet `git add`ed is still committable, so it is scanned."""
        root = tmp_path
        assert self._run(root, self.OVERLAY, {"README.md": "clean\n", ".gitignore": "TODO*.md\n"}) == []
        (root / "docs").mkdir()
        (root / "docs" / "new.md").write_text("draft about the Zebra Lamp\n", encoding="utf-8")
        hits = self._recheck(root)
        assert [(h["rule_id"], h["file"], h["line"]) for h in hits] == [
            ("RULE62_blocked_term", "docs/new.md", 1)]

    def test_phrase_wrapped_across_lines_is_flagged(self, tmp_path):
        """must-catch: a two-word label split by a markdown line wrap; reported at its first line."""
        hits = self._run(tmp_path, self.OVERLAY,
                         {"docs/notes.md": "intro\nseen on the Zebra\nLamp purifier\n"})
        assert [(h["file"], h["line"]) for h in hits] == [("docs/notes.md", 2)]

    def test_svg_is_scanned(self, tmp_path):
        """must-catch: .svg is XML text and can carry a label."""
        hits = self._run(tmp_path, self.OVERLAY,
                         {"docs/diagram.svg": "<svg><title>Zebra Lamp</title></svg>\n"})
        assert [h["file"] for h in hits] == ["docs/diagram.svg"]

    def test_utf16_file_is_decoded_and_flagged(self, tmp_path):
        """must-catch: a UTF-16-LE file with a BOM (read as UTF-8 it would match nothing)."""
        data = b"\xff\xfe" + "line one\r\nthe Zebra Lamp unit\r\n".encode("utf-16-le")
        hits = self._run(tmp_path, self.OVERLAY, {"docs/export.txt": data})
        assert [(h["file"], h["line"]) for h in hits] == [("docs/export.txt", 2)]

    @pytest.mark.parametrize("name, data, expect_hit", [
        ("docs/legacy.txt", "caf\xe9 near the Zebra Lamp\n".encode("cp1252"), True),   # cp1252 fallback
        ("tools/run", b"#!/bin/sh\necho Zebra Lamp\n", True),                          # no suffix
        ("docs/blob.bin", b"\x89PNG\r\n\x1a\n\x00\x00Zebra Lamp\x00", False),           # NULs, no BOM
    ])
    def test_content_sniffing(self, tmp_path, name, data, expect_hit):
        """Encoding/binary detection goes by content, not suffix."""
        hits = self._run(tmp_path, self.OVERLAY, {name: data})
        assert bool(hits) is expect_hit, hits

    @pytest.mark.parametrize("codec", ["utf-16-le", "utf-16-be"])
    def test_bomless_utf16_is_decoded_and_flagged(self, tmp_path, codec):
        """must-catch: BOM-less UTF-16 (NULs on alternate bytes) is text, not binary."""
        data = "line one\nthe Zebra Lamp unit\n".encode(codec)
        assert not data.startswith((b"\xff\xfe", b"\xfe\xff"))
        hits = self._run(tmp_path, self.OVERLAY, {"docs/export.txt": data})
        assert [(h["file"], h["line"]) for h in hits] == [("docs/export.txt", 2)]

    def test_binary_with_scattered_nuls_is_skipped(self, tmp_path):
        """must-not-catch: random binary with scattered NULs is not mistaken for UTF-16."""
        import random
        rng = random.Random(1234)
        blob = bytearray(rng.randrange(256) for _ in range(4096))
        for i in range(0, 4096, 37):
            blob[i] = 0
        blob[100:110] = b"Zebra Lamp"
        from lint_rules.blocked_terms import decode_text
        assert decode_text(bytes(blob)) is None
        assert self._run(tmp_path, self.OVERLAY, {"docs/blob.dat": bytes(blob)}) == []

    def test_decode_text_unit(self):
        from lint_rules.blocked_terms import decode_text
        assert decode_text(b"\xff\xfe\x00\x00" + "hi".encode("utf-32-le")) == "hi"   # UTF-32 before UTF-16
        assert decode_text(b"\xfe\xff" + "hi".encode("utf-16-be")) == "hi"
        assert decode_text(b"\xef\xbb\xbfhi") == "hi"
        assert decode_text(b"a\x00b") is None

    @pytest.mark.parametrize("overlay", [
        "blocked_terms: []\n",                                         # empty list
        'blocked_term: ["Zebra Lamp"]\n',                             # misspelled (also warned at load)
        'blockedTerms: ["Zebra Lamp"]\n',                             # camelCase
        'blocked_domains: ["*.x.invalid"]\nBlocked-Terms: ["Zebra Lamp"]\n',  # misspelled beside domains
    ])
    def test_overlay_naming_terms_but_loading_none_warns(self, tmp_path, overlay):
        """An overlay that names blocked_terms (or a near miss) but loads no terms gets one WARN."""
        hits = self._run(tmp_path, overlay, {"README.md": "Zebra Lamp\n"})
        assert [(h["severity"], h["rule_id"]) for h in hits] == [("WARN", "RULE62_no_blocked_terms")]

    def test_domains_only_overlay_is_silent(self, tmp_path):
        """must-not-catch: an overlay that only enforces domains never meant to supply terms."""
        assert self._run(tmp_path, 'blocked_domains: ["*.x.invalid"]\n', {"README.md": "Zebra Lamp\n"}) == []

    def test_overlay_meant_terms_unit(self):
        from lint_rules.blocked_terms import overlay_meant_terms
        assert overlay_meant_terms(["blocked_terms"]) == ["blocked_terms"]
        assert overlay_meant_terms(["blocked_trems", "BLOCKED_TERMS"]) == ["blocked_trems", "BLOCKED_TERMS"]
        assert overlay_meant_terms(["blocked_domains", "pii_allow_patterns", "exemptions"]) == []
        assert overlay_meant_terms(None) == []

    def test_public_blocked_terms_stay_empty_or_placeholder(self):
        """The committed list must never hold a real term (angle-bracket placeholders only)."""
        import yaml
        cfg = yaml.safe_load((TESTS_DIR / "lint_config.yaml").read_text(encoding="utf-8")) or {}
        assert "blocked_terms" in cfg, "tests/lint_config.yaml must declare blocked_terms: []"
        offenders = [t for t in (cfg.get("blocked_terms") or [])
                     if not (str(t).startswith("<") and str(t).endswith(">"))]
        assert offenders == [], (
            f"tests/lint_config.yaml blocked_terms holds non-placeholder term(s) {offenders}; "
            "real terms belong in the gitignored tests/lint_config.local.yaml")


# ---------------------------------------------------------------------------
# Rule 20 — Re-entrance guards
# ---------------------------------------------------------------------------

class TestRule20ReentranceGuards:
    GOOD = textwrap.dedent("""\
        def on() {
            state.turningOn = true
            try {
                handlePower(true)
            } finally {
                state.remove('turningOn')
            }
        }
    """)

    BAD = textwrap.dedent("""\
        def on() {
            state.turningOn = true
            handlePower(true)
            state.remove('turningOn')
        }
    """)

    def test_good_passes(self):
        findings = run_rule(check_rule20_reentrance_guards, self.GOOD, "LevoitVital200S")
        assert all(f['severity'] != 'FAIL' for f in findings)

    def test_bad_warns(self):
        findings = run_rule(check_rule20_reentrance_guards, self.BAD, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE20_reentrance_guard_unclosed' for f in findings)
        assert all(f['severity'] == 'WARN'
                   for f in findings if f['rule_id'] == 'RULE20_reentrance_guard_unclosed')


# ---------------------------------------------------------------------------
# Rule 26 — Javadoc terminator detector
# ---------------------------------------------------------------------------

class TestRule26JavadocTerminator:
    """
    RULE26: detect `*/` embedded inside Groovy `/**` Javadoc blocks.

    An embedded `*/` causes Groovy to close the block comment prematurely.
    Everything between the embedded `*/` and the intended close is then
    parsed as live code, producing a compile error. This bit the codebase
    twice during the v2.1–v2.2 cycle before the rule was added.

    Note: RULE26 operates on raw_text (NOT cleaned_lines) because
    groovy_lite.clean_source already strips block comments. The run_rule()
    helper passes raw_text correctly via its internal clean_source call.
    """

    # --- PASS cases ---

    CLEAN_JAVADOC = textwrap.dedent("""\
        /**
         * Sets the purifier mode.
         * @param mode one of: auto, sleep, manual
         * @return void
         */
        def setMode(String mode) { }
    """)

    EMPTY_JAVADOC = textwrap.dedent("""\
        /**/
        def noop() { }
    """)

    LINE_COMMENT_WITH_STAR_SLASH = textwrap.dedent("""\
        // This line has */ in a line comment — not inside a block comment
        def someMethod() { return 42 }
    """)

    STRING_LITERAL_WITH_STAR_SLASH = textwrap.dedent("""\
        def getCron() {
            return "0 */5 * * * ?"
        }
    """)

    # --- FAIL cases ---

    # v2.1 reproducer: model-code list with */ inside a Javadoc block
    V21_REPRODUCER = textwrap.dedent("""\
        /**
         * Supported models: LUH-O451S-*/LUH-O601S-*
         * Use this driver for either variant.
         */
        def applyStatus(status) { }
    """)

    # v2.2 reproducer: cron string with */ inside a Javadoc block
    V22_REPRODUCER = textwrap.dedent("""\
        /**
         * Sets up the poll schedule. Example cron: "0 */${minutes} * * * ?"
         * @param minutes poll interval in minutes
         */
        def setupPollSchedule(int minutes) { }
    """)

    # Nested /* inner */ inside /** ... */ — inner */ closes the outer block
    NESTED_BLOCK_INSIDE_JAVADOC = textwrap.dedent("""\
        /**
         * Main doc.
         * /* inner block comment */
         * More doc that now parses as live code.
         */
        def foo() { }
    """)

    def test_clean_javadoc_passes(self):
        findings = run_rule(check_rule26_javadoc_terminator, self.CLEAN_JAVADOC)
        assert findings == [], f"Expected no findings on clean Javadoc, got: {findings}"

    def test_empty_javadoc_passes(self):
        # /**/  — open immediately followed by close; no embedded */ inside
        findings = run_rule(check_rule26_javadoc_terminator, self.EMPTY_JAVADOC)
        assert findings == [], f"Expected no findings on empty /**/, got: {findings}"

    def test_line_comment_with_star_slash_passes(self):
        # */ in a // line comment — not inside a block comment; should not trigger
        findings = run_rule(
            check_rule26_javadoc_terminator, self.LINE_COMMENT_WITH_STAR_SLASH
        )
        assert findings == [], (
            f"Expected no findings for */ in line comment, got: {findings}"
        )

    def test_string_literal_with_star_slash_passes(self):
        # */ inside a string literal in live code — no Javadoc block present; PASS
        findings = run_rule(
            check_rule26_javadoc_terminator, self.STRING_LITERAL_WITH_STAR_SLASH
        )
        assert findings == [], (
            f"Expected no findings for */ in string literal outside Javadoc, got: {findings}"
        )

    def test_v21_reproducer_fails(self):
        # LUH-O451S-*/LUH-O601S-* inside Javadoc — the */ after LUH-O451S-
        # terminates the block; rest of the block content is live code.
        findings = run_rule(check_rule26_javadoc_terminator, self.V21_REPRODUCER)
        rule26 = [f for f in findings if f['rule_id'] == 'RULE26_javadoc_terminator']
        assert rule26, "Expected RULE26 finding on v2.1 reproducer"
        assert all(f['severity'] == 'FAIL' for f in rule26)

    def test_v22_reproducer_fails(self):
        # "0 */${minutes} * * * ?" inside Javadoc — the */ in the cron string
        # terminates the block early.
        findings = run_rule(check_rule26_javadoc_terminator, self.V22_REPRODUCER)
        rule26 = [f for f in findings if f['rule_id'] == 'RULE26_javadoc_terminator']
        assert rule26, "Expected RULE26 finding on v2.2 reproducer"
        assert all(f['severity'] == 'FAIL' for f in rule26)

    def test_nested_block_inside_javadoc_fails(self):
        # /* inner */ inside /** ... */ — the inner */ terminates the outer block
        findings = run_rule(
            check_rule26_javadoc_terminator, self.NESTED_BLOCK_INSIDE_JAVADOC
        )
        rule26 = [f for f in findings if f['rule_id'] == 'RULE26_javadoc_terminator']
        assert rule26, "Expected RULE26 finding on nested /* */ inside /** */"
        assert all(f['severity'] == 'FAIL' for f in rule26)

    def test_non_groovy_file_skipped(self):
        # RULE26 only checks .groovy files; .py files should produce no findings
        findings = run_rule(
            check_rule26_javadoc_terminator,
            self.V21_REPRODUCER,
            fname="some_script.py",
        )
        assert findings == [], (
            "RULE26 should not check non-.groovy files"
        )

    def test_finding_includes_line_number(self):
        # The embedded */ in the v2.1 reproducer is on line 2; verify lineno is set
        findings = run_rule(check_rule26_javadoc_terminator, self.V21_REPRODUCER)
        rule26 = [f for f in findings if f['rule_id'] == 'RULE26_javadoc_terminator']
        assert rule26, "Expected at least one RULE26 finding"
        assert all(f['line'] > 0 for f in rule26), "line number must be positive"


# ---------------------------------------------------------------------------
# RULE22 — whitelist parity regex prefix extraction
# ---------------------------------------------------------------------------

class TestRule22RegexPrefixExtraction:
    """
    Unit tests for the RULE22 regex-case resolution helpers added in v2.3.

    _extract_regex_prefix_cases() resolves prefix-anchored Groovy regex cases
    (``case ~/^PREFIX-.*$/:`` form) to literal prefix strings.

    _all_regex_cases_are_prefix_anchored() returns True only when every
    ``case ~/.../:`` pattern in the body was resolved by the extractor.
    """

    # Body with a single clean prefix-anchored regex case
    BODY_SINGLE_PREFIX = "switch(code) { case ~/^LAP-.*$/: return 'EL551S' }"

    # Body with two distinct prefix-anchored regex cases
    BODY_TWO_PREFIXES = (
        "switch(code) { "
        "case ~/^LAP-.*$/: return 'LAP' "
        "case ~/^LEH-.*$/: return 'LEH' "
        "}"
    )

    # Body without trailing $ (also valid anchored form)
    BODY_NO_DOLLAR = "switch(code) { case ~/^LAP-.*/:  return 'EL551S' }"

    # Body with a non-prefix-anchored regex (character class) -- not resolvable
    BODY_CHAR_CLASS = "switch(code) { case ~/^LEH-S60[12]S-.*$/: return 'Humidifier' }"

    # Body with one resolvable + one unresolvable regex
    BODY_MIXED = (
        "switch(code) { "
        "case ~/^LAP-.*$/: return 'LAP' "
        "case ~/^LEH-S60[12]S-.*$/: return 'LEH_special' "
        "}"
    )

    # Body with no regex cases at all
    BODY_NO_REGEX = 'switch(code) { case "LAP-EL551S-WUS": return "EL551S" }'

    def test_single_prefix_extracted(self):
        result = _extract_regex_prefix_cases(self.BODY_SINGLE_PREFIX)
        assert result == {"LAP-"}

    def test_two_prefixes_extracted(self):
        result = _extract_regex_prefix_cases(self.BODY_TWO_PREFIXES)
        assert result == {"LAP-", "LEH-"}

    def test_no_dollar_anchor_extracted(self):
        # Trailing $ is optional in the pattern; should still resolve
        result = _extract_regex_prefix_cases(self.BODY_NO_DOLLAR)
        assert result == {"LAP-"}

    def test_char_class_not_extracted(self):
        # Character class [12] breaks the simple prefix anchor form -- not resolved
        result = _extract_regex_prefix_cases(self.BODY_CHAR_CLASS)
        assert result == set()

    def test_no_regex_returns_empty(self):
        result = _extract_regex_prefix_cases(self.BODY_NO_REGEX)
        assert result == set()

    def test_all_anchored_when_all_resolve(self):
        # Both regex cases in BODY_TWO_PREFIXES are prefix-anchored -- all resolved
        resolved = _extract_regex_prefix_cases(self.BODY_TWO_PREFIXES)
        assert _all_regex_cases_are_prefix_anchored(self.BODY_TWO_PREFIXES, resolved) is True

    def test_not_all_anchored_when_one_unresolvable(self):
        # BODY_MIXED has 2 regex cases but only 1 is prefix-anchored
        resolved = _extract_regex_prefix_cases(self.BODY_MIXED)
        assert len(resolved) == 1  # only LAP- resolved
        assert _all_regex_cases_are_prefix_anchored(self.BODY_MIXED, resolved) is False

    def test_all_anchored_on_body_with_no_regex(self):
        # No regex cases at all -- vacuously True (0 == 0)
        resolved = _extract_regex_prefix_cases(self.BODY_NO_REGEX)
        assert _all_regex_cases_are_prefix_anchored(self.BODY_NO_REGEX, resolved) is True


# ---------------------------------------------------------------------------
# Exemption mechanism
# ---------------------------------------------------------------------------

class TestExemptionMechanism:
    """
    Tests for the per-rule exemption mechanism in lint_config.yaml + lint.py.

    These tests exercise _validate_exemptions, _build_exemption_set, and
    _apply_exemptions directly — no subprocess needed.
    """

    def _import_lint(self):
        """Import the lint module (may need sys.path tweak for tests/ dir)."""
        import importlib.util
        spec = importlib.util.spec_from_file_location("lint", TESTS_DIR / "lint.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def test_exemption_suppresses_matching_finding(self):
        """A finding matching (rule_id, file) in the exemption set is removed."""
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitCore200S Light.groovy", "line": 42},
            {"severity": "FAIL", "rule_id": "BP3_missing_envelope_peel",
             "file": "Drivers/Levoit/LevoitVital200S.groovy", "line": 10},
        ]
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        assert count == 1
        assert len(kept) == 1
        assert kept[0]['rule_id'] == "BP3_missing_envelope_peel"

    def test_exemption_does_not_suppress_different_rule(self):
        """An exemption for rule X does not suppress a finding for rule Y on the same file."""
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP3_missing_envelope_peel",
             "file": "Drivers/Levoit/LevoitCore200S Light.groovy", "line": 10},
        ]
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        assert count == 0
        assert len(kept) == 1

    def test_exemption_does_not_suppress_different_file(self):
        """An exemption for file A does not suppress a finding for file B under the same rule."""
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitVital200S.groovy", "line": 10},
        ]
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        assert count == 0
        assert len(kept) == 1

    def test_backslash_path_normalized_for_comparison(self):
        """Windows-style backslash paths in findings are normalized before exemption comparison."""
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP1_missing_2arg_update",
             "file": "Drivers\\Levoit\\LevoitCore200S Light.groovy", "line": 42},
        ]
        # Exemption uses forward slashes (as config file always does)
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        assert count == 1
        assert len(kept) == 0

    def test_unused_exemption_returned(self):
        """An exemption that matched no finding is returned in unused_exemptions."""
        lint = self._import_lint()
        findings = []  # No findings at all
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        assert count == 0
        assert ("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy") in unused

    def test_missing_reason_raises_on_build(self):
        """An exemption entry with empty or missing 'reason' causes lint to exit with error."""
        lint = self._import_lint()
        bad_config = {"exemptions": [
            {"rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitCore200S Light.groovy",
             "reason": ""},  # empty reason — must error
        ]}
        import pytest
        with pytest.raises(SystemExit) as exc:
            lint._build_exemption_set(bad_config)
        assert exc.value.code == 1

    def test_missing_reason_field_raises(self):
        """An exemption entry with no 'reason' key at all causes lint to exit with error."""
        lint = self._import_lint()
        bad_config = {"exemptions": [
            {"rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitCore200S Light.groovy"},
            # no 'reason' field
        ]}
        import pytest
        with pytest.raises(SystemExit) as exc:
            lint._build_exemption_set(bad_config)
        assert exc.value.code == 1

    def test_bogus_rule_id_produces_unused_exemption(self):
        """
        An exemption with a bogus rule_id that matches no finding yields an unused exemption.
        The unused-exemption warning mechanism handles this — callers add a WARN finding.
        """
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitVital200S.groovy", "line": 10},
        ]
        exemption_set = {("NONEXISTENT_RULE_XYZ", "Drivers/Levoit/LevoitVital200S.groovy")}
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        # The real finding is untouched
        assert count == 0
        assert len(kept) == 1
        # The bogus exemption shows as unused
        assert ("NONEXISTENT_RULE_XYZ", "Drivers/Levoit/LevoitVital200S.groovy") in unused

    def test_empty_exemptions_section_is_noop(self):
        """If exemptions: [] or exemptions is absent, apply_exemptions returns findings unchanged."""
        lint = self._import_lint()
        findings = [
            {"severity": "FAIL", "rule_id": "BP1_missing_2arg_update",
             "file": "Drivers/Levoit/LevoitVital200S.groovy", "line": 10},
        ]
        kept, count, unused = lint._apply_exemptions(findings, set(), REPO_ROOT)
        assert count == 0
        assert kept == findings
        assert unused == set()

    def test_bp1_exemption_on_light_driver_suppresses_real_finding(self):
        """
        End-to-end: BP1 check on LevoitCore200S Light.groovy produces a finding,
        and the exemption from lint_config.yaml suppresses it.
        """
        # Run BP1 rule against a source that has only 1-arg update (as the Light driver does)
        src = textwrap.dedent("""\
            def update() { refresh() }
            def update(status) { applyStatus(status) }
        """)
        # BP1 fires on the Light driver (1-arg only)
        findings = run_rule(
            check_bp1_missing_2arg_update, src,
            fname="LevoitCore200S Light.groovy",
        )
        assert any(f['rule_id'] == 'BP1_missing_2arg_update' for f in findings), \
            "BP1 should fire on LevoitCore200S Light.groovy with 1-arg-only update"

        # Now apply exemption — finding should be suppressed
        lint = self._import_lint()
        exemption_set = {("BP1_missing_2arg_update", "Drivers/Levoit/LevoitCore200S Light.groovy")}
        # Findings from run_rule use REPO_ROOT-relative path under Drivers/Levoit/
        kept, count, unused = lint._apply_exemptions(findings, exemption_set, REPO_ROOT)
        bp1_findings = [f for f in kept if f['rule_id'] == 'BP1_missing_2arg_update']
        assert bp1_findings == [], \
            "BP1 finding on Light driver should be suppressed by exemption"
        assert count >= 1


# ---------------------------------------------------------------------------
# RULE27 — BP18 null guard on set* commands
# ---------------------------------------------------------------------------

class TestRule27NullGuardOnSetCommands:
    """
    RULE27 (Bug Pattern #18): set* command methods must have an explicit
    ``if (arg == null)`` guard before any normalization call on the parameter.

    11 tests: 6 PASS, 4 FAIL, 1 finding-quality.
    """

    # --- PASS cases ---

    PASS_EXPLICIT_GUARD = textwrap.dedent("""\
        def setMode(mode) {
            logDebug "setMode(${mode})"
            if (mode == null) { logWarn "setMode called with null mode; ignoring"; return }
            String m = (mode as String).toLowerCase()
            if (!(m in ["auto","manual"])) { logError "bad mode: ${m}"; return }
        }
    """)

    PASS_GUARD_YODA = textwrap.dedent("""\
        def setMode(mode) {
            if (null == mode) { logWarn "null mode; ignoring"; return }
            String m = (mode as String).toLowerCase()
        }
    """)

    PASS_NO_NORMALIZATION = textwrap.dedent("""\
        def setChildLock(enabled) {
            def val = enabled ? 1 : 0
            hubBypass("setChildLock", [childLockSwitch: val], "setChildLock")
        }
    """)

    PASS_NON_DRIVER_FILE = textwrap.dedent("""\
        def setMode(mode) {
            String m = (mode as String).toLowerCase()
        }
    """)

    # Method with a null-guard present AND a line comment that contains the
    # vulnerable pattern as an example — rule must not fire on the comment.
    PASS_COMMENT_WITH_FAKE_PATTERN = textwrap.dedent("""\
        def setMode(mode) {
            logDebug "setMode(${mode})"
            if (mode == null) { logWarn "setMode called with null mode; ignoring"; return }
            // Note: (mode as String).toLowerCase() would NPE if mode is null (Bug Pattern #18)
            String m = (mode as String).toLowerCase()
            if (!(m in ["auto","manual"])) { logError "bad mode"; return }
        }
    """)

    PASS_REQUIRE_NON_EMPTY_ENUM = textwrap.dedent("""\
        def setMode(mode) {
            logDebug "setMode(${mode})"
            if (!requireNonEmptyEnum(mode, "setMode")) return
            String m = (mode as String).toLowerCase()
            if (!(m in ["auto","manual"])) { logError "bad mode: ${m}"; return }
        }
    """)

    # --- FAIL cases ---

    FAIL_NO_GUARD_CAST_LOWER = textwrap.dedent("""\
        def setMode(mode) {
            logDebug "setMode(${mode})"
            String m = (mode as String).toLowerCase()
            if (!(m in ["auto","manual"])) { logError "bad mode"; return }
        }
    """)

    FAIL_NO_GUARD_DIRECT_LOWER = textwrap.dedent("""\
        def setSpeed(spd) {
            String s = spd.toLowerCase()
            if (s == "off") { off(); return }
        }
    """)

    FAIL_NO_GUARD_TO_INTEGER = textwrap.dedent("""\
        def setLevel(level) {
            int lvl = level.toInteger()
            hubBypass("setLevel", [level: lvl], "setLevel")
        }
    """)

    FAIL_GUARD_AFTER_VULN = textwrap.dedent("""\
        def setMode(mode) {
            String m = (mode as String).toLowerCase()
            if (mode == null) { logWarn "null; ignoring"; return }
        }
    """)

    def test_pass_explicit_guard(self):
        """Guard before normalization: no finding."""
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_EXPLICIT_GUARD)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], f"Expected no RULE27 findings, got: {rule27}"

    def test_pass_guard_yoda(self):
        """Yoda-style ``null == arg`` guard is also accepted."""
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_GUARD_YODA)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], f"Expected no RULE27 findings for Yoda-style guard, got: {rule27}"

    def test_pass_no_normalization(self):
        """set* method with no normalization call: no finding."""
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_NO_NORMALIZATION)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], f"Expected no RULE27 findings on non-normalizing method, got: {rule27}"

    def test_pass_non_driver_file(self):
        """Files outside Drivers/Levoit/ are out of scope — no finding."""
        findings = run_rule(
            check_rule27_bp18_null_guard,
            self.PASS_NON_DRIVER_FILE,
            fname="TestDevice.groovy",
        )
        # make_fake_path puts it in Drivers/Levoit/ — use a path outside that dir
        from lint_rules.bp18_null_guard import check_rule27_bp18_null_guard as rule_fn
        from lint_rules.groovy_lite import clean_source
        fake_path = REPO_ROOT / "src" / "test" / "groovy" / "support" / "TestDevice.groovy"
        raw_lines = self.PASS_NON_DRIVER_FILE.splitlines()
        _, cleaned_lines = clean_source(self.PASS_NON_DRIVER_FILE)
        result = rule_fn(
            path=fake_path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=self.PASS_NON_DRIVER_FILE,
            config={},
            rel_base=REPO_ROOT,
        )
        assert result == [], f"Expected no RULE27 findings for out-of-scope file, got: {result}"

    def test_pass_comment_with_fake_pattern(self):
        """Line comment containing the vulnerable pattern is not flagged when a real guard exists."""
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_COMMENT_WITH_FAKE_PATTERN)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], (
            f"Expected no RULE27 findings when vulnerable pattern appears only in a // comment, "
            f"got: {rule27}"
        )

    def test_pass_require_non_empty_enum_guard(self):
        """requireNonEmptyEnum before normalization: no RULE27 finding.

        Non-vacuity: reverting the require(?:NotNull|NonEmptyEnum) regex extension in
        bp18_null_guard.py to accept only requireNotNull would cause this test to FAIL
        with a false-positive RULE27 finding on the requireNonEmptyEnum-guarded method
        (the guard would not be recognized as a valid null-guard, so RULE27 would fire).
        """
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_REQUIRE_NON_EMPTY_ENUM)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], (
            f"Expected no RULE27 findings for requireNonEmptyEnum guard, got: {rule27}"
        )

    def test_fail_no_guard_cast_lower(self):
        """``(mode as String).toLowerCase()`` with no null-guard: FAIL."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_NO_GUARD_CAST_LOWER)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL on unguarded (mode as String).toLowerCase()"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_fail_no_guard_direct_lower(self):
        """``spd.toLowerCase()`` with no null-guard: FAIL."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_NO_GUARD_DIRECT_LOWER)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL on unguarded spd.toLowerCase()"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_fail_no_guard_to_integer(self):
        """``level.toInteger()`` with no null-guard: FAIL."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_NO_GUARD_TO_INTEGER)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL on unguarded level.toInteger()"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_fail_guard_after_vuln(self):
        """Guard that appears AFTER the vulnerable line does not prevent FAIL."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_GUARD_AFTER_VULN)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL when guard comes after the normalization call"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_finding_includes_method_name_and_line(self):
        """Finding message includes the method name; line number is set and positive."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_NO_GUARD_CAST_LOWER)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27
        assert any('setMode' in f['title'] for f in rule27)
        assert all(f['line'] > 0 for f in rule27)

    # --- Arithmetic-on-null patterns (v2.5+ RULE27 extension) ---

    FAIL_ARITHMETIC_LT = textwrap.dedent("""\
        def setMistLevel(level) {
            if (level < 1) { level = 1 }
            hubBypass("setVirtualLevel", [virtualLevel: level], "setMistLevel")
        }
    """)

    FAIL_ARITHMETIC_GT = textwrap.dedent("""\
        def setTargetHumidity(humidity) {
            if (humidity > 80) { humidity = 80 }
            hubBypass("setTargetHumidity", [targetHumidity: humidity], "setTargetHumidity")
        }
    """)

    PASS_ARITHMETIC_AFTER_GUARD = textwrap.dedent("""\
        def setMistLevel(level) {
            if (level == null) { logWarn "setMistLevel called with null; ignoring"; return }
            Integer lvl = (level as Integer)
            if (lvl < 1) { lvl = 1 }
            hubBypass("setVirtualLevel", [virtualLevel: lvl], "setMistLevel")
        }
    """)

    def test_fail_arithmetic_lt_without_guard(self):
        """``if (level < 1)`` on raw param without null-guard: FAIL (arithmetic-on-null)."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_ARITHMETIC_LT)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL on unguarded 'if (level < 1)'"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_fail_arithmetic_gt_without_guard(self):
        """``if (humidity > 80)`` on raw param without null-guard: FAIL (arithmetic-on-null)."""
        findings = run_rule(check_rule27_bp18_null_guard, self.FAIL_ARITHMETIC_GT)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27, "Expected RULE27 FAIL on unguarded 'if (humidity > 80)'"
        assert all(f['severity'] == 'FAIL' for f in rule27)

    def test_pass_arithmetic_after_guard(self):
        """Arithmetic comparison on a local var (not raw param) after null-guard: no finding."""
        findings = run_rule(check_rule27_bp18_null_guard, self.PASS_ARITHMETIC_AFTER_GUARD)
        rule27 = [f for f in findings if f['rule_id'] == 'RULE27_bp18_null_guard']
        assert rule27 == [], (
            f"Expected no RULE27 findings when arithmetic is on local var 'lvl' (not raw param "
            f"'level') and a null-guard precedes the cast, got: {rule27}"
        )


# ---------------------------------------------------------------------------
# RULE27 — BP1 1-arg update overload enforcement
# ---------------------------------------------------------------------------

class TestBP1Missing1ArgUpdate:
    """
    BP1_missing_1arg_update fires when a polled child has the 2-arg update() but
    is missing the 1-arg delegator.  The 1-arg form can be provided by the driver
    directly or by an #included library (library-aware via included_lib_texts).
    """

    from lint_rules.bug_patterns import check_bp1_missing_2arg_update as _rule

    GOOD_ALL_THREE = textwrap.dedent("""\
        def update() { refresh() }
        def update(status) { update(status, null) }
        def update(status, nightLight) { applyStatus(status); return true }
    """)

    BAD_MISSING_1ARG = textwrap.dedent("""\
        def update() { refresh() }
        def update(status, nightLight) { applyStatus(status); return true }
    """)

    def test_good_all_three_passes(self):
        """All three overloads present: no BP1 finding."""
        from lint_rules.bug_patterns import check_bp1_missing_2arg_update
        findings = run_rule(check_bp1_missing_2arg_update, self.GOOD_ALL_THREE, "LevoitVital200S")
        assert findings == []

    def test_bad_missing_1arg_fails(self):
        """Has 2-arg but missing 1-arg delegator: RULE BP1_missing_1arg_update fires."""
        from lint_rules.bug_patterns import check_bp1_missing_2arg_update
        findings = run_rule(check_bp1_missing_2arg_update, self.BAD_MISSING_1ARG, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP1_missing_1arg_update' for f in findings)
        assert any(f['severity'] == 'FAIL'
                   for f in findings if f['rule_id'] == 'BP1_missing_1arg_update')

    def test_missing_both_1arg_and_2arg_only_fires_2arg(self):
        """
        When both 1-arg AND 2-arg are absent, only BP1_missing_2arg_update fires —
        BP1_missing_1arg_update is conditional on 2-arg being present to avoid double-reporting.
        """
        from lint_rules.bug_patterns import check_bp1_missing_2arg_update
        src = "def update() { refresh() }"
        findings = run_rule(check_bp1_missing_2arg_update, src, "LevoitVital200S")
        assert any(f['rule_id'] == 'BP1_missing_2arg_update' for f in findings)
        assert not any(f['rule_id'] == 'BP1_missing_1arg_update' for f in findings), (
            "BP1_missing_1arg_update must not fire when 2-arg is also absent "
            "(would be double-reporting; fix 2-arg first)"
        )


# ---------------------------------------------------------------------------
# RULE33 — BP25 case-sensitivity (set* methods, on/off param normalization)
# ---------------------------------------------------------------------------

class TestRule33CaseSensitivity:
    """
    RULE33 (Bug Pattern #25): set* methods must call toLowerCase() before comparing
    a raw on/off parameter against the string literals "on" / "off".
    """

    from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity as _rule

    # A method that normalizes before comparing — must NOT flag.
    GOOD_NORMALIZED = textwrap.dedent("""\
        def setChildLock(onOff) {
            if (!requireNotNull(onOff, "setChildLock")) return
            String v = (onOff as String).toLowerCase()
            if (device.currentValue("childLock") == v) return true
            Integer sw = (v == "on") ? 1 : 0
            hubBypass("setChildLock", [childLockSwitch: sw], "setChildLock(${v})")
        }
    """)

    # A method that compares raw onOff against "on" without toLowerCase() — MUST flag.
    BAD_RAW_COMPARE = textwrap.dedent("""\
        def setChildLock(onOff) {
            if (!requireNotNull(onOff, "setChildLock")) return
            Integer sw = (onOff == "on") ? 1 : 0
            hubBypass("setChildLock", [childLockSwitch: sw], "setChildLock(${onOff})")
        }
    """)

    # A method that compares a DIFFERENT var (not the raw param) without toLowerCase.
    # The rule skips derived-variable comparisons (param is "onOff"; compared var is "v").
    GOOD_DERIVED_NO_LOWER = textwrap.dedent("""\
        def setDisplay(onOff) {
            String v = onOff ? "on" : "off"
            Integer sw = (v == "on") ? 1 : 0
            hubBypass("setDisplay", [screenSwitch: sw], "setDisplay(${v})")
        }
    """)

    def test_normalized_passes(self):
        from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity
        findings = run_rule(check_rule33_case_sensitivity, self.GOOD_NORMALIZED)
        assert findings == [], f"Expected no findings on normalized method, got: {findings}"

    def test_raw_compare_fails(self):
        """Comparing raw param against 'on' without toLowerCase() must flag RULE33 with severity FAIL."""
        from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity
        findings = run_rule(check_rule33_case_sensitivity, self.BAD_RAW_COMPARE)
        assert any(f['rule_id'] == 'RULE33_case_sensitivity' for f in findings), (
            f"Expected RULE33_case_sensitivity, got: {findings}"
        )
        # Regression guard: missing severity key is a dead-gate — verify it's present and FAIL.
        assert any(f.get('severity') == 'FAIL' for f in findings if f.get('rule_id') == 'RULE33_case_sensitivity'), (
            f"RULE33 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_derived_variable_no_lower_passes(self):
        """Rule only flags the raw parameter — derived local vars are not flagged."""
        from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity
        findings = run_rule(
            check_rule33_case_sensitivity, self.GOOD_DERIVED_NO_LOWER
        )
        assert not any(f['rule_id'] == 'RULE33_case_sensitivity' for f in findings), (
            f"Derived-variable comparison must not trigger RULE33, got: {findings}"
        )

    def test_exemption_suppresses_finding(self):
        """A config-level exemption must suppress the finding."""
        from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity
        path = make_fake_path("TestDriver.groovy")
        file_rel = str(path.relative_to(REPO_ROOT)).replace('\\', '/')
        config = {
            'bp25_case_sensitivity_exemptions': [
                {'file': file_rel, 'method': 'setChildLock', 'rationale': 'test exemption'}
            ]
        }
        findings = run_rule(
            check_rule33_case_sensitivity, self.BAD_RAW_COMPARE, config=config
        )
        assert not any(f['rule_id'] == 'RULE33_case_sensitivity' for f in findings), (
            f"Exempted method must not trigger RULE33, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE33b — BP25 raw-normalized sendEvent (set* and doSet* methods)
# ---------------------------------------------------------------------------

class TestRule33bRawNormalizedSendEvent:
    """
    RULE33b (Bug Pattern #25 sub-check): a set* or doSet* method that normalizes
    with toLowerCase() but emits the raw normalized variable in sendEvent instead
    of a truthy-canon-derived identifier must be flagged.

    The re-blessed canonical pattern:
        String v    = (onOff as String).trim().toLowerCase()
        String canon = (v in ["on","true","1","yes"]) ? "on" : "off"
        device.sendEvent(name:"attr", value: canon)

    Emitting `v` directly (not `canon`) is non-canonical: truthy inputs
    "true"/"1"/"yes" would be stored verbatim in the attribute instead of "on".
    """

    from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent as _rule

    # (i) bad-path: set* method normalizes then emits raw normalized var → RULE33b
    BAD_SET_EMITS_RAW = textwrap.dedent("""\
        def setChildLock(onOff) {
            if (!requireNotNull(onOff, "setChildLock")) return
            String v = (onOff as String).trim().toLowerCase()
            if (device.currentValue("childLock") == v) return true
            Integer sw = (v == "on") ? 1 : 0
            hubBypass("setChildLock", [childLockSwitch: sw], "setChildLock(${v})")
            device.sendEvent(name:"childLock", value: v)
        }
    """)

    # (ii) good-path: set* method uses truthy-canon ternary → 0 findings
    GOOD_SET_EMITS_CANON = textwrap.dedent("""\
        def setChildLock(onOff) {
            if (!requireNotNull(onOff, "setChildLock")) return
            String v = (onOff as String).trim().toLowerCase()
            String canon = (v in ["on","true","1","yes"]) ? "on" : "off"
            if (device.currentValue("childLock") == canon) return true
            Integer sw = (canon == "on") ? 1 : 0
            hubBypass("setChildLock", [childLockSwitch: sw], "setChildLock(${canon})")
            device.sendEvent(name:"childLock", value: canon)
        }
    """)

    # (iii) doSet* bad-path: doSet* helper emits raw val → RULE33b flags it
    # This is the test that FAILS if SET_OR_DOSET_METHOD_RE is narrowed back to
    # set*-only (i.e. if the doSet prefix anchor is removed from the regex).
    BAD_DOSET_EMITS_RAW = textwrap.dedent("""\
        def doSetDisplayScreenSwitch(onOff) {
            if (!requireNotNull(onOff, "doSetDisplayScreenSwitch")) return
            String val = (onOff as String).trim().toLowerCase()
            if (device.currentValue("displayOn") == val) return true
            Integer sw = (val == "on") ? 1 : 0
            hubBypass("setDisplay", [screenSwitch: sw], "setDisplay(${val})")
            device.sendEvent(name:"displayOn", value: val)
        }
    """)

    # (iii) doSet* good-path: doSet* helper emits canon → 0 findings
    GOOD_DOSET_EMITS_CANON = textwrap.dedent("""\
        def doSetDisplayScreenSwitch(onOff) {
            if (!requireNotNull(onOff, "doSetDisplayScreenSwitch")) return
            String val = (onOff as String).trim().toLowerCase()
            String canon = (val in ["on","true","1","yes"]) ? "on" : "off"
            if (device.currentValue("displayOn") == canon) return true
            Integer sw = (canon == "on") ? 1 : 0
            hubBypass("setDisplay", [screenSwitch: sw], "setDisplay(${canon})")
            device.sendEvent(name:"displayOn", value: canon)
        }
    """)

    # (iv) strict-enum exemption: FanLib-shaped doSet* with in ["on","off"] gate
    # emitting raw s → NOT flagged (_STRICT_GATE_RE exemption).
    GOOD_DOSET_STRICT_GATE = textwrap.dedent("""\
        def doSetDisplayScreenSwitch(onOff) {
            if (!requireNotNull(onOff, "doSetDisplayScreenSwitch")) return
            String s = (onOff as String).trim().toLowerCase()
            if (!(s in ["on","off"])) { logWarn "invalid"; return }
            Integer sw = (s == "on") ? 1 : 0
            hubBypass("setDisplay", [screenSwitch: sw], "setDisplay(${s})")
            device.sendEvent(name:"displayOn", value: s)
        }
    """)

    def test_set_emits_raw_normalized_fails(self):
        """set* emitting raw toLowerCase var in sendEvent must flag RULE33b with severity FAIL."""
        from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent
        findings = run_rule(check_rule33b_raw_normalized_sendevent, self.BAD_SET_EMITS_RAW)
        assert any(f['rule_id'] == 'RULE33b_raw_normalized_sendevent' for f in findings), (
            f"Expected RULE33b_raw_normalized_sendevent for set* emitting raw v, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE33b_raw_normalized_sendevent'), (
            f"RULE33b finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_set_emits_canon_passes(self):
        """set* emitting truthy-canon-derived identifier must NOT flag RULE33b."""
        from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent
        findings = run_rule(check_rule33b_raw_normalized_sendevent, self.GOOD_SET_EMITS_CANON)
        assert not any(f['rule_id'] == 'RULE33b_raw_normalized_sendevent' for f in findings), (
            f"Canon-emitting set* must not flag RULE33b, got: {findings}"
        )

    def test_doset_emits_raw_normalized_fails(self):
        """
        doSet* emitting raw val in sendEvent must flag RULE33b.

        Non-vacuity contract: this test FAILS if SET_OR_DOSET_METHOD_RE is
        narrowed back to set*-only (removing the doSet prefix), because then the
        doSet*-named method falls outside the rule's scan scope entirely.
        Restoring the doSet prefix to the regex makes this test pass.
        """
        from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent
        findings = run_rule(check_rule33b_raw_normalized_sendevent, self.BAD_DOSET_EMITS_RAW)
        assert any(f['rule_id'] == 'RULE33b_raw_normalized_sendevent' for f in findings), (
            f"Expected RULE33b_raw_normalized_sendevent for doSet* emitting raw val, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE33b_raw_normalized_sendevent'), (
            f"RULE33b finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_doset_emits_canon_passes(self):
        """doSet* emitting truthy-canon-derived identifier must NOT flag RULE33b."""
        from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent
        findings = run_rule(check_rule33b_raw_normalized_sendevent, self.GOOD_DOSET_EMITS_CANON)
        assert not any(f['rule_id'] == 'RULE33b_raw_normalized_sendevent' for f in findings), (
            f"Canon-emitting doSet* must not flag RULE33b, got: {findings}"
        )

    def test_doset_strict_enum_gate_passes(self):
        """
        FanLib-shaped doSet* with strict in ["on","off"] gate and no truthy variants
        must NOT flag RULE33b — the _STRICT_GATE_RE exemption applies.
        """
        from lint_rules.bp25_case_sensitivity import check_rule33b_raw_normalized_sendevent
        findings = run_rule(check_rule33b_raw_normalized_sendevent, self.GOOD_DOSET_STRICT_GATE)
        assert not any(f['rule_id'] == 'RULE33b_raw_normalized_sendevent' for f in findings), (
            f"Strict-gate doSet* must not flag RULE33b, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE34 — BP14 poll persistence (VeSyncIntegration only)
# ---------------------------------------------------------------------------

class TestRule34BP14PollPersistence:
    """
    RULE34 (Bug Pattern #14): parent driver must use schedule()-based poll cron,
    not runIn() chains for updateDevices.
    """

    from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence as _rule

    GOOD = textwrap.dedent("""\
        def updateDevices() {
            ensurePollHealth()
            getChildDevices().each { dev -> /* poll */ }
        }
        private void setupPollSchedule(int interval) {
            unschedule("updateDevices")
            String cron = "0 */${interval} * * * ?"
            schedule(cron, "updateDevices")
        }
    """)

    BAD_RUNIN_UPDATEDEVICES = textwrap.dedent("""\
        def updateDevices() {
            getChildDevices().each { dev -> /* poll */ }
            runIn(60, "updateDevices")
        }
        private void setupPollSchedule(int interval) {
            schedule("0 */1 * * * ?", "updateDevices")
        }
    """)

    BAD_MISSING_SETUP = textwrap.dedent("""\
        def updateDevices() {
            schedule("0 */1 * * * ?", "updateDevices")
            getChildDevices().each { dev -> /* poll */ }
        }
        // setupPollSchedule missing
    """)

    BAD_MISSING_SCHEDULE = textwrap.dedent("""\
        def updateDevices() {
            runIn(60, "logDebugOff")
            getChildDevices().each { dev -> /* poll */ }
        }
        private void setupPollSchedule(int interval) {
            // forgot to call schedule()
        }
    """)

    def test_good_passes(self):
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        findings = run_rule(check_rule34_bp14_poll_persistence, self.GOOD, "VeSyncIntegration")
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_runin_updatedevices_fails(self):
        """runIn(N, 'updateDevices') is the known anti-pattern: FAIL."""
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        findings = run_rule(
            check_rule34_bp14_poll_persistence, self.BAD_RUNIN_UPDATEDEVICES, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE34_runin_updateDevices' for f in findings)
        assert any(f['severity'] == 'FAIL'
                   for f in findings if f['rule_id'] == 'RULE34_runin_updateDevices')

    def test_missing_setup_poll_schedule_fails(self):
        """setupPollSchedule() missing: FAIL."""
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        findings = run_rule(
            check_rule34_bp14_poll_persistence, self.BAD_MISSING_SETUP, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE34_missing_setupPollSchedule' for f in findings)

    def test_missing_schedule_call_fails(self):
        """No schedule() call anywhere: FAIL."""
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        findings = run_rule(
            check_rule34_bp14_poll_persistence, self.BAD_MISSING_SCHEDULE, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE34_missing_schedule_call' for f in findings)

    def test_exempt_runin_handlers_not_flagged(self):
        """runIn with exempted handlers (logDebugOff, initialize, etc.) must not flag."""
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        src = textwrap.dedent("""\
            def updated() {
                runIn(1800, "logDebugOff")
                runIn(15, "initialize")
                runIn(2, "getDevices")
            }
            private void setupPollSchedule(int interval) {
                schedule("0 */1 * * * ?", "updateDevices")
            }
        """)
        findings = run_rule(check_rule34_bp14_poll_persistence, src, "VeSyncIntegration")
        runin_fails = [f for f in findings if f['rule_id'] == 'RULE34_runin_updateDevices']
        assert runin_fails == [], (
            f"Exempted runIn handlers must not trigger RULE34_runin_updateDevices, got: {runin_fails}"
        )

    def test_not_checked_for_child_drivers(self):
        """Child drivers are out of scope: no findings even on bad patterns."""
        from lint_rules.bp14_poll_persistence import check_rule34_bp14_poll_persistence
        findings = run_rule(
            check_rule34_bp14_poll_persistence, self.BAD_RUNIN_UPDATEDEVICES, "LevoitVital200S"
        )
        assert findings == []


# ---------------------------------------------------------------------------
# RULE35 — BP17 poll health watchdog (VeSyncIntegration only)
# ---------------------------------------------------------------------------

class TestRule35BP17PollHealth:
    """
    RULE35 (Bug Pattern #17): ensurePollHealth() must be defined and called inside
    updateDevices() in VeSyncIntegration.groovy.
    """

    GOOD = textwrap.dedent("""\
        def updateDevices() {
            ensurePollHealth()
            getChildDevices().each { dev -> /* poll */ }
        }
        private void ensurePollHealth() {
            // tracks consecutiveEmpty + triggers getDevices() on threshold
        }
    """)

    BAD_MISSING_DEF = textwrap.dedent("""\
        def updateDevices() {
            ensurePollHealth()
            getChildDevices().each { dev -> /* poll */ }
        }
        // ensurePollHealth definition is missing
    """)

    BAD_NOT_CALLED = textwrap.dedent("""\
        def updateDevices() {
            getChildDevices().each { dev -> /* poll */ }
        }
        private void ensurePollHealth() {
            // defined but not called
        }
    """)

    def test_good_passes(self):
        from lint_rules.bp17_poll_health import check_rule35_bp17_poll_health
        findings = run_rule(check_rule35_bp17_poll_health, self.GOOD, "VeSyncIntegration")
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_missing_def_fails(self):
        """ensurePollHealth() not defined: FAIL."""
        from lint_rules.bp17_poll_health import check_rule35_bp17_poll_health
        findings = run_rule(check_rule35_bp17_poll_health, self.BAD_MISSING_DEF, "VeSyncIntegration")
        assert any(f['rule_id'] == 'RULE35_missing_ensurePollHealth_def' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE35_missing_ensurePollHealth_def')

    def test_not_called_in_updatedevices_fails(self):
        """ensurePollHealth() defined but not called in updateDevices(): FAIL."""
        from lint_rules.bp17_poll_health import check_rule35_bp17_poll_health
        findings = run_rule(check_rule35_bp17_poll_health, self.BAD_NOT_CALLED, "VeSyncIntegration")
        assert any(f['rule_id'] == 'RULE35_ensurePollHealth_not_called' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE35_ensurePollHealth_not_called')

    def test_not_checked_for_child_drivers(self):
        """Child drivers are out of scope."""
        from lint_rules.bp17_poll_health import check_rule35_bp17_poll_health
        findings = run_rule(check_rule35_bp17_poll_health, self.BAD_NOT_CALLED, "LevoitSuperior6000S")
        assert findings == []

    def test_return_type_in_signature_is_handled(self):
        """``def Boolean updateDevices()`` with next-line brace is correctly detected."""
        from lint_rules.bp17_poll_health import check_rule35_bp17_poll_health
        src = textwrap.dedent("""\
            def Boolean updateDevices()
            {
                ensurePollHealth()
                getChildDevices().each { dev -> /* poll */ }
            }
            private void ensurePollHealth() {
                // watchdog body
            }
        """)
        findings = run_rule(check_rule35_bp17_poll_health, src, "VeSyncIntegration")
        assert findings == [], (
            f"Expected no findings on 'def Boolean updateDevices()' form, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE36 — BP22 network circuit-breaker invariants (VeSyncIntegration only)
# ---------------------------------------------------------------------------

class TestRule36BP22NetworkBreaker:
    """
    RULE36 (Bug Pattern #22): dual network circuit-breaker state keys and helper
    must all be present in VeSyncIntegration.groovy.
    """

    GOOD = textwrap.dedent("""\
        def updateDevices() {
            if (state.networkUnreachableSince != null && !state.networkProbeInFlight) {
                emitNetworkWarnIfDue()
                return
            }
            state.networkProbeInFlight = false
        }
        private void emitNetworkWarnIfDue() {
            if (state.networkUnreachableSince == null) return
            // hourly warn re-surface
        }
        def sendBypassRequest(dev, Map payload) {
            if (state.networkUnreachableSince != null && !state.networkProbeInFlight) return null
        }
    """)

    BAD_MISSING_UNREACHABLE_SINCE = textwrap.dedent("""\
        def updateDevices() {
            // no network breaker state
            getChildDevices().each { dev -> /* poll */ }
        }
        private void emitNetworkWarnIfDue() { }
    """)

    BAD_MISSING_PROBE_IN_FLIGHT = textwrap.dedent("""\
        def updateDevices() {
            if (state.networkUnreachableSince != null) return
            emitNetworkWarnIfDue()
        }
        private void emitNetworkWarnIfDue() {
            if (state.networkUnreachableSince == null) return
        }
    """)

    BAD_MISSING_EMIT_DEF = textwrap.dedent("""\
        def updateDevices() {
            if (state.networkUnreachableSince != null && !state.networkProbeInFlight) return
        }
        // emitNetworkWarnIfDue missing
    """)

    def test_good_passes(self):
        from lint_rules.bp22_network_breaker import check_rule36_bp22_network_breaker
        findings = run_rule(check_rule36_bp22_network_breaker, self.GOOD, "VeSyncIntegration")
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_missing_unreachable_since_fails(self):
        """state.networkUnreachableSince not referenced: FAIL."""
        from lint_rules.bp22_network_breaker import check_rule36_bp22_network_breaker
        findings = run_rule(
            check_rule36_bp22_network_breaker, self.BAD_MISSING_UNREACHABLE_SINCE, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE36_missing_networkUnreachableSince' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE36_missing_networkUnreachableSince')

    def test_missing_probe_in_flight_fails(self):
        """state.networkProbeInFlight not referenced: FAIL."""
        from lint_rules.bp22_network_breaker import check_rule36_bp22_network_breaker
        findings = run_rule(
            check_rule36_bp22_network_breaker, self.BAD_MISSING_PROBE_IN_FLIGHT, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE36_missing_networkProbeInFlight' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE36_missing_networkProbeInFlight')

    def test_missing_emit_def_fails(self):
        """emitNetworkWarnIfDue() not defined: FAIL."""
        from lint_rules.bp22_network_breaker import check_rule36_bp22_network_breaker
        findings = run_rule(
            check_rule36_bp22_network_breaker, self.BAD_MISSING_EMIT_DEF, "VeSyncIntegration"
        )
        assert any(f['rule_id'] == 'RULE36_missing_emitNetworkWarnIfDue' for f in findings)
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE36_missing_emitNetworkWarnIfDue')

    def test_not_checked_for_child_drivers(self):
        """Child drivers are out of scope."""
        from lint_rules.bp22_network_breaker import check_rule36_bp22_network_breaker
        findings = run_rule(
            check_rule36_bp22_network_breaker, self.BAD_MISSING_EMIT_DEF, "LevoitSuperior6000S"
        )
        assert findings == []


# ---------------------------------------------------------------------------
# RULE37 — BP26 unsafe integer coercion in command parameters
# ---------------------------------------------------------------------------

class TestRule37BP26UnsafeIntCoercion:
    """
    RULE37 (Bug Pattern #26): set*/cycle* methods must not use bare ``as Integer``
    or ``.toInteger()`` on untyped command parameters.  These throw on non-numeric
    Rule Machine inputs before ``?:`` can rescue.  Use ``safeIntArg()`` instead.
    """

    from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion as _rule

    GOOD_SAFE_INT_ARG = textwrap.dedent("""\
        def setMistLevel(level) {
            if (!requireNotNull(level, "setMistLevel")) return
            Integer lvl = safeIntArg(level, 0)
            if (lvl <= 0) { off(); return }
            Integer clamped = Math.max(1, Math.min(9, lvl))
            hubBypass("setVirtualLevel", [level: clamped], "setVirtualLevel(${clamped})")
        }
    """)

    GOOD_TYPED_PARAM = textwrap.dedent("""\
        def setMistLevel(Integer level) {
            Integer lvl = (level as Integer) ?: 0
            hubBypass("setVirtualLevel", [level: lvl], "setVirtualLevel(${lvl})")
        }
    """)

    BAD_AS_INTEGER = textwrap.dedent("""\
        def setMistLevel(level) {
            Integer lvl = (level as Integer) ?: 0
            if (lvl <= 0) { off(); return }
            hubBypass("setVirtualLevel", [level: lvl], "setVirtualLevel(${lvl})")
        }
    """)

    BAD_TO_INTEGER = textwrap.dedent("""\
        def setFanSpeed(speed) {
            Integer spd = speed.toInteger()
            hubBypass("setLevel", [manualSpeedLevel: spd], "setLevel(${spd})")
        }
    """)

    BAD_AS_INT = textwrap.dedent("""\
        def setTargetHumidity(percent) {
            Integer p = (percent as int)
            hubBypass("setTargetHumidity", [targetHumidity: p], "setTarget(${p})")
        }
    """)

    def test_safe_int_arg_passes(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_SAFE_INT_ARG)
        assert findings == [], f"safeIntArg usage must not flag, got: {findings}"

    def test_typed_param_passes(self):
        """Typed parameter (Integer level) is exempt — sandbox enforces type at dispatch."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_TYPED_PARAM)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Typed param must not flag RULE37, got: {findings}"
        )

    def test_as_integer_on_param_fails(self):
        """Bare ``(level as Integer)`` on raw command param must flag RULE37 with severity FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_AS_INTEGER)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for (level as Integer), got: {findings}"
        )
        # Regression guard: missing severity key is a dead-gate — verify it's present and FAIL.
        assert any(f.get('severity') == 'FAIL' for f in findings if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_to_integer_on_param_fails(self):
        """``.toInteger()`` on raw command param must flag RULE37 with severity FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_TO_INTEGER)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for .toInteger(), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_as_int_on_param_fails(self):
        """Bare ``(percent as int)`` on raw command param must flag RULE37 with severity FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_AS_INT)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for (percent as int), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_exemption_suppresses_finding(self):
        """Config-level exemption must suppress the finding."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        path = make_fake_path("TestDriver.groovy")
        file_rel = str(path.relative_to(REPO_ROOT)).replace('\\', '/')
        config = {
            'bp26_unsafe_int_coercion_exemptions': [
                {'file': file_rel, 'method': 'setMistLevel', 'rationale': 'test exemption'}
            ]
        }
        findings = run_rule(
            check_rule37_unsafe_int_coercion, self.BAD_AS_INTEGER, config=config
        )
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Exempted method must not flag RULE37, got: {findings}"
        )

    # B2b regression pin: bare unparenthesized `seconds as Integer` must also flag RULE37.
    # This is the TowerFan:270 shape that the original AS_INTEGER_RE (requiring parens)
    # missed — the false-negative that B2b closes.
    BAD_BARE_CAST = textwrap.dedent("""\
        def setTimer(seconds) {
            if (!requireNotNull(seconds, "setTimer")) return
            int secs = seconds as Integer
            if (secs <= 0) { cancelTimer(); return }
        }
    """)

    def test_bare_unparenthesized_as_integer_fails(self):
        """Bare ``seconds as Integer`` (no parentheses) must flag RULE37 — TowerFan:270 shape."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_BARE_CAST)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for bare unparenthesized 'seconds as Integer', "
            f"got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL'; got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE37 extension — BP26 coercion-expression in safeIntArg fallback position
# ---------------------------------------------------------------------------

class TestRule37BP26SafeIntArgFallbackCoercion:
    """
    RULE37 extension: a coercion expression (``as Integer`` / ``as int`` /
    ``.toInteger()``) used as the fallback argument inside a ``safeIntArg()``
    call is a BP26 violation.

    safeIntArg's try/catch protects its OWN evaluation — not the expressions
    passed as its arguments.  A fallback like
    ``safeIntArg(x, (state.y ?: 800) as Integer)`` evaluates the cast BEFORE
    the call, so a non-numeric ``state.y`` still throws NumberFormatException
    that the sandbox swallows silently.

    Correct form: ``safeIntArg(x, safeIntArg(state.y, 800))`` — the inner call
    guards the fallback expression.  Literal fallbacks (``safeIntArg(x, 800)``)
    are safe as-is.

    Dead-gate severity assertion: the finding MUST carry ``severity='FAIL'``
    to block ``lint --strict``.  A missing or wrong severity key produces a
    vacuous guard: the test passes even when the rule emits findings that would
    not gate the CI run, making the test appear green while the enforcement is
    absent.
    """

    from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion as _rule

    # Good: nested safeIntArg guards the fallback — correct form, must NOT flag.
    GOOD_NESTED = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            if (!requireNotNull(mode, "setAutoMode")) return
            Integer sz = safeIntArg(roomSize, safeIntArg(state.room_size, 800))
            sz = Math.max(1, sz)
        }
    """)

    # Good: literal fallback — no cast at all, must NOT flag.
    GOOD_LITERAL = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(roomSize, 800)
        }
    """)

    # Bad: coercion-expression as fallback — must flag RULE37 with severity FAIL.
    BAD_FALLBACK_AS_INTEGER = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(roomSize, (state.room_size ?: 800) as Integer)
        }
    """)

    def test_nested_safeintarg_fallback_passes(self):
        """Nested safeIntArg() as fallback must NOT flag — the inner call is the guard."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_NESTED)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Nested safeIntArg fallback must not flag RULE37, got: {findings}"
        )

    def test_literal_fallback_passes(self):
        """Literal constant fallback must NOT flag — no coercion at all."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_LITERAL)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Literal fallback must not flag RULE37, got: {findings}"
        )

    def test_coercion_expression_fallback_fails(self):
        """
        ``safeIntArg(x, (expr) as Integer)`` must flag RULE37 with severity FAIL.

        Regression guard: proves the extension closes the gap left by the original
        RULE37 implementation (which bailed out on any ``safeIntArg`` presence).
        This test FAILS on pre-extension code and PASSES on the extended rule,
        making it a valid empirical both-ways proof checkpoint.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_FALLBACK_AS_INTEGER)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for coercion-expression fallback, got: {findings}"
        )
        # Dead-gate severity assertion: missing severity key is a vacuous guard.
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    # ---- Style-variation regression guards ----
    # Each shape below was historically NOT flagged by SAFEINTARG_COERCION_FALLBACK_RE
    # and is a plausible authoring form. The regex must catch every shape that lets
    # an unsafe coercion ride inside a safeIntArg() fallback argument: any first-arg
    # form (identifier, dotted chain, optional-chain, bracket access, method call)
    # paired with any throwing coercion form (as Integer/int/Long/long, .toInteger(),
    # Integer.parseInt, Long.parseLong) in the fallback position.

    # Method-call first arg + coercion fallback — must flag.
    BAD_METHOD_CALL_FIRST_ARG = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(getFanSpeed(), (state.room_size ?: 800) as Integer)
        }
    """)

    # Bracket-access first arg + coercion fallback — must flag.
    BAD_BRACKET_ACCESS_FIRST_ARG = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(state.list[0], (state.room_size ?: 800) as Integer)
        }
    """)

    # Optional-chain first arg + coercion fallback — must flag.
    BAD_OPTIONAL_CHAIN_FIRST_ARG = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(state.config?.size, (state.room_size ?: 800) as Integer)
        }
    """)

    # `as Long` fallback — must flag (same throw-on-non-numeric shape as `as Integer`).
    BAD_FALLBACK_AS_LONG = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Long sz = safeIntArg(roomSize, (state.room_size ?: 800L) as Long)
        }
    """)

    # `as long` lowercase fallback — must flag.
    BAD_FALLBACK_AS_LONG_LOWERCASE = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            long sz = safeIntArg(roomSize, (state.room_size ?: 800L) as long)
        }
    """)

    # `Integer.parseInt(...)` fallback — must flag.
    BAD_FALLBACK_PARSEINT = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(roomSize, Integer.parseInt(state.room_size_str))
        }
    """)

    # `Long.parseLong(...)` fallback — must flag.
    BAD_FALLBACK_PARSELONG = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Long sz = safeIntArg(roomSize, Long.parseLong(state.room_size_str))
        }
    """)

    # Good: method-call first arg with NESTED safeIntArg fallback — must NOT flag.
    GOOD_METHOD_CALL_FIRST_ARG_NESTED = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(getFanSpeed(), safeIntArg(state.room_size, 800))
        }
    """)

    # Good: bracket-access first arg with literal fallback — must NOT flag.
    GOOD_BRACKET_FIRST_ARG_LITERAL = textwrap.dedent("""\
        def setAutoMode(mode, roomSize) {
            Integer sz = safeIntArg(state.list[0], 800)
        }
    """)

    def test_method_call_first_arg_fallback_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_METHOD_CALL_FIRST_ARG)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Method-call first arg with coercion fallback must flag, got: {findings}"
        )

    def test_bracket_access_first_arg_fallback_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_BRACKET_ACCESS_FIRST_ARG)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Bracket-access first arg with coercion fallback must flag, got: {findings}"
        )

    def test_optional_chain_first_arg_fallback_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_OPTIONAL_CHAIN_FIRST_ARG)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Optional-chain first arg with coercion fallback must flag, got: {findings}"
        )

    def test_fallback_as_long_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_FALLBACK_AS_LONG)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"`as Long` fallback must flag (same throw shape as `as Integer`), got: {findings}"
        )

    def test_fallback_as_long_lowercase_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_FALLBACK_AS_LONG_LOWERCASE)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"`as long` lowercase fallback must flag, got: {findings}"
        )

    def test_fallback_parseint_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_FALLBACK_PARSEINT)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Integer.parseInt(...) fallback must flag, got: {findings}"
        )

    def test_fallback_parselong_fails(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_FALLBACK_PARSELONG)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Long.parseLong(...) fallback must flag, got: {findings}"
        )

    def test_method_call_first_arg_with_nested_safeintarg_passes(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_METHOD_CALL_FIRST_ARG_NESTED)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Method-call first arg with nested safeIntArg fallback must NOT flag, got: {findings}"
        )

    def test_bracket_first_arg_with_literal_passes(self):
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_BRACKET_FIRST_ARG_LITERAL)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Bracket-access first arg with literal fallback must NOT flag, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE37 extension — BP26 relational-comparison implicit coercion
# ---------------------------------------------------------------------------

class TestRule37BP26RelationalComparison:
    """
    RULE37 extension: a relational comparison (``<``, ``>``, ``<=``, ``>=``)
    between an untyped command parameter and a numeric literal is a BP26
    violation.  Groovy implicitly coerces the parameter to a number for the
    comparison; on a non-numeric input (e.g. ``""`` from a blank Rule Machine
    slot) it throws ``GroovyCastException`` before the comparison executes.
    The sandbox swallows the exception silently.

    This shape is distinct from the explicit ``as Integer`` / ``.toInteger()``
    forms and requires a separate regex branch in the rule.

    Dead-gate severity assertion: the finding MUST carry ``severity='FAIL'``
    to block ``lint --strict``.

    Non-vacuity contract: ``test_comparison_on_untyped_param_fails`` FAILS
    when the RELATIONAL_RE branch is removed from the rule and PASSES with it
    present.  Removing the ``else`` branch that calls RELATIONAL_RE makes this
    test raise AssertionError; the branch's presence is what makes this test pass.
    """

    from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion as _rule

    # BAD: untyped param compared directly with a numeric literal — must flag.
    BAD_RELATIONAL = textwrap.dedent("""\
        def setLevel(level) {
            if (level == null) { logWarn "null"; return }
            if (level < 10) { setNightLight("off") }
            else if (level > 75) { setNightLight("on") }
            else setNightLight("dim")
        }
    """)

    # GOOD: param coerced through safeIntArg first — comparison is on the safe local.
    GOOD_SAFE_LOCAL = textwrap.dedent("""\
        def setLevel(level) {
            if (!requireNotNull(level, "setLevel")) return
            Integer pct = safeIntArg(level, 0, 0, 100)
            if (pct < 10) { setNightLight("off") }
            else if (pct > 75) { setNightLight("on") }
            else setNightLight("dim")
        }
    """)

    # GOOD: typed param — Hubitat sandbox enforces type at dispatch, comparison is safe.
    GOOD_TYPED_PARAM = textwrap.dedent("""\
        def setLevel(Integer level) {
            if (level < 10) { setNightLight("off") }
            else if (level > 75) { setNightLight("on") }
        }
    """)

    # GOOD: comparison on state.x — state fields are NOT command parameters; must NOT flag.
    GOOD_STATE_COMPARISON = textwrap.dedent("""\
        def setMode(mode) {
            if (!requireNotNull(mode, "setMode")) return
            if (state.speed < 3) { logDebug "low" }
        }
    """)

    def test_comparison_on_untyped_param_fails(self):
        """
        Relational comparison on untyped command param must flag RULE37 with severity FAIL.

        Non-vacuity: this test FAILS when the RELATIONAL_RE branch of the rule is removed
        and PASSES when the branch is present.  Removing the ``else`` block that iterates
        RELATIONAL_RE from ``check_rule37_unsafe_int_coercion`` causes the ``assert any(...)``
        call below to raise AssertionError — the finding list is empty without that branch.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_RELATIONAL)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for relational comparison on untyped param, "
            f"got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_safe_local_after_safeintarg_passes(self):
        """safeIntArg-guarded comparison on typed local must NOT flag."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_SAFE_LOCAL)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"safeIntArg-guarded comparison must not flag RULE37, got: {findings}"
        )

    def test_typed_param_comparison_passes(self):
        """Typed parameter (Integer level) is exempt — sandbox enforces type at dispatch."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_TYPED_PARAM)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Typed param comparison must not flag RULE37, got: {findings}"
        )

    def test_state_field_comparison_passes(self):
        """Comparison on state.x (not a param) must NOT flag RULE37."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_STATE_COMPARISON)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"state.field comparison must not flag RULE37, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE40 — BP28 level/mist setter safeIntArg(param,0) -> off() ambiguity
# ---------------------------------------------------------------------------

class TestRule40BP28LevelOffAmbiguity:
    """
    RULE40 (Bug Pattern #28): a set* method that assigns a local from
    ``safeIntArg(<param>, 0)`` and routes it into a numeric-threshold branch
    (``<= 0`` / ``== 0`` / ``< <int-literal>``) whose body calls an off-form
    (``off()`` OR ``set*("off")``), without a ``parseLevelOrNull`` null-ignore
    guard, silently turns the device (or a sub-feature) OFF on non-numeric input.
    The fix uses ``parseLevelOrNull``.
    """

    from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity as _rule

    # MUST-NOT-CATCH: the fixed shape (parseLevelOrNull guard present).
    GOOD_PARSE_LEVEL_OR_NULL = textwrap.dedent("""\
        def setMistLevel(level) {
            if (!requireNotNull(level, "setMistLevel")) return
            Integer lvl = parseLevelOrNull(level)
            if (lvl == null) { logWarn "setMistLevel: ignoring non-numeric value '${level}'"; return }
            if (lvl <= 0) { off(); return }
            Integer clamped = Math.max(1, Math.min(9, lvl))
            ensureSwitchOn()
            hubBypass("setVirtualLevel", [level: clamped], "setVirtualLevel(${clamped})")
        }
    """)

    # MUST-NOT-CATCH: setLevel via the 4-arg clamp overload, fixed with parseLevelOrNull.
    GOOD_PARSE_LEVEL_CLAMP = textwrap.dedent("""\
        def setLevel(val) {
            Integer pct = parseLevelOrNull(val)
            if (pct == null) { logWarn "setLevel: ignoring non-numeric value '${val}'"; return }
            pct = Math.max(0, Math.min(100, pct))
            if (pct == 0) { off(); return }
            ensureSwitchOn()
            sendLevel(pct)
        }
    """)

    # MUST-NOT-CATCH: safeIntArg(param,0) but NO off()-on-zero branch (setTimer: 0 = no timer).
    GOOD_SAFEINTARG_NO_OFF = textwrap.dedent("""\
        def setTimer(seconds) {
            int secs = safeIntArg(seconds, 0)
            if (secs <= 0) { delTimer(); return }
            hubBypass("addTimer", [clkSec: secs], "addTimer(${secs})")
        }
    """)

    # MUST-NOT-CATCH: off()-on-zero but the zero comes from a NON-param source
    # (computed internal value, never raw user garbage).
    GOOD_OFF_FROM_NON_PARAM = textwrap.dedent("""\
        def setSomething(arg) {
            Integer derived = computeBand(arg)
            if (derived == 0) { off(); return }
            hubBypass("x", [v: derived], "x(${derived})")
        }
    """)

    # MUST-CATCH: the OLD ambiguous shape — safeIntArg(level,0) -> if(lvl<=0){off()}.
    BAD_SAFEINTARG_OFF = textwrap.dedent("""\
        def setMistLevel(level) {
            if (!requireNotNull(level, "setMistLevel")) return
            Integer lvl = safeIntArg(level, 0)
            if (lvl <= 0) { off(); return }
            Integer clamped = Math.max(1, Math.min(9, lvl))
            ensureSwitchOn()
            hubBypass("setVirtualLevel", [level: clamped], "setVirtualLevel(${clamped})")
        }
    """)

    # MUST-CATCH: setLevel with safeIntArg 4-arg clamp -> if(pct==0){off()}.
    BAD_SAFEINTARG_CLAMP_OFF = textwrap.dedent("""\
        def setLevel(val) {
            Integer pct = safeIntArg(val, 0, 0, 100)
            if (pct == 0) { off(); return }
            ensureSwitchOn()
            sendLevel(pct)
        }
    """)

    # MUST-CATCH: Core 200S Light shape — safeIntArg(level,0,0,100) -> if(pct<10){setNightLight("off")}.
    # The off-form is set*("off"), not bare off(); the threshold is `< N`, not `<= 0`. RULE40 must
    # catch this broadened off-form / threshold pair (the blind spot QA flagged).
    BAD_SETNIGHTLIGHT_OFF = textwrap.dedent("""\
        def setLevel(level) {
            if (!requireNotNull(level, "setLevel")) return
            Integer pct = safeIntArg(level, 0, 0, 100)
            if (pct < 10) { setNightLight("off") }
            else if (pct > 75) { setNightLight("on") }
            else setNightLight("dim")
        }
    """)

    # MUST-NOT-CATCH: a safeIntArg-fed `< N` branch whose body does NOT call an off-form.
    # Proves the four-way conjunction gates correctly — fallback-0 + `< N` threshold alone
    # is NOT enough; condition (iii) (off-form in branch body) must also hold.
    GOOD_SAFEINTARG_LT_NO_OFFFORM = textwrap.dedent("""\
        def setBrightness(level) {
            Integer pct = safeIntArg(level, 0)
            if (pct < 10) { pct = 10 }
            hubBypass("setBrightness", [brightness: pct], "setBrightness(${pct})")
        }
    """)

    def test_parse_level_or_null_passes(self):
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.GOOD_PARSE_LEVEL_OR_NULL)
        assert not any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"parseLevelOrNull guard must not flag RULE40, got: {findings}"
        )

    def test_parse_level_clamp_passes(self):
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.GOOD_PARSE_LEVEL_CLAMP)
        assert not any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"parseLevelOrNull clamp form must not flag RULE40, got: {findings}"
        )

    def test_safeintarg_without_off_passes(self):
        """safeIntArg(param,0) with no off()-on-zero branch is out of scope."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.GOOD_SAFEINTARG_NO_OFF)
        assert not any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"safeIntArg without off()-on-zero must not flag RULE40, got: {findings}"
        )

    def test_off_from_non_param_passes(self):
        """off()-on-zero whose zero is a computed value (not safeIntArg(param,0)) is out of scope."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.GOOD_OFF_FROM_NON_PARAM)
        assert not any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"off() from non-param value must not flag RULE40, got: {findings}"
        )

    def test_safeintarg_off_fails(self):
        """OLD shape: safeIntArg(level,0) -> if(lvl<=0){off()} must flag RULE40 with FAIL."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.BAD_SAFEINTARG_OFF)
        assert any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"Expected RULE40_level_off_ambiguity for safeIntArg->off shape, got: {findings}"
        )
        # Regression guard: missing severity key is a dead-gate — verify present and FAIL.
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE40_level_off_ambiguity'), (
            f"RULE40 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_safeintarg_clamp_off_fails(self):
        """OLD shape: safeIntArg(val,0,0,100) -> if(pct==0){off()} must flag RULE40."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.BAD_SAFEINTARG_CLAMP_OFF)
        assert any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"Expected RULE40_level_off_ambiguity for safeIntArg clamp->off shape, got: {findings}"
        )

    def test_setnightlight_off_form_fails(self):
        """Core 200S Light shape: safeIntArg(level,0,0,100) -> if(pct<10){setNightLight("off")}
        must flag RULE40 — the set*("off") off-form + `< N` threshold blind spot."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.BAD_SETNIGHTLIGHT_OFF)
        assert any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"Expected RULE40_level_off_ambiguity for setNightLight('off') off-form, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE40_level_off_ambiguity'), (
            f"RULE40 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_safeintarg_lt_without_offform_passes(self):
        """A safeIntArg-fed `< N` branch whose body does NOT call an off-form must NOT flag —
        proves the four-way conjunction gates (condition iii: off-form in branch body)."""
        from lint_rules.bp28_level_off_ambiguity import check_rule40_level_off_ambiguity
        findings = run_rule(check_rule40_level_off_ambiguity, self.GOOD_SAFEINTARG_LT_NO_OFFFORM)
        assert not any(f['rule_id'] == 'RULE40_level_off_ambiguity' for f in findings), (
            f"safeIntArg-fed `< N` clamp without off-form must not flag RULE40, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE44 bp6_speed_level_power_gate — active-level emits must be power-gated
# ---------------------------------------------------------------------------

class TestRule44BP6PowerGate:
    """
    RULE44 (Bug Pattern #6): PER-EMIT power-gating of active-level attributes (mistLevel /
    warmMistLevel / warmMistEnabled / speed / fanSpeed) in status-parse methods AND helpers.
    Each active-level emit must be individually gated (clampOffLevel on the value, a
    gated-local reference resolved by nearest-preceding assignment, or enclosure in a
    power-gated if-block). Scope = applyStatus / update(status…) / apply* helpers; write-path
    methods (set*/send*/handle*/on/off/configureOnState/…) are out of scope. Setpoint attrs
    (virtualLevel / level) are never flagged. Comments (// and /* */) and string literals are
    stripped string-literal-aware before the scan.
    """

    from lint_rules.bp6_speed_level_power_gate import check_rule44_bp6_power_gate as _rule

    # MUST-NOT-CATCH: applyStatus routes the active mist level through clampOffLevel.
    GOOD_CLAMP_HELPER = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = (r.enabled as Integer) == 1
            Integer mistVirtual = r.mist_virtual_level as Integer
            mistVirtual = clampOffLevel(mistVirtual, powerOn)
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
        }
    """)

    # MUST-NOT-CATCH: Core speed gated behind a !status.result.enabled branch (no helper).
    GOOD_ENABLED_BRANCH = textwrap.dedent("""\
        def update(status, nightLight) {
            if (!status.result.enabled) {
                device.sendEvent(name: "speed", value: "off")
            } else {
                device.sendEvent(name: "speed", value: mapIntegerToSpeed(status.result.level))
            }
        }
    """)

    # MUST-NOT-CATCH: applyStatus emits only the SETPOINT attributes (virtualLevel/level).
    # These intentionally retain their value while off and are NOT in the active allowlist.
    GOOD_SETPOINT_ONLY = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            if (r.virtualLevel != null) {
                Integer vl = r.virtualLevel as Integer
                device.sendEvent(name:"virtualLevel", value: vl)
                device.sendEvent(name:"level", value: percentFromLevel(vl))
            }
        }
    """)

    # MUST-NOT-CATCH: a write-path setter emitting speed ungated is out of scope (the emit
    # reflects the command just sent, not a poll of a possibly-off device).
    GOOD_WRITE_PATH_SETTER = textwrap.dedent("""\
        def setSpeed(spd) {
            String s = (spd as String).toLowerCase()
            ensureSwitchOn()
            hubBypass("setLevel", [manualSpeedLevel: mapSpeedToInteger(s)], "setLevel")
            device.sendEvent(name:"speed", value: s)
        }
    """)

    # MUST-NOT-CATCH: an unrelated `updateFirmware(x)` (or `updateDisplay`, `update()` self-fetch)
    # is NOT a status-parse entry point — the first-param `status` anchor must keep it out of scope
    # even if it emits an active-allowlist attr.
    GOOD_UPDATE_FIRMWARE = textwrap.dedent("""\
        def updateFirmware(x) {
            // not a status poll — must not be scanned as the status-parse path
            device.sendEvent(name:"speed", value: x)
        }
    """)

    # MUST-CATCH: applyStatus emits mistLevel with NO power gate (the BP6 bug).
    BAD_UNGATED_MIST = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = (r.enabled as Integer) == 1
            Integer mistVirtual = r.mist_virtual_level as Integer
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
        }
    """)

    # MUST-CATCH: update() emits speed from a mode switch with no off-case / no gate.
    BAD_UNGATED_SPEED = textwrap.dedent("""\
        def update(status, nightLight) {
            state.mode = status.result.mode
            switch(state.mode) {
                case "manual": device.sendEvent(name: "speed", value: mapIntegerToSpeed(status.result.level)); break
                case "sleep":  device.sendEvent(name: "speed", value: "on"); break
            }
        }
    """)

    # MUST-CATCH: applyStatus emits fanSpeed (purifier active speed) ungated.
    BAD_UNGATED_FANSPEED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer fanSpeedRaw = r.fanSpeedLevel as Integer
            if (fanSpeedRaw != null) device.sendEvent(name:"fanSpeed", value: fanSpeedRaw)
        }
    """)

    def test_clamp_helper_passes(self):
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_CLAMP_HELPER)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"clampOffLevel-gated body must not flag RULE44, got: {findings}"
        )

    def test_enabled_branch_passes(self):
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_ENABLED_BRANCH)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"!status.result.enabled-gated speed must not flag RULE44, got: {findings}"
        )

    def test_setpoint_only_passes(self):
        """virtualLevel/level are setpoints, not in the active allowlist — never flagged."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_SETPOINT_ONLY)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"setpoint-only emit must not flag RULE44, got: {findings}"
        )

    def test_write_path_setter_passes(self):
        """A set* command emitting speed ungated is out of scope (not a status-parse body)."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_WRITE_PATH_SETTER)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"write-path setter must not flag RULE44, got: {findings}"
        )

    def test_update_firmware_not_scanned(self):
        """updateFirmware/updateDisplay/update() are not status-parse entry points — the
        first-param `status` anchor must keep them out of scope even if they emit an active attr."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_UPDATE_FIRMWARE)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"updateFirmware (non-status method) must not flag RULE44, got: {findings}"
        )

    def test_ungated_mist_fails(self):
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_UNGATED_MIST)
        assert any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"Expected RULE44 for ungated mistLevel emit, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE44_bp6_power_gate'), (
            f"RULE44 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_ungated_speed_fails(self):
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_UNGATED_SPEED)
        assert any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"Expected RULE44 for ungated speed emit, got: {findings}"
        )

    def test_ungated_fanspeed_fails(self):
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_UNGATED_FANSPEED)
        assert any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"Expected RULE44 for ungated fanSpeed emit, got: {findings}"
        )

    # -------------------------------------------------------------------------
    # FIX #3 — PER-EMIT (not method-level): a body that gates ONE active emit but emits a
    # SECOND active attr ungated must be flagged on the second emit. (Method-level "any
    # gating token anywhere" green-lit the LV600S warm-fallback regression.)
    # -------------------------------------------------------------------------

    # MUST-CATCH: mistLevel is clampOffLevel'd, but warmMistEnabled is emitted ungated in
    # the warm-fallback branch (the exact LV600S:409 shape with `powerOn &&` removed).
    BAD_PER_EMIT_SECOND_UNGATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            Integer mistVirtual = clampOffLevel(r.mist_virtual_level as Integer, powerOn)
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
            if (r.warm_enabled != null) {
                boolean warmOn = asBool(r.warm_enabled)
                device.sendEvent(name:"warmMistEnabled", value: warmOn ? "on" : "off")
            }
        }
    """)

    # MUST-NOT-CATCH: the REAL LV600S warm-fallback — warmMistEnabled gated via
    # `warmOn = powerOn && asBool(...)`, sibling warm_level branch gates via the clamped
    # warmLvl chain. Both warmMistEnabled emits are individually gated.
    GOOD_WARM_FALLBACK = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            Integer mistVirtual = clampOffLevel(r.mist_virtual_level as Integer, powerOn)
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
            Integer warmLvl = null
            if (r.warm_level != null) {
                warmLvl = clampOffLevel(r.warm_level as Integer, powerOn)
                boolean warmOn = (warmLvl > 0)
                String warmOnStr = warmOn ? "on" : "off"
                device.sendEvent(name:"warmMistLevel", value: warmLvl)
                device.sendEvent(name:"warmMistEnabled", value: warmOnStr)
            } else if (r.warm_enabled != null) {
                boolean warmOn = powerOn && asBool(r.warm_enabled)
                device.sendEvent(name:"warmMistEnabled", value: warmOn ? "on" : "off")
            }
        }
    """)

    # MUST-NOT-CATCH: the Core per-mode speed shape — every speed emit is inside the
    # `if (!enabled) { speed=off } else { switch(mode) … }` structure.
    GOOD_PER_MODE_SPEED = textwrap.dedent("""\
        def update(status, nightLight) {
            boolean enabled = asBool(status.result.enabled)
            if (!enabled) {
                device.sendEvent(name: "speed", value: "off")
            } else {
                switch(state.mode) {
                    case "manual": device.sendEvent(name: "speed", value: mapIntegerToSpeed(status.result.level)); break
                    case "sleep":  device.sendEvent(name: "speed", value: "on"); break
                }
            }
        }
    """)

    # -------------------------------------------------------------------------
    # FIX #4 — status-parse HELPER methods (apply*) are scanned, not just applyStatus/update.
    # -------------------------------------------------------------------------

    # MUST-NOT-CATCH: the real FanLib applyFanCommonHead — speed emits inside if(!powerOn)/else.
    GOOD_FAN_HELPER_GATED = textwrap.dedent("""\
        private Map applyFanCommonHead(Map r) {
            boolean powerOn = asBool(r.powerSwitch)
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
            Integer activeSpeed = (r.fanSpeedLevel ?: r.manualSpeedLevel ?: 1) as Integer
            if (!powerOn) {
                device.sendEvent(name:"speed", value:"off")
            } else {
                String speedEnum = levelToFanControlEnum(activeSpeed)
                device.sendEvent(name:"speed", value: speedEnum)
            }
            return [powerOn: powerOn]
        }
    """)

    # MUST-CATCH: an apply* helper that emits speed UNGATED (the FanLib vacuous-pass regression).
    BAD_FAN_HELPER_UNGATED = textwrap.dedent("""\
        private Map applyFanCommonHead(Map r) {
            boolean powerOn = asBool(r.powerSwitch)
            Integer activeSpeed = (r.fanSpeedLevel ?: 1) as Integer
            String speedEnum = levelToFanControlEnum(activeSpeed)
            device.sendEvent(name:"speed", value: speedEnum)
            return [powerOn: powerOn]
        }
    """)

    # MUST-NOT-CATCH: a write-path helper (NOT apply*) that emits speed after a command it
    # just issued — sendLevel / configureOnState shape. Out of scope (not a poll).
    GOOD_WRITE_PATH_HELPER = textwrap.dedent("""\
        private boolean sendLevel(Integer level) {
            def resp = hubBypass("setLevel", [manualSpeedLevel: level], "setLevel")
            if (httpOk(resp)) {
                String enumVal = levelToFanControlEnum(level)
                device.sendEvent(name:"speed", value: enumVal)
                return true
            }
            return false
        }
    """)

    GOOD_CONFIGURE_ON_STATE = textwrap.dedent("""\
        def configureOnState() {
            if (device.currentValue("switch") != "on") return
            def targetSpeed = state.speed ?: "low"
            device.sendEvent(name: "speed", value: targetSpeed)
        }
    """)

    # -------------------------------------------------------------------------
    # FIX #10 — comment/string-literal stripping.
    # -------------------------------------------------------------------------

    # MUST-CATCH: the ONLY gating token is inside a /* */ block comment — must NOT gate.
    BAD_GATE_IN_BLOCK_COMMENT = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            /* clampOffLevel(x, powerOn) -- mentioned only in a comment, does not gate */
            Integer mistVirtual = r.mist_virtual_level as Integer
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
        }
    """)

    # MUST-NOT-CATCH: a `//` inside a string co-located with a REAL gating token — the
    # string's `//` must not truncate the line and hide the real clampOffLevel.
    GOOD_STRING_WITH_SLASHES = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            logDebug("source url http://vesync.example/path")
            Integer mistVirtual = clampOffLevel(r.mist_virtual_level as Integer, asBool(r.enabled))
            if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)
        }
    """)

    def test_per_emit_second_ungated_fails(self):
        """FIX #3: a body that clamps mistLevel but emits warmMistEnabled ungated in the
        warm-fallback branch must be flagged on the SECOND emit (per-emit, not method-level)."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_PER_EMIT_SECOND_UNGATED)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE44_bp6_power_gate']
        assert rule_findings, f"Expected RULE44 for the ungated warmMistEnabled emit, got: {findings}"
        assert any('warmMistEnabled' in f['title'] for f in rule_findings), (
            f"RULE44 must flag the warmMistEnabled emit specifically, got: {rule_findings}"
        )
        assert all(f['severity'] == 'FAIL' for f in rule_findings)

    def test_warm_fallback_gated_passes(self):
        """FIX #3 must-not-catch: the real LV600S warm-fallback (powerOn && asBool, plus the
        clamped-warmLvl chain) is fully per-emit gated."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_WARM_FALLBACK)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"real warm-fallback must not flag RULE44, got: {findings}"
        )

    def test_per_mode_speed_gated_passes(self):
        """FIX #3 must-not-catch: Core per-mode speed inside if(!enabled){…}else{switch…}."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_PER_MODE_SPEED)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"Core per-mode speed must not flag RULE44, got: {findings}"
        )

    def test_fan_helper_gated_passes(self):
        """FIX #4 must-not-catch: applyFanCommonHead (a helper) with if(!powerOn)/else speed."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_FAN_HELPER_GATED)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"gated apply* helper must not flag RULE44, got: {findings}"
        )

    def test_fan_helper_ungated_fails(self):
        """FIX #4 must-catch: an apply* helper that emits speed ungated is now scanned
        (previously the Fan family passed VACUOUSLY because helpers weren't scanned)."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_FAN_HELPER_UNGATED)
        assert any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"Expected RULE44 for ungated apply* helper, got: {findings}"
        )

    def test_write_path_send_helper_passes(self):
        """FIX #4 must-not-catch: sendLevel (write-path helper, not apply*) is out of scope."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_WRITE_PATH_HELPER)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"write-path sendLevel helper must not flag RULE44, got: {findings}"
        )

    def test_configure_on_state_passes(self):
        """FIX #4 must-not-catch: configureOnState (post-power-on write-path config) is out
        of scope — not apply*/applyStatus/update."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_CONFIGURE_ON_STATE)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"configureOnState must not flag RULE44, got: {findings}"
        )

    def test_gate_in_block_comment_fails(self):
        """FIX #10 must-catch: a gating token present ONLY inside a /* */ block comment must
        not gate the ungated mistLevel emit."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.BAD_GATE_IN_BLOCK_COMMENT)
        assert any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"gating token in a block comment must not gate; expected RULE44, got: {findings}"
        )

    def test_string_with_slashes_passes(self):
        """FIX #10 must-not-catch: a `//` inside a string must not truncate the line and hide
        the real clampOffLevel gating the emit."""
        findings = run_rule(TestRule44BP6PowerGate._rule, self.GOOD_STRING_WITH_SLASHES)
        assert not any(f['rule_id'] == 'RULE44_bp6_power_gate' for f in findings), (
            f"string-with-// must not hide the real gate; expected no RULE44, got: {findings}"
        )


class TestRule44BP6ParserRobustness:
    """
    RULE44 R3-follow-up parser-robustness gaps (all verified real against source, zero-impact
    on the current corpus). Each gap gets a must-catch (the edge form now caught) AND a
    must-not-catch (a legit shape that must still pass).
    """

    from lint_rules.bp6_speed_level_power_gate import check_rule44_bp6_power_gate as _rule

    def _ids(self, findings):
        return [f for f in findings if f['rule_id'] == 'RULE44_bp6_power_gate']

    # -------------------------------------------------------------------------
    # GAP #1 — return-type allowlist widened to any valid Groovy type.
    # -------------------------------------------------------------------------

    # MUST-CATCH: an apply* helper with a `Boolean` return emitting ungated speed (the old
    # fixed allowlist {def,void,Map,String,Integer,boolean,int,List,Object} silently skipped
    # `Boolean`/`Long`/custom-typed methods).
    BAD_BOOLEAN_RETURN_HELPER = textwrap.dedent("""\
        Boolean applyFanCommonHead(Map r) {
            Integer activeSpeed = r.fanSpeedLevel as Integer
            device.sendEvent(name:"speed", value: levelToFanControlEnum(activeSpeed))
            return true
        }
    """)

    BAD_LONG_RETURN_HELPER = textwrap.dedent("""\
        Long applyFanCommonHead(Map r) {
            device.sendEvent(name:"fanSpeed", value: r.fanSpeedLevel as Integer)
            return 0L
        }
    """)

    # MUST-NOT-CATCH: a non-status method (write-path name) with a Boolean return is still
    # ignored — widening the type allowlist must not pull write-path methods into scope.
    GOOD_BOOLEAN_RETURN_WRITE_PATH = textwrap.dedent("""\
        Boolean setSpeed(spd) {
            device.sendEvent(name:"speed", value: spd)
            return true
        }
    """)

    # MUST-NOT-CATCH: a `return foo(x)` statement must not be mis-parsed as a method header
    # (rettype="return") and pull an unrelated body into scope.
    GOOD_RETURN_STATEMENT_NOT_METHOD = textwrap.dedent("""\
        def helper() {
            return computeSomething(1)
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #2 — multi-line emit (name:/value: span newlines).
    # -------------------------------------------------------------------------

    BAD_MULTILINE_UNGATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer fanSpeedRaw = r.fanSpeedLevel as Integer
            device.sendEvent(
                name:"speed",
                value: fanSpeedRaw)
        }
    """)

    GOOD_MULTILINE_GATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            device.sendEvent(
                name:"speed",
                value: clampOffLevel(r.fanSpeedLevel as Integer, powerOn))
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #3 — named-arg order: value before name.
    # -------------------------------------------------------------------------

    BAD_VALUE_BEFORE_NAME = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer fanSpeedRaw = r.fanSpeedLevel as Integer
            device.sendEvent(value: fanSpeedRaw, name:"speed")
        }
    """)

    GOOD_VALUE_BEFORE_NAME_GATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            device.sendEvent(value: clampOffLevel(r.fanSpeedLevel as Integer, powerOn), name:"speed")
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #4 — multi-line RHS in a gated-local assignment (must NOT false-positive).
    # -------------------------------------------------------------------------

    GOOD_MULTILINE_ASSIGN_GATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            Integer warmLvl =
                clampOffLevel(r.warm_level as Integer, powerOn)
            device.sendEvent(name:"warmMistLevel", value: warmLvl)
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #5 — Groovy string-flavour lexing (triple-quoted / slashy / dollar-slashy).
    # -------------------------------------------------------------------------

    # MUST-CATCH: a gating token present ONLY inside a triple-quoted string is NOT a real
    # gate; the emit (ungated) must still be flagged.
    BAD_GATE_IN_TRIPLE_QUOTE = textwrap.dedent('''\
        def applyStatus(status) {
            def r = status.result
            logDebug("""note: clampOffLevel(x, powerOn) lives only in this doc string""")
            Integer fanSpeedRaw = r.fanSpeedLevel as Integer
            device.sendEvent(name:"speed", value: fanSpeedRaw)
        }
    ''')

    # MUST-NOT-CATCH: a slashy regex literal containing `//` co-located with a real gate must
    # not be mis-lexed (the `//` inside `/…/` is data, must not truncate the line).
    GOOD_SLASHY_WITH_SLASHES = textwrap.dedent(r"""
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            def m = (r.note ?: "") =~ /a\/\/b/
            device.sendEvent(name:"speed", value: clampOffLevel(r.fanSpeedLevel as Integer, powerOn))
        }
    """)

    # MUST-NOT-CATCH: dollar-slashy string containing // co-located with a real gate.
    GOOD_DOLLAR_SLASHY = textwrap.dedent(r"""
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            def doc = $/ url http://x and clampOffLevel-looking text /$
            device.sendEvent(name:"speed", value: clampOffLevel(r.fanSpeedLevel as Integer, powerOn))
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #6 — else-if chain under a NEGATIVE gating if (whole chain gated).
    # -------------------------------------------------------------------------

    GOOD_NEG_ELSEIF_CHAIN = textwrap.dedent("""\
        def update(status, nightLight) {
            boolean enabled = asBool(status.result.enabled)
            if (!enabled) {
                device.sendEvent(name: "speed", value: "off")
            } else if (state.mode == "manual") {
                device.sendEvent(name: "speed", value: mapIntegerToSpeed(status.result.level))
            } else if (state.mode == "sleep") {
                device.sendEvent(name: "speed", value: "on")
            }
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #7 — POSITIVE if(powerOn): else-branch active emit is NOT gated (BP6 bug).
    # -------------------------------------------------------------------------

    # MUST-CATCH: if(powerOn){ on-emit } else { active emit while OFF } — the else emit is
    # ungated (runs when powerOn is false) and must be flagged.
    BAD_POS_IF_ELSE_UNGATED = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            if (powerOn) {
                device.sendEvent(name:"speed", value: levelToEnum(r.fanSpeedLevel as Integer))
            } else {
                device.sendEvent(name:"speed", value: levelToEnum(r.fanSpeedLevel as Integer))
            }
        }
    """)

    # MUST-NOT-CATCH: if(powerOn){ active emit } — the THEN block (power true) is gated.
    GOOD_POS_IF_THEN = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            if (powerOn) {
                device.sendEvent(name:"speed", value: levelToEnum(r.fanSpeedLevel as Integer))
            }
        }
    """)

    # -------------------------------------------------------------------------
    # GAP #8 — same-line emit-then-gated-assign (assignment offset is AFTER the emit).
    # -------------------------------------------------------------------------

    # MUST-CATCH: the emit uses `mistVirtual` BEFORE it is (re)assigned via clampOffLevel on
    # the SAME line — the assignment does not gate an earlier emit.
    BAD_EMIT_THEN_ASSIGN_SAME_LINE = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.enabled)
            Integer mistVirtual = r.mist_virtual_level as Integer
            device.sendEvent(name:"mistLevel", value: mistVirtual); mistVirtual = clampOffLevel(mistVirtual, powerOn)
        }
    """)

    def test_gap1_boolean_return_helper_fails(self):
        f = self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_BOOLEAN_RETURN_HELPER))
        assert f, "GAP#1: Boolean-return apply* helper with ungated speed must be flagged"
        assert all(x['severity'] == 'FAIL' for x in f)

    def test_gap1_long_return_helper_fails(self):
        assert self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_LONG_RETURN_HELPER)), \
            "GAP#1: Long-return apply* helper with ungated fanSpeed must be flagged"

    def test_gap1_boolean_write_path_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_BOOLEAN_RETURN_WRITE_PATH)), \
            "GAP#1: a Boolean-return WRITE-PATH (setSpeed) must still be out of scope"

    def test_gap1_return_statement_not_method(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_RETURN_STATEMENT_NOT_METHOD)), \
            "GAP#1: a `return foo(x)` statement must not be parsed as a method header"

    def test_gap2_multiline_ungated_fails(self):
        assert self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_MULTILINE_UNGATED)), \
            "GAP#2: a multi-line ungated speed emit must be flagged"

    def test_gap2_multiline_gated_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_MULTILINE_GATED)), \
            "GAP#2: a multi-line clampOffLevel-gated emit must pass"

    def test_gap3_value_before_name_fails(self):
        assert self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_VALUE_BEFORE_NAME)), \
            "GAP#3: value-before-name ungated emit must be flagged"

    def test_gap3_value_before_name_gated_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_VALUE_BEFORE_NAME_GATED)), \
            "GAP#3: value-before-name gated emit must pass"

    def test_gap4_multiline_assign_gated_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_MULTILINE_ASSIGN_GATED)), \
            "GAP#4: a multi-line gated-local assignment must be recognised (no false positive)"

    def test_gap5_gate_in_triple_quote_fails(self):
        assert self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_GATE_IN_TRIPLE_QUOTE)), \
            "GAP#5: a gating token only inside a triple-quoted string must not gate"

    def test_gap5_slashy_with_slashes_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_SLASHY_WITH_SLASHES)), \
            "GAP#5: a slashy regex with // inside must not be mis-lexed and hide the real gate"

    def test_gap5_dollar_slashy_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_DOLLAR_SLASHY)), \
            "GAP#5: a dollar-slashy string with // inside must not be mis-lexed"

    def test_gap6_neg_elseif_chain_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_NEG_ELSEIF_CHAIN)), \
            "GAP#6: every else-if branch under if(!enabled) is gated (on-branch); must pass"

    def test_gap7_pos_if_else_ungated_fails(self):
        f = self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_POS_IF_ELSE_UNGATED))
        assert f, "GAP#7: an active emit in the ELSE of if(powerOn) (off-branch) must be flagged"
        # exactly the else emit, not the then emit
        assert all(x['severity'] == 'FAIL' for x in f)

    def test_gap7_pos_if_then_passes(self):
        assert not self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.GOOD_POS_IF_THEN)), \
            "GAP#7: an active emit in the THEN of if(powerOn) (on-branch) is gated; must pass"

    def test_gap8_emit_then_assign_same_line_fails(self):
        assert self._ids(run_rule(TestRule44BP6ParserRobustness._rule, self.BAD_EMIT_THEN_ASSIGN_SAME_LINE)), \
            "GAP#8: an emit BEFORE a same-line gated assignment must still be flagged (offset order)"


class TestRule45BoolCoercionAsInteger:
    """
    RULE45: the throw-prone `(<expr> as Integer) == 1` boolean-coercion idiom (the bare,
    inline-event, and verbose `instanceof Boolean ? : as Integer == 1` single-line forms)
    AND the SPLIT form (`Integer s = (...) as Integer` on one line, `s == 1` a few lines
    later) must be replaced by the shared asBool() helper. asBool's OWN body coerces via
    `raw.intValue() == 1`, NOT `as Integer) == 1`, so it is exempt by construction.
    A genuine numeric-level cast (compared to a range/threshold, never `== 1`) must NOT flag.
    """

    from lint_rules.bool_coercion_as_integer import (
        check_rule45_bool_coercion_as_integer as _rule,
    )

    # MUST-CATCH: the bare assignment form.
    BAD_BARE = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = (r.powerSwitch as Integer) == 1
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
        }
    """)

    # MUST-CATCH: the SPLIT form — cast assigned on one line, `== 1` compare on a later
    # line (this is exactly how Sup6000S:332/333 evaded the single-line rule).
    BAD_SPLIT = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer screen = (r.screenState != null ? r.screenState : r.screenSwitch) as Integer
            device.sendEvent(name:"displayOn", value: screen == 1 ? "on" : "off")
        }
    """)

    # MUST-CATCH: the SPLIT form with a bare `def`-typed cast and a bare `== 1` compare.
    BAD_SPLIT_BARE_COMPARE = textwrap.dedent("""\
        def applyStatus(status) {
            def lifted = status.result.waterTankLifted as Integer
            boolean removed = lifted == 1
        }
    """)

    # D4 MUST-CATCH: the PARENTHESIZED-cast SPLIT form — the assignment line ENDS in
    # `as Integer)` (a wrapping paren), which the prior `as\\s+Integer\\s*$` anchor missed.
    # This is the exact shape that let oscillationCalibrationState (a 0/1 flag) evade RULE45:
    #     Integer cs = (r.oscillationCalibrationState as Integer)
    #     device.sendEvent(..., value: cs == 1 ? "calibrating" : "idle")
    BAD_PAREN_SPLIT = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer cs = (r.oscillationCalibrationState as Integer)
            device.sendEvent(name:"oscillationCalibrationState", value: cs == 1 ? "calibrating" : "idle")
        }
    """)

    # D4 MUST-NOT-CATCH: a legitimate PARENTHESIZED numeric cast whose var is compared to a
    # THRESHOLD (`> 0`), not `== 1` — a real numeric value (e.g. temperature tenths), NOT a
    # 0/1 flag. Confirms the widened anchor did not start flagging genuine numeric casts.
    GOOD_PAREN_SPLIT_NUMERIC = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            Integer rawHigh = (r.highTemperature as Integer)
            if (rawHigh > 0) device.sendEvent(name:"highTemperature", value: rawHigh / 10.0)
        }
    """)

    # MUST-CATCH: the verbose instanceof-Boolean ternary (its tail is `as Integer) == 1`).
    BAD_VERBOSE_TERNARY = textwrap.dedent("""\
        def applyStatus(status) {
            def waterLacksRaw = status.result.water_lacks
            boolean waterLacks = (waterLacksRaw instanceof Boolean) ? waterLacksRaw : ((waterLacksRaw as Integer) == 1)
        }
    """)

    # MUST-CATCH: the inline sendEvent form (`? "on" : "off"`).
    BAD_INLINE_EVENT = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            device.sendEvent(name:"childLock", value: (r.childLockSwitch as Integer) == 1 ? "on" : "off")
        }
    """)

    # MUST-NOT-CATCH: the asBool() call (the blessed replacement).
    GOOD_ASBOOL_CALL = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            boolean powerOn = asBool(r.powerSwitch)
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
        }
    """)

    # MUST-NOT-CATCH: asBool's own body — coerces via raw.intValue() == 1, NOT as Integer.
    GOOD_ASBOOL_BODY = textwrap.dedent("""\
        boolean asBool(raw) {
            if (raw instanceof Boolean) return raw
            if (raw instanceof Number)  return raw.intValue() == 1
            if (raw instanceof CharSequence) return raw.toString().trim().toLowerCase() in ["true","1","on","yes"]
            return false
        }
    """)

    # MUST-NOT-CATCH: a comment mentioning the idiom (line-comment stripped before match).
    GOOD_COMMENT_MENTION = textwrap.dedent("""\
        // replaces the hand-inlined (x as Integer) == 1 sites that threw
        boolean asBool(raw) { return raw instanceof Number ? raw.intValue() == 1 : false }
    """)

    # MUST-NOT-CATCH: an `as Integer` cast NOT compared to 1 (out of the coercion class).
    GOOD_PLAIN_CAST = textwrap.dedent("""\
        def applyStatus(status) {
            Integer level = status.result.level as Integer
            device.sendEvent(name:"level", value: level)
        }
    """)

    # MUST-NOT-CATCH: a genuine NUMERIC-level cast assigned then compared to a THRESHOLD
    # (`> 0`) / used in arithmetic — NOT `== 1`. The split-form discriminator must keep this
    # out: it is a real mist level, not a 0/1 flag. (If pass 2 keyed on `as Integer` + "any
    # downstream use" instead of specifically `== 1`, this would false-positive.)
    GOOD_SPLIT_NUMERIC_LEVEL = textwrap.dedent("""\
        def applyStatus(status) {
            Integer lvl = status.result.mist_virtual_level as Integer
            if (lvl > 0) device.sendEvent(name:"mistLevel", value: lvl)
            Integer pct = lvl * 10
            device.sendEvent(name:"level", value: pct)
        }
    """)

    # MUST-NOT-CATCH: a numeric cast compared to a value OTHER than 1 (e.g. `== 5`) — also
    # not a 0/1 flag; the discriminator is specifically `== 1`.
    GOOD_SPLIT_EQ_OTHER = textwrap.dedent("""\
        def applyStatus(status) {
            Integer mode = status.result.workModeCode as Integer
            if (mode == 5) device.sendEvent(name:"mode", value:"turbo")
        }
    """)

    # D3 MUST-CATCH: a typed declaration with a NON-Integer type (`Long x = ... as Integer`)
    # then `x == 1` — the prior assign regex only allowed Integer/int/def as the leading type,
    # so `Long` was mis-read as the var name and the form escaped.
    BAD_TYPED_DECL_SPLIT = textwrap.dedent("""\
        def applyStatus(status) {
            Long lifted = status.result.waterTankLifted as Integer
            boolean removed = lifted == 1
        }
    """)

    # D3 MUST-NOT-CATCH: a single-line /* block comment */ mentioning the idiom — block
    # comments must be stripped before matching (the prior version stripped only `//`).
    GOOD_BLOCK_COMMENT_MENTION = textwrap.dedent("""\
        def applyStatus(status) {
            /* legacy form was (r.powerSwitch as Integer) == 1 -- replaced by asBool() */
            boolean powerOn = asBool(status.result.powerSwitch)
        }
    """)

    # MUST-NOT-CATCH: a MULTI-LINE /* ... */ comment mentioning the idiom. The prior naive
    # per-line stripper used a single-line `/\\*.*?\\*/` regex, so a `/*` that opened a block
    # without a closing `*/` on the same line left the idiom line unstripped -> false positive.
    # The harness cleaned_lines strips block comments across line boundaries, so this passes.
    GOOD_MULTILINE_BLOCK_COMMENT_MENTION = textwrap.dedent("""\
        def applyStatus(status) {
            /*
             * Legacy form was (r.powerSwitch as Integer) == 1 which threw on a
             * non-numeric String; replaced by the shared asBool() helper below.
             */
            boolean powerOn = asBool(status.result.powerSwitch)
        }
    """)

    # MUST-CATCH: a real violation preceded on the same line by a `//` INSIDE a string
    # literal. The prior naive stripper (`re.sub('//[^\\n]*', '', line)`) chopped from the
    # in-string `//` to end of line, deleting the real `(x as Integer) == 1` after it ->
    # false negative. The string-literal-aware cleaned_lines keeps the coercion visible.
    BAD_SLASH_IN_STRING_THEN_VIOLATION = textwrap.dedent("""\
        def applyStatus(status) {
            def note = "see //docs"; boolean powerOn = (status.result.powerSwitch as Integer) == 1
        }
    """)

    def test_typed_decl_split_fails(self):
        # D3
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_TYPED_DECL_SPLIT)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for typed-decl split form `Long x = ... as Integer; x == 1`, got: {findings}"
        )

    def test_block_comment_mention_passes(self):
        # D3
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_BLOCK_COMMENT_MENTION)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"A /* block comment */ mentioning the idiom must not flag RULE45, got: {findings}"
        )

    def test_multiline_block_comment_mention_passes(self):
        findings = run_rule(
            TestRule45BoolCoercionAsInteger._rule, self.GOOD_MULTILINE_BLOCK_COMMENT_MENTION
        )
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"A MULTI-LINE /* ... */ comment mentioning the idiom must not flag RULE45, got: {findings}"
        )

    def test_slash_in_string_then_violation_fails(self):
        findings = run_rule(
            TestRule45BoolCoercionAsInteger._rule, self.BAD_SLASH_IN_STRING_THEN_VIOLATION
        )
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"A real `(x as Integer) == 1` after a `//` inside a string literal must flag "
            f"RULE45 (the coercion is code, not a comment), got: {findings}"
        )

    def test_bare_form_fails(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_BARE)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for bare `(x as Integer) == 1`, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE45_bool_coercion_as_integer'), (
            f"RULE45 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_verbose_ternary_fails(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_VERBOSE_TERNARY)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for verbose instanceof-Boolean ternary, got: {findings}"
        )

    def test_inline_event_form_fails(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_INLINE_EVENT)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for inline sendEvent `(x as Integer) == 1 ? ...`, got: {findings}"
        )

    def test_asbool_call_passes(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_ASBOOL_CALL)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"asBool() call must not flag RULE45, got: {findings}"
        )

    def test_asbool_body_passes(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_ASBOOL_BODY)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"asBool()'s own body (raw.intValue() == 1) must not flag RULE45, got: {findings}"
        )

    def test_comment_mention_passes(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_COMMENT_MENTION)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"A line-comment mentioning the idiom must not flag RULE45, got: {findings}"
        )

    def test_plain_cast_passes(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_PLAIN_CAST)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"`as Integer` not compared to 1 must not flag RULE45, got: {findings}"
        )

    def test_split_form_fails(self):
        """SPLIT form: cast assigned on one line, `<var> == 1` a few lines later. This is
        the exact shape Sup6000S:332/333 used to evade the single-line rule."""
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_SPLIT)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for the SPLIT cast/compare form, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE45_bool_coercion_as_integer'), (
            f"split-form RULE45 finding must carry severity='FAIL'; got: {findings}"
        )

    def test_split_form_bare_compare_fails(self):
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_SPLIT_BARE_COMPARE)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for the SPLIT form with a bare `var == 1`, got: {findings}"
        )

    def test_paren_split_form_fails(self):
        """D4: the PARENTHESIZED-cast SPLIT form (`Integer cs = (r.flag as Integer)` then
        `cs == 1`) ends the assignment line in `as Integer)`. The prior `as\\s+Integer\\s*$`
        anchor missed the trailing paren — this is exactly how oscillationCalibrationState
        evaded RULE45. The widened anchor must now catch it."""
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.BAD_PAREN_SPLIT)
        assert any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"Expected RULE45 for the PARENTHESIZED split form `(r.flag as Integer)` / `== 1`, got: {findings}"
        )

    def test_paren_split_numeric_passes(self):
        """A genuine PARENTHESIZED numeric cast compared to a threshold (`> 0`), not `== 1`,
        must NOT flag — confirms the widened anchor added no false positives on numeric casts."""
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_PAREN_SPLIT_NUMERIC)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"parenthesized numeric cast (compared to threshold, not == 1) must not flag RULE45, got: {findings}"
        )

    def test_split_numeric_level_passes(self):
        """A genuine numeric-level cast compared to a threshold (`> 0`) / used in arithmetic —
        never `== 1` — must NOT flag. This is the discriminator that keeps pass 2 safe."""
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_SPLIT_NUMERIC_LEVEL)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"numeric-level cast (compared to threshold, not == 1) must not flag RULE45, got: {findings}"
        )

    def test_split_eq_other_value_passes(self):
        """A numeric cast compared to a value other than 1 (e.g. == 5) is not a 0/1 flag."""
        findings = run_rule(TestRule45BoolCoercionAsInteger._rule, self.GOOD_SPLIT_EQ_OTHER)
        assert not any(f['rule_id'] == 'RULE45_bool_coercion_as_integer' for f in findings), (
            f"`as Integer` compared to a non-1 value must not flag RULE45, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE20 version_lockstep — _extract_definition_block parser robustness
# ---------------------------------------------------------------------------

class TestExtractDefinitionBlock:
    """Regression tests for _extract_definition_block — the parser that locates
    the metadata definition() block before extracting the version: field.

    Surfaced 2026-04-29: when a driver source contains a `// definition(name:)`
    line comment followed (much later) by an unrelated `if (cond) {` closure
    block, the original regex matched the comment's `definition(` token and
    extended through the unrelated `) {` — capturing a sprawling 'interior'
    that did NOT include the real metadata block, masking the real version: field.
    Fix: strip line comments (`re.sub` with `(?m)^\\s*//.*$`) before the match.
    """

    def test_normal_definition_block_is_extracted(self):
        """Happy path: standard driver source — version field found correctly."""
        from lint_rules.version_lockstep import _extract_definition_block, _extract_version_from_block
        source = '''
import groovy.transform.Field

metadata {
    definition(
        name: "Example",
        namespace: "level99",
        version: "2.3"
    ) {
        capability "Refresh"
    }
}
'''
        interior, lineno = _extract_definition_block(source)
        assert interior is not None
        assert _extract_version_from_block(interior) == "2.3"

    def test_comment_with_definition_token_does_not_confuse_parser(self):
        """Regression: line comment containing `definition(name:)` followed
        later by an unrelated `if (cond) {` must NOT capture the comment as
        the start of the definition block. The real definition block at the
        bottom must still be located and its version extracted.
        """
        from lint_rules.version_lockstep import _extract_definition_block, _extract_version_from_block
        source = '''
import groovy.transform.Field

// The driver name strings MUST match the real child driver's definition(name:)
// exactly — Hubitat resolves child drivers by name string on addChildDevice().

@Field static final Map FIXTURE_TO_DRIVER = ["x": "y"]

private void example() {
    if (data?.containsKey("level")) {
        // unrelated closure body; this `) {` would have terminated the
        // bogus interior captured by the comment-confused regex.
    }
}

metadata {
    definition(
        name: "Example",
        namespace: "level99",
        version: "2.3"
    ) {
        capability "Refresh"
    }
}
'''
        interior, lineno = _extract_definition_block(source)
        assert interior is not None, "definition block should be found despite comment confusion"
        version = _extract_version_from_block(interior)
        assert version == "2.3", (
            f"version: '2.3' should be extracted from the real definition block; "
            f"got {version!r} (interior len={len(interior)})"
        )

    def test_no_definition_block_returns_none(self):
        """Source without any definition() block returns (None, 1)."""
        from lint_rules.version_lockstep import _extract_definition_block
        source = '''
// Just a comment with definition(name:)
def helper() {}
'''
        interior, lineno = _extract_definition_block(source)
        assert interior is None
        assert lineno == 1


# ---------------------------------------------------------------------------
# Integration: lint.py exit codes
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# RULE28 — captureDiagnostics Phase 5 presence check
# ---------------------------------------------------------------------------

class TestRule28CaptureDiagnosticsPresence:
    """RULE28: every in-scope Levoit driver must have the Phase 5 plumbing:
    #include level99.LevoitDiagnostics, command "captureDiagnostics", and
    attribute "diagnostics", "string".
    """

    GOOD = textwrap.dedent("""\
        #include level99.LevoitDiagnostics

        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                       version: "2.3") {
                capability "Switch"
                attribute "diagnostics",     "string"
                command "captureDiagnostics"
            }
        }
        def updated() { state.clear() }
    """)

    # Library file — should be out-of-scope regardless of content
    LIBRARY_FILE = textwrap.dedent("""\
        library(
            name: "LevoitDiagnostics",
            namespace: "level99"
        )
        void recordError(String msg, Map ctx = [:]) { }
    """)

    MISSING_INCLUDE = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                       version: "2.3") {
                capability "Switch"
                attribute "diagnostics",     "string"
                command "captureDiagnostics"
            }
        }
    """)

    MISSING_COMMAND = textwrap.dedent("""\
        #include level99.LevoitDiagnostics

        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                       version: "2.3") {
                capability "Switch"
                attribute "diagnostics",     "string"
            }
        }
    """)

    MISSING_ATTRIBUTE = textwrap.dedent("""\
        #include level99.LevoitDiagnostics

        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                       version: "2.3") {
                capability "Switch"
                command "captureDiagnostics"
            }
        }
    """)

    WRONG_ATTR_TYPE = textwrap.dedent("""\
        #include level99.LevoitDiagnostics

        metadata {
            definition(name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                       version: "2.3") {
                capability "Switch"
                attribute "diagnostics",     "String"
                command "captureDiagnostics"
            }
        }
    """)

    def test_good_driver_passes(self):
        findings = run_rule(check_rule28_capturediagnostics_presence, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_library_file_is_out_of_scope(self):
        # Library files use library() block — RULE28 must skip them (PASS)
        findings = run_rule(check_rule28_capturediagnostics_presence, self.LIBRARY_FILE, "LevoitDiagnosticsLib")
        assert findings == []

    def test_out_of_scope_virtual_passes(self):
        # VeSyncIntegrationVirtual.groovy — test harness, explicitly out-of-scope
        findings = run_rule(check_rule28_capturediagnostics_presence, self.MISSING_INCLUDE, "VeSyncIntegrationVirtual")
        assert findings == []

    def test_out_of_scope_generic_passes(self):
        # LevoitGeneric.groovy — native captureDiagnostics; intentionally no #include
        findings = run_rule(check_rule28_capturediagnostics_presence, self.MISSING_INCLUDE, "LevoitGeneric")
        assert findings == []

    def test_missing_include_fails(self):
        findings = run_rule(check_rule28_capturediagnostics_presence, self.MISSING_INCLUDE, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE28_missing_include_LevoitDiagnostics" in rule_ids_found
        assert all(f['severity'] == 'FAIL' for f in findings)

    def test_missing_command_fails(self):
        findings = run_rule(check_rule28_capturediagnostics_presence, self.MISSING_COMMAND, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE28_missing_command_captureDiagnostics" in rule_ids_found
        assert any(f['severity'] == 'FAIL' for f in findings)

    def test_missing_attribute_fails(self):
        findings = run_rule(check_rule28_capturediagnostics_presence, self.MISSING_ATTRIBUTE, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE28_missing_attribute_diagnostics" in rule_ids_found
        assert any(f['severity'] == 'FAIL' for f in findings)

    def test_wrong_attribute_type_fails(self):
        # attribute "diagnostics", "String" (capital S) must fail — Hubitat needs lowercase "string".
        # ATTR_RE is case-sensitive by design; re.IGNORECASE was removed because Hubitat's
        # attribute type enum requires the exact literal "string".
        findings = run_rule(check_rule28_capturediagnostics_presence, self.WRONG_ATTR_TYPE, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE28_missing_attribute_diagnostics" in rule_ids_found
        assert any(f['severity'] == 'FAIL' for f in findings)

    def test_not_checked_for_non_groovy(self):
        # Python files, markdown, etc. must not be checked
        path = REPO_ROOT / "tests" / "lint_test.py"
        from lint_rules.groovy_lite import clean_source
        src = "attribute 'diagnostics', 'string'\ncommand 'captureDiagnostics'\n"
        raw_lines = src.splitlines()
        _, cleaned_lines = clean_source(src)
        findings = check_rule28_capturediagnostics_presence(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )
        assert findings == []


# ---------------------------------------------------------------------------
# RULE48 — BP30 singleThreaded presence check
# ---------------------------------------------------------------------------

class TestRule48SingleThreaded:
    """RULE48 (Bug Pattern #30 Layer 1): every child cloud driver (one that
    #includes level99.LevoitChildBase) must declare singleThreaded: true in its
    definition() block. Libraries, the parent app, and the virtual test parent are
    out of scope by construction.
    """

    GOOD = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase

        metadata {
            definition(
                singleThreaded: true,
                name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                version: "2.9") {
                capability "Switch"
            }
        }
    """)

    # Missing singleThreaded entirely — the must-catch case.
    MISSING = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase

        metadata {
            definition(
                name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                version: "2.9") {
                capability "Switch"
            }
        }
    """)

    # D1: singleThreaded:true present ONLY in a comment must NOT satisfy the rule (must-catch).
    COMMENTED_ONLY = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase

        metadata {
            definition(
                // singleThreaded: true,   // TODO: actually enable this
                name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson",
                version: "2.9") {
                capability "Switch"
            }
        }
    """)

    # singleThreaded:false is treated as MISSING the invariant.
    EXPLICIT_FALSE = textwrap.dedent("""\
        #include level99.LevoitChildBase

        metadata {
            definition(
                singleThreaded: false,
                name: "Levoit Vital 200S Air Purifier", namespace: "NiklasGustafsson") {
                capability "Switch"
            }
        }
    """)

    # No LevoitChildBase include => not a child cloud driver => out of scope (e.g. parent app).
    NO_CHILDBASE = textwrap.dedent("""\
        #include level99.LevoitDiagnostics

        metadata {
            definition(name: "Some Non-Cloud Driver", namespace: "NiklasGustafsson") {
                capability "Actuator"
            }
        }
    """)

    # Library file (library() block) — skipped regardless of content.
    LIBRARY_FILE = textwrap.dedent("""\
        #include level99.LevoitChildBase
        library(
            name: "LevoitCorePurifier",
            namespace: "level99"
        )
        def on() { }
    """)

    def test_good_driver_passes(self):
        findings = run_rule(check_rule48_single_threaded, self.GOOD, "LevoitVital200S")
        assert findings == []

    def test_missing_single_threaded_fails(self):
        findings = run_rule(check_rule48_single_threaded, self.MISSING, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE48_missing_single_threaded" in rule_ids_found
        assert all(f['severity'] == 'FAIL' for f in findings)

    def test_explicit_false_fails(self):
        findings = run_rule(check_rule48_single_threaded, self.EXPLICIT_FALSE, "LevoitCore200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE48_missing_single_threaded" in rule_ids_found

    def test_commented_only_fails(self):
        # D1: a commented-out `// singleThreaded: true` must NOT satisfy the rule.
        findings = run_rule(check_rule48_single_threaded, self.COMMENTED_ONLY, "LevoitVital200S")
        rule_ids_found = [f['rule_id'] for f in findings]
        assert "RULE48_missing_single_threaded" in rule_ids_found
        assert all(f['severity'] == 'FAIL' for f in findings)

    def test_non_cloud_driver_out_of_scope(self):
        # No LevoitChildBase include — not a child cloud driver — must NOT be flagged.
        findings = run_rule(check_rule48_single_threaded, self.NO_CHILDBASE, "VeSyncIntegration")
        assert findings == []

    def test_library_file_out_of_scope(self):
        findings = run_rule(check_rule48_single_threaded, self.LIBRARY_FILE, "LevoitCorePurifierLib")
        assert findings == []

    def test_virtual_parent_out_of_scope(self):
        # VeSyncIntegrationVirtual is explicitly out of scope even without singleThreaded.
        findings = run_rule(check_rule48_single_threaded, self.MISSING, "VeSyncIntegrationVirtual")
        assert findings == []

    def test_not_checked_for_non_groovy(self):
        path = REPO_ROOT / "tests" / "lint_test.py"
        from lint_rules.groovy_lite import clean_source
        src = "#include level99.LevoitChildBase\n"
        raw_lines = src.splitlines()
        _, cleaned_lines = clean_source(src)
        findings = check_rule48_single_threaded(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )
        assert findings == []


# ---------------------------------------------------------------------------
# RULE49 — BP30 A1: isDuplicateWrite must precede an early-return delegation
# ---------------------------------------------------------------------------

class TestRule49DedupAfterDelegation:
    """RULE49 (BP30 A1, E1): a set* method whose isDuplicateWrite is preceded by a
    delegation-to-another-setter + return must FAIL (the slot would be recorded too late).
    """

    from lint_rules.bp30_dedup_after_delegation import (
        check_rule49_dedup_after_delegation as _rule,
    )

    # MUST-CATCH: the pre-fix EverestAir shape — manual branch delegates to setFanSpeed and
    # returns BEFORE the isDuplicateWrite("mode", m) call.
    BAD_DELEGATION_BEFORE_DEDUP = textwrap.dedent("""\
        def setMode(mode){
            if (!requireNonEmptyEnum(mode, "setMode")) return
            String m = (mode as String).trim().toLowerCase()
            ensureSwitchOn()
            if (m == "manual") {
                setFanSpeed(state.lastFanSpeed ?: 1)
                return
            }
            if (!state.turningOn && !state.powerOnPending && isDuplicateWrite("mode", m)) return
            def resp = hubBypass("setPurifierMode", [workMode: m], "x")
        }
    """)

    # MUST-NOT-CATCH: the fixed shape — isDuplicateWrite AHEAD of the manual delegation.
    GOOD_DEDUP_BEFORE_DELEGATION = textwrap.dedent("""\
        def setMode(mode){
            if (!requireNonEmptyEnum(mode, "setMode")) return
            String m = (mode as String).trim().toLowerCase()
            ensureSwitchOn()
            if (!state.turningOn && !state.powerOnPending && isDuplicateWrite("mode", m)) return
            if (m == "manual") {
                setFanSpeed(state.lastFanSpeed ?: 1)
                return
            }
            def resp = hubBypass("setPurifierMode", [workMode: m], "x")
        }
    """)

    # MUST-NOT-CATCH: a deduped setter whose only pre-dedup returns are VALIDATION guards
    # (preceded by requireX/logError, NOT a setX( delegation).
    GOOD_VALIDATION_ONLY_RETURNS = textwrap.dedent("""\
        def setMode(mode){
            if (!requireNonEmptyEnum(mode, "setMode")) return
            String m = (mode as String).trim().toLowerCase()
            if (!(m in ["auto","sleep"])) { logError "bad"; return }
            ensureSwitchOn()
            if (!state.turningOn && !state.powerOnPending && isDuplicateWrite("mode", m)) return
            def resp = hubBypass("setHumidityMode", [workMode: m], "x")
        }
    """)

    # MUST-NOT-CATCH: a non-deduped setter (no isDuplicateWrite) is out of scope entirely.
    GOOD_NO_DEDUP = textwrap.dedent("""\
        def setMode(mode){
            ensureSwitchOn()
            if (mode == "manual") { setFanSpeed(1); return }
            def resp = hubBypass("setPurifierMode", [workMode: mode], "x")
        }
    """)

    def test_delegation_before_dedup_fails(self):
        findings = run_rule(TestRule49DedupAfterDelegation._rule, self.BAD_DELEGATION_BEFORE_DEDUP, "LevoitEverestAir")
        assert any(f['rule_id'] == 'RULE49_dedup_after_delegation' for f in findings), findings
        assert all(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE49_dedup_after_delegation')

    def test_dedup_before_delegation_passes(self):
        findings = run_rule(TestRule49DedupAfterDelegation._rule, self.GOOD_DEDUP_BEFORE_DELEGATION, "LevoitEverestAir")
        assert not any(f['rule_id'] == 'RULE49_dedup_after_delegation' for f in findings), findings

    def test_validation_only_returns_passes(self):
        findings = run_rule(TestRule49DedupAfterDelegation._rule, self.GOOD_VALIDATION_ONLY_RETURNS, "LevoitSuperior6000S")
        assert not any(f['rule_id'] == 'RULE49_dedup_after_delegation' for f in findings), findings

    def test_non_deduped_setter_out_of_scope(self):
        findings = run_rule(TestRule49DedupAfterDelegation._rule, self.GOOD_NO_DEDUP, "LevoitEverestAir")
        assert not any(f['rule_id'] == 'RULE49_dedup_after_delegation' for f in findings), findings


# ---------------------------------------------------------------------------
# RULE50 — B1 completeness: isDuplicateWrite must be paired with clearDuplicateWrite
# ---------------------------------------------------------------------------

class TestRule50DedupClearOnFailure:
    """RULE50 (B1-completeness): a method that records a dedup slot via isDuplicateWrite must also
    clear it (clearDuplicateWrite) on the write-failure path, else a failed write suppresses an
    identical retry for the dedup window. Must-catch = the verbatim pre-fix setNightLight shape.
    """

    from lint_rules.bp30_dedup_clear_on_failure import (
        check_rule50_dedup_clear_on_failure as _rule,
    )

    # MUST-CATCH: the verbatim PRE-FIX setNightLight shape — isDuplicateWrite, NO clearDuplicateWrite.
    BAD_NO_CLEAR = textwrap.dedent("""\
        def setNightLight(mode) {
            String m = (mode as String).trim().toLowerCase()
            if (isDuplicateWrite("nightLight", m)) {
                logDebug "setNightLight(${m}): storm duplicate; skipping"
                return false
            }
            def result = false
            parent.sendBypassRequest(device, [data:[night_light:m], method:"setNightLight"]) { resp ->
                if (checkHttpResponse("setNightLight", resp)) { result = true }
            }
            return result
        }
    """)

    # MUST-NOT-CATCH: the FIXED shape — clearDuplicateWrite on the failure path.
    GOOD_WITH_CLEAR = textwrap.dedent("""\
        def setNightLight(mode) {
            String m = (mode as String).trim().toLowerCase()
            if (isDuplicateWrite("nightLight", m)) {
                logDebug "setNightLight(${m}): storm duplicate; skipping"
                return false
            }
            def result = false
            parent.sendBypassRequest(device, [data:[night_light:m], method:"setNightLight"]) { resp ->
                if (checkHttpResponse("setNightLight", resp)) { result = true }
            }
            if (!result) clearDuplicateWrite("nightLight")
            return result
        }
    """)

    # MUST-NOT-CATCH: a setter with no dedup at all is out of scope.
    GOOD_NO_DEDUP = textwrap.dedent("""\
        def setDisplay(onOff) {
            String v = (onOff as String).trim().toLowerCase()
            def resp = hubBypass("setDisplay", [screenSwitch: v == "on" ? 1 : 0], "setDisplay")
            if (httpOk(resp)) device.sendEvent(name:"display", value: v)
        }
    """)

    def test_no_clear_fails(self):
        findings = run_rule(TestRule50DedupClearOnFailure._rule, self.BAD_NO_CLEAR, "LevoitCore200S Light")
        assert any(f['rule_id'] == 'RULE50_dedup_clear_on_failure' for f in findings), findings
        assert all(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE50_dedup_clear_on_failure')

    def test_with_clear_passes(self):
        findings = run_rule(TestRule50DedupClearOnFailure._rule, self.GOOD_WITH_CLEAR, "LevoitCore200S Light")
        assert not any(f['rule_id'] == 'RULE50_dedup_clear_on_failure' for f in findings), findings

    def test_no_dedup_out_of_scope(self):
        findings = run_rule(TestRule50DedupClearOnFailure._rule, self.GOOD_NO_DEDUP, "LevoitEverestAir")
        assert not any(f['rule_id'] == 'RULE50_dedup_clear_on_failure' for f in findings), findings

    # MUST-CATCH (post-extraction shape): the setter records via the shared stormDuplicate() gate but
    # still forgets the failure-path clear. RULE50 must recognise stormDuplicate, not just isDuplicateWrite.
    BAD_STORM_NO_CLEAR = textwrap.dedent("""\
        def setNightLight(mode) {
            String m = (mode as String).trim().toLowerCase()
            if (stormDuplicate("nightLight", m, "setNightLight")) return false
            def result = false
            parent.sendBypassRequest(device, [data:[night_light:m], method:"setNightLight"]) { resp ->
                if (checkHttpResponse("setNightLight", resp)) { result = true }
            }
            return result
        }
    """)

    # MUST-NOT-CATCH: the stormDuplicate helper itself records via isDuplicateWrite but must NOT clear
    # (its callers own the clear); the rule skips it by name.
    HELPER_DEF = textwrap.dedent("""\
        boolean stormDuplicate(String slot, value, String methodName) {
            if (!state.turningOn && !state.powerOnPending && isDuplicateWrite(slot, value)) {
                logDebug "${methodName}: identical ${slot} write within dedup window (storm duplicate); skipping"
                return true
            }
            return false
        }
    """)

    def test_storm_no_clear_fails(self):
        findings = run_rule(TestRule50DedupClearOnFailure._rule, self.BAD_STORM_NO_CLEAR, "LevoitCore200S Light")
        assert any(f['rule_id'] == 'RULE50_dedup_clear_on_failure' for f in findings), findings

    def test_stormDuplicate_helper_not_flagged(self):
        findings = run_rule(TestRule50DedupClearOnFailure._rule, self.HELPER_DEF, "LevoitChildBaseLib")
        assert not any(f['rule_id'] == 'RULE50_dedup_clear_on_failure' for f in findings), findings


class TestRule58LibHookContract:
    """RULE58: a driver #including a family library must provide (itself, or via a sibling lib) the
    host hooks that library requires — a missing hook is a runtime MissingMethodException, not a
    compile error, so this rule turns it into a build-time FAIL."""

    from lint_rules.lib_hook_contract import check_rule58_lib_hook_contract as _rule

    # MUST-CATCH: includes LevoitV2Air (requires getValidModes + applyStatus) but defines neither,
    # and no sibling lib on disk provides them.
    BAD_MISSING_HOOK = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase
        #include level99.LevoitV2Air
        metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
        def on() { }
    """)

    # MUST-NOT-CATCH: same includes, but the driver defines both required hooks (one with a
    # private/return-type modifier, to exercise the flexible def detection).
    GOOD_HAS_HOOKS = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase
        #include level99.LevoitV2Air
        metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
        def getValidModes() { ["auto","sleep","manual"] }
        private String applyStatus(status) { }
        def on() { }
    """)

    # MUST-NOT-CATCH: a library file REQUIRES hooks, it does not provide them — out of scope.
    LIB_FILE = textwrap.dedent("""\
        library(name: "LevoitV2Air", namespace: "level99")
        #include level99.LevoitChildBase
        def setMode(mode) { if (!(mode in getValidModes())) return }
    """)

    # MUST-CATCH: the required hook is only present as a COMMENTED-OUT definition. The lib
    # still calls getValidModes() at runtime, so a commented-out def does NOT satisfy the
    # contract — the driver throws MissingMethodException on first use. Pre-fix the rule
    # scanned RAW source, so the block-commented `def getValidModes()` (on its own line inside
    # /* */) matched _METHOD_DEF_RE and was falsely counted as provided (false negative).
    # applyStatus IS really provided; only getValidModes is commented out, isolating the
    # comment-blindness: RULE58 must fire for getValidModes.
    BAD_COMMENTED_OUT_HOOK = textwrap.dedent("""\
        #include level99.LevoitDiagnostics
        #include level99.LevoitChildBase
        #include level99.LevoitV2Air
        metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
        def applyStatus(status) { }
        /*
        def getValidModes() { ["auto","sleep","manual"] }
        */
    """)

    def test_missing_hook_fails(self):
        findings = run_rule(TestRule58LibHookContract._rule, self.BAD_MISSING_HOOK, "LevoitTestAir")
        assert any(f['rule_id'] == 'RULE58_lib_hook_contract' for f in findings), findings

    def test_has_hooks_passes(self):
        findings = run_rule(TestRule58LibHookContract._rule, self.GOOD_HAS_HOOKS, "LevoitTestAir")
        assert not any(f['rule_id'] == 'RULE58_lib_hook_contract' for f in findings), findings

    def test_library_file_is_not_held_to_providing_hooks(self):
        # A library REQUIRES hooks; it is checked against its LIB_CONTRACTS row (half 2), never
        # told to define the hooks it calls. (This synthetic lib no longer calls applyStatus, so
        # half 2 reports that row entry as stale; that is the only finding.)
        findings = run_rule(TestRule58LibHookContract._rule, self.LIB_FILE, "LevoitV2AirLib")
        titles = [f['title'] for f in findings if f['rule_id'] == 'RULE58_lib_hook_contract']
        assert not any("required host hook" in t for t in titles), titles
        assert len(titles) == 1 and "'applyStatus'" in titles[0] and "no longer calls" in titles[0], titles

    def test_commented_out_hook_fails(self):
        # A commented-out hook must NOT count as provided (comment-blind = false negative).
        findings = run_rule(TestRule58LibHookContract._rule, self.BAD_COMMENTED_OUT_HOOK, "LevoitTestAir")
        matches = [f for f in findings if f['rule_id'] == 'RULE58_lib_hook_contract']
        assert matches, findings
        # Specifically the commented-out getValidModes must be flagged; applyStatus is real.
        assert any('getValidModes' in f['title'] for f in matches), matches
        assert not any("'applyStatus()'" in f['title'] for f in matches), matches

    @staticmethod
    def _hook_titles(findings):
        return [f['title'] for f in findings if f['rule_id'] == 'RULE58_lib_hook_contract']

    # MUST-CATCH: a driver whose history comment says "shared library (Phase 2)". The old raw-text
    # `\blibrary\s*\(` skip treated it as a library and never checked it (Core 200S shipped so).
    def test_library_word_in_history_comment_is_still_checked(self):
        src = textwrap.dedent("""\
            // 2026-05-03: v2.5  Migrated to LevoitCorePurifier shared library (Phase 2).
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitCorePurifier
            metadata { definition(name: "Levoit Test Core", namespace: "NiklasGustafsson") {} }
            private boolean supportsAutoMode() { false }
            private String supportedFanSpeedsJson() { "[]" }
        """)
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "LevoitTestCore"))
        assert any("'getSpeedBands()'" in t for t in titles), titles

    # MUST-NOT-CATCH (dedupe): a commented-out duplicate include adds no second finding; a
    # block-commented include alone is not an include at all.
    def test_commented_include_is_ignored(self):
        src = textwrap.dedent("""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitV2Air
            // #include level99.LevoitV2Air
            /*
            #include level99.LevoitV2Air
            */
            metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
            def applyStatus(status) { }
            def on() { }
        """)
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "LevoitTestAir"))
        assert len([t for t in titles if 'getValidModes' in t]) == 1, titles
        only_commented = textwrap.dedent("""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            /*
            #include level99.LevoitV2Air
            */
            // #include level99.LevoitV2Air
            metadata { definition(name: "Levoit Test", namespace: "NiklasGustafsson") {} }
            def on() { }
        """)
        assert self._hook_titles(
            run_rule(TestRule58LibHookContract._rule, only_commented, "LevoitTest")) == []

    # MUST-CATCH: the applyStatus hook the old table missed for these three families.
    @pytest.mark.parametrize("lib", ["LevoitVitalPurifier", "LevoitFan", "LevoitHumidifier"])
    def test_family_driver_missing_applyStatus_fails(self, lib):
        from lint_rules.lib_hook_contract import LIB_CONTRACTS
        # Every other hook of the row is defined, so applyStatus is the only one missing.
        extra = "".join(
            f"def {hook}({', '.join(f'a{i}' for i in range(n))}) {{ }}\n"
            for hook, n in LIB_CONTRACTS[lib]["hooks"].items() if hook != "applyStatus")
        src = textwrap.dedent(f"""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.{lib}
            metadata {{ definition(name: "Levoit Test", namespace: "NiklasGustafsson") {{}} }}
            def on() {{ }}
        """) + extra
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "LevoitTest"))
        assert any("'applyStatus()'" in t for t in titles), titles
        good = src + "def applyStatus(status) { }\n"
        assert self._hook_titles(run_rule(TestRule58LibHookContract._rule, good, "LevoitTest")) == []

    # MUST-CATCH: wrong arity. getValidModes(requiredArg) cannot bind the library's zero-arg call.
    # MUST-NOT-CATCH: an optional parameter does accept the zero-arg call.
    def test_hook_arity(self):
        base = textwrap.dedent("""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitV2Air
            metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
            def on() { }
            def applyStatus(status) { }
        """)
        bad = self._hook_titles(run_rule(TestRule58LibHookContract._rule,
                                         base + "def getValidModes(requiredArg) { [] }\n", "LevoitTestAir"))
        assert any("getValidModes" in t and "argument" in t for t in bad), bad
        ok = self._hook_titles(run_rule(TestRule58LibHookContract._rule,
                                        base + "def getValidModes(filter = null) { [] }\n", "LevoitTestAir"))
        assert ok == [], ok

    # MUST-CATCH: a hook name that appears only inside a multiline string is not a definition.
    def test_hook_inside_multiline_string_is_not_a_definition(self):
        src = textwrap.dedent('''\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitV2Air
            metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
            def on() { }
            def applyStatus(status) { }
            def help() {
                return """
            def getValidModes() { ["auto"] }
            """
            }
        ''')
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "LevoitTestAir"))
        assert any("'getValidModes()'" in t for t in titles), titles

    # MUST-CATCH: a missing dependency library (CoreAQ is written against CorePurifier).
    def test_missing_dependency_library_fails(self):
        src = textwrap.dedent("""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitCoreAQPurifier
            metadata { definition(name: "Levoit Test AQ", namespace: "NiklasGustafsson") {} }
            def on() { }
            private List getAutoModes() { [] }
        """)
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "LevoitTestAQ"))
        assert any("level99.LevoitCorePurifier" in t for t in titles), titles

    # Completeness (half 2) on the real corpus: every shared library's LIB_CONTRACTS row equals the
    # hooks derived from what the library actually calls.
    def test_real_libraries_match_their_contract_rows(self):
        from lint_rules.lib_hook_contract import LIB_CONTRACTS, derive_required_hooks
        from lint_rules._helpers import is_library_file
        libs_dir = REPO_ROOT / "Drivers" / "Levoit"
        seen = set()
        for p in sorted(libs_dir.glob("*.groovy")):
            src = p.read_text(encoding="utf-8")
            if not is_library_file(src):
                continue
            findings = run_rule(TestRule58LibHookContract._rule, src, p.name)
            assert findings == [], [f['title'] for f in findings]
            seen.add(p.stem[:-3] if p.stem.endswith("Lib") else p.stem)
        assert seen == set(LIB_CONTRACTS), f"rows {set(LIB_CONTRACTS)} vs libraries {seen}"
        # And the derivation is not vacuous: it does find the hooks of a known library.
        v2 = (libs_dir / "LevoitV2AirLib.groovy").read_text(encoding="utf-8")
        chain = [(libs_dir / f"{d}Lib.groovy").read_text(encoding="utf-8")
                 for d in LIB_CONTRACTS["LevoitV2Air"]["requires_libs"]]
        assert set(derive_required_hooks(v2, chain)) == {"getValidModes", "applyStatus"}

    # MUST-CATCH (half 2): a library that starts calling a new host method its row does not list,
    # and a row that lists a hook the library no longer calls.
    def test_library_contract_drift_fails(self):
        lib = (REPO_ROOT / "Drivers" / "Levoit" / "LevoitV2AirLib.groovy").read_text(encoding="utf-8")
        drifted = lib + "\ndef brandNewThing() { return newHostHook(1) }\n"
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, drifted, "LevoitV2AirLib"))
        assert any("newHostHook" in t for t in titles), titles
        stale = lib.replace("getValidModes()", "validModesList")
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, stale, "LevoitV2AirLib"))
        assert any("getValidModes" in t and "no longer calls" in t for t in titles), titles

    # MUST-CATCH (half 2): the library calls a hook with the declared arity AND another one. One
    # matching call must not pass the row: the host's definition binds only the declared count.
    # MUST-NOT-CATCH: every call at the declared arity (the real library), and a second call site at
    # that same arity.
    def test_library_calls_hook_with_mixed_arities_fails(self):
        lib = (REPO_ROOT / "Drivers" / "Levoit" / "LevoitV2AirLib.groovy").read_text(encoding="utf-8")
        mixed = lib + "\ndef extraCaller() { return getValidModes(1) }\n"
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, mixed, "LevoitV2AirLib"))
        assert any("getValidModes" in t and "[0, 1]" in t for t in titles), titles
        same = lib + "\ndef extraCaller() { return getValidModes() }\n"
        assert self._hook_titles(run_rule(TestRule58LibHookContract._rule, same, "LevoitV2AirLib")) == []
        assert self._hook_titles(run_rule(TestRule58LibHookContract._rule, lib, "LevoitV2AirLib")) == []

    # DOCUMENTED DECISION: hooks are single-arity by convention. A library calling applyStatus at
    # 1 and 0 args still FAILs (half 2), although a host could take both with an optional
    # parameter; on the driver side (half 1) such an optional parameter is accepted for the row's
    # single count (MUST-NOT-CATCH).
    def test_optional_host_parameter_does_not_exempt_mixed_library_calls(self):
        lib = (REPO_ROOT / "Drivers" / "Levoit" / "LevoitV2AirLib.groovy").read_text(encoding="utf-8")
        mixed = lib + "\ndef extraCaller() { applyStatus() }\n"
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, mixed, "LevoitV2AirLib"))
        assert any("applyStatus" in t and "[0, 1]" in t for t in titles), titles
        driver = textwrap.dedent("""\
            #include level99.LevoitDiagnostics
            #include level99.LevoitChildBase
            #include level99.LevoitV2Air
            metadata { definition(name: "Levoit Test Air", namespace: "NiklasGustafsson") {} }
            def on() { }
            def getValidModes() { [] }
            def applyStatus(status = null) { }
        """)
        assert self._hook_titles(run_rule(TestRule58LibHookContract._rule, driver, "LevoitTestAir")) == []

    def test_real_drivers_pass(self):
        from lint_rules.groovy_lite import clean_source
        from lint_rules.lib_hook_contract import check_rule58_lib_hook_contract
        bad = []
        for p in sorted((REPO_ROOT / "Drivers" / "Levoit").glob("*.groovy")):
            src = p.read_text(encoding="utf-8")
            _, cl = clean_source(src)
            bad += check_rule58_lib_hook_contract(path=p, raw_lines=src.splitlines(), cleaned_lines=cl,
                                                  raw_text=src, config={}, rel_base=REPO_ROOT)
        assert bad == [], [(f['file'], f['title']) for f in bad]

    VIRTUAL_LIKE = textwrap.dedent("""\
        #include level99.LevoitChildBase
        metadata { definition(name: "VeSync Integration Virtual", namespace: "x") {} }
        def sendBypassRequest(equipment, payload, Closure closure) { }
    """)

    def test_waiver_covers_only_its_listed_requirements(self):
        """The virtual parent's waivers cover ChildBase's on() and the Diagnostics dependency only:
        the same file including a family library is still held to that library's hooks."""
        name = "VeSyncIntegrationVirtual"
        assert self._hook_titles(run_rule(TestRule58LibHookContract._rule, self.VIRTUAL_LIKE, name)) == []
        with_family = self.VIRTUAL_LIKE.replace(
            "#include level99.LevoitChildBase", "#include level99.LevoitChildBase\n#include level99.LevoitV2Air")
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, with_family, name))
        assert any("'getValidModes()'" in t for t in titles), titles
        # the waivers are per file: another driver with the same shape is not waived
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, self.VIRTUAL_LIKE, "LevoitOther"))
        assert any("'on()'" in t for t in titles) and any("LevoitDiagnostics" in t for t in titles), titles

    @pytest.mark.parametrize("call", ["ensureSwitchOn()", "httpOk(resp)", "this.reportWriteFailure(t, r)",
                                      "reportWriteError(t, c)"])
    def test_waiver_precondition_is_self_checking(self, call):
        """must-catch: the waived virtual parent starts calling a ChildBase method that reaches
        on() / recordError(), so its waivers no longer hold."""
        src = self.VIRTUAL_LIKE + f"def x(resp) {{ {call} }}\n"
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "VeSyncIntegrationVirtual"))
        assert any("waivers no longer hold" in t for t in titles), titles

    def test_real_virtual_parent_meets_the_waiver_precondition(self):
        """The real VeSyncIntegrationVirtual calls none of the methods its waivers rule out
        (names in comments or strings do not count)."""
        from lint_rules.lib_hook_contract import waiver_preconditions, _blank
        import re as _re
        name = "VeSyncIntegrationVirtual.groovy"
        levoit = REPO_ROOT / "Drivers" / "Levoit"
        forbidden = waiver_preconditions(name, levoit)
        # Derived from ChildBase each run; today exactly these (the derivation is live).
        assert forbidden == ["ensureSwitchOn", "httpOk", "reportWriteError", "reportWriteFailure"], forbidden
        blank = _blank((levoit / name).read_text(encoding="utf-8"))
        called = [m for m in forbidden if _re.search(r'(?<![\w.$@])(?:this\.)?' + m + r'\s*\(', blank)]
        assert called == [], called

    def test_new_childbase_helper_reaching_on_is_a_precondition(self, tmp_path):
        """must-catch: a new ChildBase helper that reaches on() through another ChildBase method,
        called by the waived virtual parent, breaks the waiver (no hand-kept list to update)."""
        import shutil
        from lint_rules.groovy_lite import clean_source
        from lint_rules.lib_hook_contract import check_rule58_lib_hook_contract
        levoit = REPO_ROOT / "Drivers" / "Levoit"
        d = tmp_path / "Drivers" / "Levoit"
        d.mkdir(parents=True)
        for f in ("LevoitChildBaseLib.groovy", "LevoitDiagnosticsLib.groovy"):
            shutil.copy(levoit / f, d / f)
        with open(d / "LevoitChildBaseLib.groovy", "a", encoding="utf-8") as fh:
            fh.write("\ndef powerUpForProbe() { ensureSwitchOn() }\n")
        src = self.VIRTUAL_LIKE + "def probe() { powerUpForProbe() }\n"
        p = d / "VeSyncIntegrationVirtual.groovy"
        p.write_text(src, encoding="utf-8")
        _, cl = clean_source(src)
        titles = [f["title"] for f in check_rule58_lib_hook_contract(
            path=p, raw_lines=src.splitlines(), cleaned_lines=cl, raw_text=src, config={}, rel_base=tmp_path)]
        assert any("powerUpForProbe()" in t and "waivers no longer hold" in t for t in titles), titles

    def test_stale_waiver_fails(self):
        src = self.VIRTUAL_LIKE + "def on() { }\ndef recordError(m, c) { }\n"
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, src, "VeSyncIntegrationVirtual"))
        assert len([t for t in titles if "no longer matches" in t]) == 2, titles

    def test_derivation_sees_this_calls_handlers_and_per_method_locals(self):
        """must-catch (library half): a hook called as `this.x(`, a hook named by string in runIn,
        and a name that is a parameter of ONE method but called from another method."""
        lib = (REPO_ROOT / "Drivers" / "Levoit" / "LevoitV2AirLib.groovy").read_text(encoding="utf-8")
        drifted = lib + textwrap.dedent("""
            def addedA() { this.hookViaThis() }
            def addedB() { runIn(5, "hookViaRunIn") }
            def addedC(cbParam) { cbParam(1) }
            def addedD() { cbParam(2) }
        """)
        titles = self._hook_titles(run_rule(TestRule58LibHookContract._rule, drifted, "LevoitV2AirLib"))
        for hook in ("hookViaThis", "hookViaRunIn", "cbParam"):
            assert any(f"'{hook}()'" in t for t in titles), (hook, titles)


# ---------------------------------------------------------------------------
# Rule 30 — Direct log.X calls in driver body
# ---------------------------------------------------------------------------

class TestRule30DirectLogInDriver:
    # Good: all calls routed through helpers; no direct log.X in body.
    GOOD_MIGRATED = textwrap.dedent("""\
        #include level99.LevoitChildBase
        metadata { definition(name: "Test Driver", namespace: "ns", author: "a") {} }
        def applyStatus(status) {
            logDebug "some debug msg"
            logInfo "some info msg"
            logError "some error msg"
            logWarn "some warn msg"
            logAlways "always visible"
        }
        // logDebug, logInfo, etc. provided by lib
    """)

    # Good: helper method body legitimately contains log.X — must NOT be flagged.
    GOOD_HELPER_BODY = textwrap.dedent("""\
        metadata { definition(name: "Test Driver", namespace: "ns", author: "a") {} }
        def logDebug(msg) { if (settings?.debugOutput) log.debug msg }
        def logInfo(msg)  { if (settings?.descriptionTextEnable) log.info msg }
        def logError(msg) { log.error msg }
        void logDebugOff() { device.updateSetting("debugOutput", [type:"bool", value:false]) }
        def applyStatus(status) {
            logDebug "ok"
        }
    """)

    # Good: library file — direct log.X inside helper bodies is correct, rule must not fire.
    GOOD_LIBRARY_FILE = textwrap.dedent("""\
        library(name: "TestLib", namespace: "level99", author: "a", description: "d",
                importUrl: "http://example.com", documentationLink: "http://example.com")
        def logDebug(msg) { if (settings?.debugOutput) log.debug msg }
        def logInfo(msg)  { log.info msg }
    """)

    # Good: VeSyncIntegration.groovy is excluded by name.
    GOOD_PARENT_EXCLUDED = textwrap.dedent("""\
        metadata { definition(name: "VeSync Integration", namespace: "ns", author: "a") {} }
        def logInfo(msg) { if (settings?.descriptionTextEnable) log.info sanitize(msg) }
        def someMethod() { log.info "direct but excluded by filename" }
    """)

    # Bad: direct log.debug in driver body outside helper.
    BAD_DIRECT_LOG_DEBUG = textwrap.dedent("""\
        metadata { definition(name: "Test Driver", namespace: "ns", author: "a") {} }
        def applyStatus(status) {
            if (settings?.debugOutput) log.debug "raw diagnostic"
        }
        def logDebug(msg) { if (settings?.debugOutput) log.debug msg }
    """)

    # Bad: direct log.info in driver body (should use logInfo or logAlways).
    BAD_DIRECT_LOG_INFO = textwrap.dedent("""\
        metadata { definition(name: "Test Driver", namespace: "ns", author: "a") {} }
        def probeDevice() {
            log.info "probe result"
        }
        def logInfo(msg) { if (settings?.descriptionTextEnable) log.info msg }
    """)

    # Bad: direct log.error in driver body.
    BAD_DIRECT_LOG_ERROR = textwrap.dedent("""\
        metadata { definition(name: "Test Driver", namespace: "ns", author: "a") {} }
        def checkHttpResponse(action, resp) {
            log.error "${action}: ${resp.status}"
        }
        def logError(msg) { log.error msg }
    """)

    def test_migrated_driver_passes(self):
        findings = run_rule(check_rule30_direct_log_in_driver, self.GOOD_MIGRATED, "LevoitVital200S")
        assert not any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Migrated driver using lib helpers must pass RULE30"

    def test_helper_body_exempt(self):
        # Direct log.X inside def logDebug() / def logInfo() bodies must not be flagged.
        findings = run_rule(check_rule30_direct_log_in_driver, self.GOOD_HELPER_BODY, "LevoitVital200S")
        assert not any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "log.X inside helper method bodies must not trigger RULE30"

    def test_library_file_exempt(self):
        # Library files are excluded from RULE30.
        findings = run_rule(check_rule30_direct_log_in_driver, self.GOOD_LIBRARY_FILE, "LevoitChildBaseLib")
        assert not any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Library file log.X calls must not trigger RULE30"

    def test_parent_driver_excluded_by_name(self):
        # VeSyncIntegration.groovy is excluded.
        findings = run_rule(check_rule30_direct_log_in_driver, self.GOOD_PARENT_EXCLUDED, "VeSyncIntegration")
        assert not any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "VeSyncIntegration.groovy must be excluded from RULE30"

    def test_direct_log_debug_fails(self):
        findings = run_rule(check_rule30_direct_log_in_driver, self.BAD_DIRECT_LOG_DEBUG, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Direct log.debug in driver body must trigger RULE30"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE30_direct_log_in_driver')

    def test_direct_log_info_fails(self):
        findings = run_rule(check_rule30_direct_log_in_driver, self.BAD_DIRECT_LOG_INFO, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Direct log.info in driver body must trigger RULE30"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE30_direct_log_in_driver')

    def test_direct_log_error_fails(self):
        findings = run_rule(check_rule30_direct_log_in_driver, self.BAD_DIRECT_LOG_ERROR, "LevoitVital200S")
        assert any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Direct log.error in driver body must trigger RULE30"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE30_direct_log_in_driver')

    def test_notification_tile_excluded_by_name(self):
        # Notification Tile.groovy is excluded (logsOff() pattern, deferred).
        src = textwrap.dedent("""\
            metadata { definition(name: "Notification Tile", namespace: "ns", author: "a") {} }
            def deviceNotification(msg) {
                log.debug "raw debug in body"
            }
        """)
        findings = run_rule(
            check_rule30_direct_log_in_driver, src, "Notification Tile"
        )
        assert not any(f['rule_id'] == 'RULE30_direct_log_in_driver' for f in findings), \
            "Notification Tile.groovy must be excluded from RULE30"


# ---------------------------------------------------------------------------
# TestRule29LibraryNoBlockComment
# ---------------------------------------------------------------------------

class TestRule29LibraryNoBlockComment:
    """RULE29: /* */ block comments forbidden in Hubitat library files."""

    # ---- file-scope fixtures ----

    GOOD_MIT_ONLY = textwrap.dedent("""\
        /*
         * MIT License
         */

        library(
            name: "MyLib",
            namespace: "ns",
            author: "a"
        )

        // This is a line comment — fine.
        def foo() { return 1 }
    """)

    GOOD_BODY_LINE_COMMENTS_ONLY = textwrap.dedent("""\
        /*
         * MIT License
         */

        library(
            name: "MyLib",
            namespace: "ns",
            author: "a"
        )

        // Helper: does something useful.
        // Returns true on success.
        def foo() { return true }

        // Another helper.
        def bar() { return false }
    """)

    BAD_FILE_SCOPE_SECOND_BLOCK = textwrap.dedent("""\
        /*
         * MIT License
         */

        /* Second block comment before library() — forbidden */

        library(
            name: "MyLib",
            namespace: "ns",
            author: "a"
        )

        def foo() { return 1 }
    """)

    BAD_BODY_SCOPE_JAVADOC = textwrap.dedent("""\
        /*
         * MIT License
         */

        library(
            name: "MyLib",
            namespace: "ns",
            author: "a"
        )

        /**
         * This is a javadoc block after library() — forbidden in library files.
         */
        def foo() { return 1 }
    """)

    BAD_BODY_SCOPE_PLAIN_BLOCK = textwrap.dedent("""\
        /*
         * MIT License
         */

        library(
            name: "MyLib",
            namespace: "ns",
            author: "a"
        )

        /* A plain block comment after library() — also forbidden */
        def foo() { return 1 }
    """)

    GOOD_DRIVER_BODY_SCOPE_JAVADOC = textwrap.dedent("""\
        /*
         * MIT License
         */

        metadata {
            definition(name: "Levoit Driver", namespace: "level99", author: "a") {
                capability "Switch"
            }
        }

        /**
         * This is a javadoc block in a DRIVER file — RULE29 does not apply to drivers.
         */
        def foo() { return 1 }
    """)

    # ---- tests ----

    def test_good_mit_only_passes(self):
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.GOOD_MIT_ONLY, "LevoitChildBaseLib"
        )
        assert not findings, "Library with only MIT header /* */ must pass RULE29"

    def test_good_body_line_comments_only_passes(self):
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.GOOD_BODY_LINE_COMMENTS_ONLY, "LevoitChildBaseLib"
        )
        assert not findings, "Library with only // comments in body must pass RULE29"

    def test_file_scope_second_block_fails(self):
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.BAD_FILE_SCOPE_SECOND_BLOCK, "LevoitChildBaseLib"
        )
        assert any(f['rule_id'] == 'RULE29_library_block_comment_at_top' for f in findings), \
            "Second /* */ block before library() must fail RULE29 (file-scope)"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE29_library_block_comment_at_top')

    def test_body_scope_javadoc_fails(self):
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.BAD_BODY_SCOPE_JAVADOC, "LevoitChildBaseLib"
        )
        assert any(f['rule_id'] == 'RULE29_library_block_comment_in_body' for f in findings), \
            "/** */ javadoc block after library() must fail RULE29 (body-scope)"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE29_library_block_comment_in_body')

    def test_body_scope_plain_block_fails(self):
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.BAD_BODY_SCOPE_PLAIN_BLOCK, "LevoitChildBaseLib"
        )
        assert any(f['rule_id'] == 'RULE29_library_block_comment_in_body' for f in findings), \
            "/* */ plain block after library() must fail RULE29 (body-scope)"
        assert any(f['severity'] == 'FAIL' for f in findings if f['rule_id'] == 'RULE29_library_block_comment_in_body')

    def test_driver_file_body_scope_javadoc_exempt(self):
        # Driver files (definition() block) are not subject to RULE29.
        findings = run_rule(
            check_rule29_library_no_top_block_comment,
            self.GOOD_DRIVER_BODY_SCOPE_JAVADOC, "LevoitVital200S"
        )
        assert not findings, "Driver file /* */ blocks must be exempt from RULE29"


# ---------------------------------------------------------------------------
# TestLintExitCodes
# ---------------------------------------------------------------------------

class TestLintExitCodes:
    """Verify that the main entrypoint returns the right exit codes."""

    def test_help_does_not_crash(self):
        """Smoke test: lint.py --help returns 0."""
        import subprocess
        result = subprocess.run(
            [sys.executable, str(TESTS_DIR / 'lint.py'), '--help'],
            capture_output=True, text=True,
        )
        assert result.returncode == 0

    def test_json_output_is_valid_json(self):
        """--json produces parseable output."""
        import subprocess
        result = subprocess.run(
            [sys.executable, str(TESTS_DIR / 'lint.py'), '--json',
             '--paths', str(REPO_ROOT / 'Drivers' / 'Levoit')],
            capture_output=True, text=True,
            cwd=str(REPO_ROOT),
        )
        # Output must be valid JSON regardless of exit code
        data = json.loads(result.stdout)
        assert 'result' in data
        assert 'files_scanned' in data
        assert 'findings' in data
        assert data['result'] in ('PASS', 'FAIL', 'WARN')


# ---------------------------------------------------------------------------
# Post-collection severity hard-check in lint.py
# ---------------------------------------------------------------------------

class TestLintSeverityHardCheck:
    """
    Regression guard: lint._assert_all_severities_valid() must raise
    RuntimeError when any finding carries a missing or invalid severity.

    All tests call lint._assert_all_severities_valid() directly — the real
    extracted function from lint.py.  If that function's body were deleted or
    emptied, test_bad_severity_raises_runtime_error would FAIL, proving these
    tests are non-vacuous (they test the real code, not a local re-implementation).
    """

    def _import_lint(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("lint_hctest", TESTS_DIR / "lint.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def test_bad_severity_raises_runtime_error(self):
        """
        A finding with no severity key fed to _assert_all_severities_valid() MUST raise
        RuntimeError.  This is the shape a raw inline dict
        ``findings.append({"rule_id": "FAKE", "file": "x.groovy"})`` produces —
        get('severity') returns None, which was silently non-gating before the hard-check was added.
        """
        lint = self._import_lint()
        bad_finding = {"rule_id": "FAKE_RULE_NO_SEV", "file": "x.groovy", "line": 1}
        with pytest.raises(RuntimeError, match="invalid severity"):
            lint._assert_all_severities_valid([bad_finding])

    def test_bogus_string_severity_raises_runtime_error(self):
        """
        A finding with severity='ERROR' (wrong string) must also raise — confirms
        the check rejects all non-('FAIL','WARN') values, not just None.
        """
        lint = self._import_lint()
        bad_finding = {"rule_id": "FAKE_RULE_BAD_SEV", "severity": "ERROR",
                       "file": "x.groovy", "line": 1}
        with pytest.raises(RuntimeError, match="invalid severity"):
            lint._assert_all_severities_valid([bad_finding])

    def test_valid_fail_severity_does_not_raise(self):
        """A list containing only severity='FAIL' findings must NOT raise."""
        lint = self._import_lint()
        good = {"rule_id": "SOME_RULE", "severity": "FAIL", "file": "x.groovy", "line": 1}
        lint._assert_all_severities_valid([good])  # must not raise

    def test_valid_warn_severity_does_not_raise(self):
        """A list containing only severity='WARN' findings must NOT raise."""
        lint = self._import_lint()
        good = {"rule_id": "SOME_RULE", "severity": "WARN", "file": "x.groovy", "line": 1}
        lint._assert_all_severities_valid([good])  # must not raise

    def test_empty_list_does_not_raise(self):
        """Empty findings list (no findings at all) must NOT raise."""
        lint = self._import_lint()
        lint._assert_all_severities_valid([])  # must not raise

    def test_mixed_valid_and_bad_raises_on_bad(self):
        """
        A mixed list where the first finding is valid but the second has no severity
        must still raise — confirms the function iterates the whole list.
        """
        lint = self._import_lint()
        findings = [
            {"rule_id": "RULE_A", "severity": "FAIL", "file": "a.groovy", "line": 1},
            {"rule_id": "RULE_B", "file": "b.groovy", "line": 2},  # no severity key
        ]
        with pytest.raises(RuntimeError, match="invalid severity"):
            lint._assert_all_severities_valid(findings)


# ---------------------------------------------------------------------------
# Parity guard: make_finding_for_file severity gate
# ---------------------------------------------------------------------------

class TestMakeFindingForFileSeverityGate:
    """
    Parity guard: make_finding_for_file re-implements the severity gate inline
    (bypassing make_finding). This test verifies the inline gate raises ValueError
    on an invalid severity, keeping it in sync with make_finding's own gate.
    Nothing else tests make_finding_for_file's gate directly.
    """

    def test_invalid_severity_raises_value_error(self):
        """make_finding_for_file with severity='INFO' must raise ValueError."""
        from lint_rules._helpers import make_finding_for_file
        with pytest.raises(ValueError, match="invalid severity"):
            make_finding_for_file(
                severity='INFO',
                rule_id='TEST_GATE',
                title='test',
                file_str='Drivers/Levoit/SomeDriver.groovy',
                lineno=5,
                context='    def someMethod() {',
                why='why',
                fix='fix',
            )


# ---------------------------------------------------------------------------
# RULE38 — process-token scrub (authoritative form-set)
# ---------------------------------------------------------------------------

from lint_rules.process_token_scrub import check_rule38_process_token_scrub


class TestRule38ProcessTokenScrub:
    """
    RULE38: process-token labels must not appear in code or test comments.

    Must-catch: every form in the authoritative form-set fires a FAIL finding.
    Must-not-catch: external-provenance citations are explicitly suppressed.

    Non-vacuity contracts (both-ways):
      - must-catch assertions FAIL if the rule's pattern is reverted/narrowed.
      - must-not-catch assertions FAIL if the allowlist is removed.
    """

    # -----------------------------------------------------------------------
    # Helpers
    # -----------------------------------------------------------------------

    @staticmethod
    def _run_groovy(comment_line: str) -> list:
        """
        Invoke RULE38 against a minimal Groovy driver snippet containing the
        given comment line inside a method body.  Returns findings list.
        """
        src = (
            'metadata { definition(name:"TestDriver") { } }\n'
            f'def someMethod() {{\n'
            f'    {comment_line}\n'
            f'    hubBypass("get", [:])\n'
            f'}}\n'
        )
        return run_rule(check_rule38_process_token_scrub, src, "TestDriver.groovy")

    @staticmethod
    def _run_py(comment_line: str) -> list:
        """
        Invoke RULE38 against a minimal Python snippet containing the given
        comment line.  Returns findings list.
        """
        src = (
            'def some_function():\n'
            f'    {comment_line}\n'
            '    pass\n'
        )
        path = REPO_ROOT / 'tests' / 'lint_rules' / 'test_fixture.py'
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        return check_rule38_process_token_scrub(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    # -----------------------------------------------------------------------
    # C2 — this-fork process-LABEL shapes (the v2.10 C1 forms). Narrow by design;
    # bare `#<digits>` is intentionally NOT caught (it would FP on FIX #N / GAP #N /
    # Bug Pattern #N / Task #N / HA finding #N / pyvesync issue #N).
    # -----------------------------------------------------------------------

    def test_c2_catches_follow_up_form(self):
        assert self._run_groovy("// BP29 class-completion (#258 follow-up): the last NO-ON setter")
        assert self._run_py("# class-completion (#258 follow-up): the last setter")

    def test_c2_catches_lesson_form(self):
        assert self._run_groovy("// (#4 lesson: the else branch lives in the SHARED lib)")

    def test_c2_catches_classwide_form(self):
        assert self._run_groovy("// Cross-driver consistency (#258 class-wide): resetFilter / setTimer")

    def test_c2_catches_blocking_form(self):
        assert self._run_groovy("// BLOCKING #4: detectRealParent false-negative")

    def test_c2_catches_version_slash_issue_form(self):
        assert self._run_groovy("// Cross-driver consistency (v2.10 / #258): the remaining setters")

    def test_c2_does_not_catch_bug_pattern(self):
        # legit catalog reference — must NOT be flagged
        assert not self._run_groovy("// Bug Pattern #4 — setLevel uses V2-API field names")

    def test_c2_does_not_catch_fix_n_enumeration(self):
        # internal rule-doc enumeration (FIX #N / GAP #N) — must NOT be flagged
        assert not self._run_py("# FIX #3 -- per-emit check, not method-level")

    def test_c2_bare_hash_digit_in_python_caught(self):
        # C2 (a): a bare hash-digits ref in a .py comment with no internal-doc/external prefix
        # IS a this-fork issue ref -> caught.
        assert self._run_py("# closes the parser gap, see #258")

    def test_c2_bare_hash_digit_groovy_out_of_scope(self):
        # bare-hash-digits is the PYTHON variant only; a Groovy driver/spec comment is untouched.
        assert not self._run_groovy("// regression guards for angular maxima, ref 249")

    def test_c2_bare_hash_digit_internal_doc_not_caught(self):
        # Bug Pattern / FIX / GAP / Task prefixes suppress the bare-hash-digits match (internal-doc).
        assert not self._run_py("# Bug Pattern #142 -- a catalog ref, not a this-fork issue")
        assert not self._run_py("# FIX #3 and GAP #4 -- internal rule-doc enumeration")
        assert not self._run_py("# Task #142 -- left for the broader Spock-spec sweep TODO")

    def test_c2_does_not_catch_external_provenance_issue(self):
        # `pyvesync issue #296` stays suppressed (external provenance)
        assert not self._run_py("# Confirmed: pyvesync issue #296; minHumidityLevel 40")

    def test_c2_does_not_catch_python_numbered_list_comment(self):
        # A `#<digit>` that is the comment's leading text is a numbered-list item, not a this-fork
        # issue ref (`#` is the Python comment char). Must NOT be flagged, regardless of keywords.
        assert not self._run_py("#1. Parse the response envelope")
        assert not self._run_py("    #2. Check the inner status code")
        # ...but an INLINE bare-hash ref (not leading) is still a this-fork issue ref -> caught.
        assert self._run_py("# closes the parser gap, see #258")

    # -----------------------------------------------------------------------
    # Must-catch: Tier forms
    # -----------------------------------------------------------------------

    def test_catches_tier_n_spaced(self):
        """'// Tier 22' must be flagged — spaced Tier N form."""
        findings = self._run_groovy('// Tier 22 guard: ...')
        assert findings, "Expected RULE38 finding for 'Tier 22'"
        assert findings[0]['severity'] == 'FAIL'
        assert findings[0]['rule_id'] == 'RULE38_process_token_scrub'

    def test_catches_tier_hyphen(self):
        """'// Tier-22' must be flagged — hyphenated form."""
        findings = self._run_groovy('// Tier-22 guard')
        assert findings, "Expected RULE38 finding for 'Tier-22'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_tier_hash(self):
        """'// tier #22' must be flagged — hash form, case-insensitive."""
        findings = self._run_groovy('// tier #22 fix')
        assert findings, "Expected RULE38 finding for 'tier #22'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_bare_t_digits(self):
        """'// T11' must be flagged — bare abbreviation."""
        findings = self._run_groovy('// T11 QA finding')
        assert findings, "Expected RULE38 finding for 'T11'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_t_digits_alnum(self):
        """'// T21-A' must be flagged — T<digits>-<alnum> form."""
        findings = self._run_groovy('// T21-A: added guard')
        assert findings, "Expected RULE38 finding for 'T21-A'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_t11_hyphen_digit(self):
        """'// T11-1' must be flagged — T<digits>-<digit> form."""
        findings = self._run_groovy('// T11-1: parity test')
        assert findings, "Expected RULE38 finding for 'T11-1'"
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Must-catch: Sweep forms
    # -----------------------------------------------------------------------

    def test_catches_sweep_hash(self):
        """'// Sweep #16' must be flagged."""
        findings = self._run_groovy('// Sweep #16 remediation')
        assert findings, "Expected RULE38 finding for 'Sweep #16'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_sweep_spaced(self):
        """'// sweep 17' must be flagged — case-insensitive spaced form."""
        findings = self._run_groovy('// sweep 17 finding')
        assert findings, "Expected RULE38 finding for 'sweep 17'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_s_hash_digits(self):
        """'// S#16' must be flagged — compact S#N form."""
        findings = self._run_groovy('// S#16 PoC')
        assert findings, "Expected RULE38 finding for 'S#16'"
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Must-catch: PR / Issue forms (this-fork, Python files only)
    # NOTE: these use _run_py because PR/Issue patterns are only checked in
    # Python test/lint files, not in Groovy driver files.  See module docstring
    # in process_token_scrub.py for rationale.
    # -----------------------------------------------------------------------

    def test_catches_pr_hash(self):
        """'# PR #167' in a Python comment must be flagged — hash form."""
        findings = self._run_py('# PR #167 fixed this')
        assert findings, "Expected RULE38 finding for 'PR #167'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_pr_no_hash(self):
        """'# pr#4' in a Python comment must be flagged — no-space form."""
        findings = self._run_py('# pr#4 merged')
        assert findings, "Expected RULE38 finding for 'pr#4'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_issue_n(self):
        """'# Issue 2' in a Python comment must be flagged — no-hash form."""
        findings = self._run_py('# Issue 2: removed unused assignment')
        assert findings, "Expected RULE38 finding for 'Issue 2'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_issue_hash_n(self):
        """'# issue #296' in a Python comment must be flagged (no pyvesync context)."""
        findings = self._run_py('# issue #296: fixed polling')
        assert findings, "Expected RULE38 finding for 'issue #296'"
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Must-catch: QA-round labels
    # -----------------------------------------------------------------------

    def test_catches_lead_finding(self):
        """'// Lead-Finding-1' must be flagged."""
        findings = self._run_py('# Lead-Finding-1: parity guard')
        assert findings, "Expected RULE38 finding for 'Lead-Finding-1'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_round_n(self):
        """'// Round 3' must be flagged — QA round reference."""
        findings = self._run_groovy('// Round 3 fix: added null guard')
        assert findings, "Expected RULE38 finding for 'Round 3'"
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Must-catch: Bot names
    # -----------------------------------------------------------------------

    def test_catches_gemini_upper(self):
        """'// GEMINI' must be flagged — uppercase form."""
        findings = self._run_groovy('// GEMINI flagged this')
        assert findings, "Expected RULE38 finding for 'GEMINI'"
        assert findings[0]['severity'] == 'FAIL'

    def test_catches_gemini_lower(self):
        """'// gemini-code-assist' must be flagged."""
        findings = self._run_groovy('// gemini-code-assist review')
        assert findings, "Expected RULE38 finding for 'gemini-code-assist'"
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Must-NOT-catch: external-provenance allowlist (Python files)
    # These tests use _run_py to test the allowlist non-vacuously:
    # without the allowlist, each would be flagged as a PR/Issue process token.
    # -----------------------------------------------------------------------

    def test_allows_pyvesync_pr(self):
        """'# pyvesync PR #505' in Python comment must NOT be flagged."""
        findings = self._run_py('# see pyvesync PR #505 for context')
        assert not findings, (
            f"RULE38 must not flag pyvesync PR reference; got: {findings}"
        )

    def test_allows_pyvesync_issue(self):
        """'# pyvesync issue #296' in Python comment must NOT be flagged."""
        findings = self._run_py('# pyvesync issue #296 upstream fix')
        assert not findings, (
            f"RULE38 must not flag pyvesync issue reference; got: {findings}"
        )

    def test_allows_ha_pr(self):
        """'# HA PR #137544' in Python comment must NOT be flagged."""
        findings = self._run_py('# HA PR #137544 fix')
        assert not findings, (
            f"RULE38 must not flag HA PR reference; got: {findings}"
        )

    def test_allows_ha_issue(self):
        """'# HA issue #160387' in Python comment must NOT be flagged."""
        findings = self._run_py('# HA issue #160387 context')
        assert not findings, (
            f"RULE38 must not flag HA issue reference; got: {findings}"
        )

    def test_allows_homebridge(self):
        """'# Homebridge PR #12' in Python comment must NOT be flagged."""
        findings = self._run_py('# Homebridge PR #12 compat')
        assert not findings, (
            f"RULE38 must not flag Homebridge reference; got: {findings}"
        )

    def test_allows_smartthings(self):
        """'# SmartThings issue #5' in Python comment must NOT be flagged."""
        findings = self._run_py('# SmartThings issue #5 leftover')
        assert not findings, (
            f"RULE38 must not flag SmartThings reference; got: {findings}"
        )

    def test_allows_webdjoe(self):
        """'# webdjoe upstream PR #44' in Python comment must NOT be flagged."""
        findings = self._run_py('# webdjoe upstream PR #44 fix')
        assert not findings, (
            f"RULE38 must not flag webdjoe reference; got: {findings}"
        )

    def test_allows_niklasgustafs(self):
        """'# NiklasGustafsson PR #12' in Python comment must NOT be flagged."""
        findings = self._run_py('# ported from NiklasGustafsson upstream PR #12')
        assert not findings, (
            f"RULE38 must not flag NiklasGustafsson reference; got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-catch: bare 'upstream' must NOT suppress this-fork PR token
    # Non-vacuity: FAILS on pre-fix code (allowlist had 'upstream'), PASSES
    # after fix ('upstream' removed from allowlist).
    # -----------------------------------------------------------------------

    def test_still_flags_upstream_fork_pr(self):
        """'# upstream maintainer asked for PR #167 rework' must be flagged.
        Bare 'upstream' is not an external-provenance token — it co-occurs with
        this-fork process labels and must not suppress them."""
        findings = self._run_py('# upstream maintainer asked for PR #167 rework')
        assert findings, (
            "Expected RULE38 finding — bare 'upstream' must not suppress this-fork PR token"
        )
        assert findings[0]['severity'] == 'FAIL'

    # -----------------------------------------------------------------------
    # Scope: out-of-scope files must not be checked
    # -----------------------------------------------------------------------

    def test_out_of_scope_changelog(self):
        """CHANGELOG.md is out of scope — must not be checked."""
        src = '## [2.5] - 2026-05-04\n### Fixed\n- Tier 22 sweep completed\n'
        path = REPO_ROOT / 'CHANGELOG.md'
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        findings = check_rule38_process_token_scrub(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )
        assert not findings, (
            f"RULE38 must not scan CHANGELOG.md; got: {findings}"
        )

    def test_out_of_scope_contributing(self):
        """CONTRIBUTING.md is out of scope — must not be checked."""
        src = '### Comment-scrub\n\nSee Tier 22 example.\n'
        path = REPO_ROOT / 'CONTRIBUTING.md'
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        findings = check_rule38_process_token_scrub(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )
        assert not findings, (
            f"RULE38 must not scan CONTRIBUTING.md; got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Scope: non-comment code must not be flagged
    # -----------------------------------------------------------------------

    def test_no_flag_outside_comment(self):
        """Process token in string literal (not comment) must not be flagged."""
        findings = self._run_groovy('def x = "Tier 22"')
        assert not findings, (
            f"RULE38 must not flag process tokens outside comment regions; got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE25 — BP16 ensureDebugWatchdog call-site
# ---------------------------------------------------------------------------

class TestRule25DebugWatchdogCallSite:
    """
    RULE25 (Bug Pattern #16): every driver file under Drivers/Levoit/ must have at
    least one live call site for ensureDebugWatchdog().  Absence means debugOutput
    can stay permanently on after a hub reboot.

    Good path: driver contains ensureDebugWatchdog() invocation.
    Bad path:  driver has no such call — FAIL with severity == 'FAIL'.

    Both the definition line (``def ensureDebugWatchdog()``) and comment-only
    occurrences are excluded; only true invocations satisfy the check.
    """

    GOOD_HAS_CALL = textwrap.dedent("""\
        def update(status, nightLight) {
            ensureDebugWatchdog()
            applyStatus(status)
        }
        private void ensureDebugWatchdog() {
            if (!settings?.debugOutput) return
            if (state.debugEnabledAt == null) { state.debugEnabledAt = now(); return }
            if ((now() - state.debugEnabledAt) > 1800000) {
                device.updateSetting("debugOutput", [type: "bool", value: false])
                state.remove("debugEnabledAt")
            }
        }
    """)

    # A driver with ensureDebugWatchdog() only in its definition line and in a comment
    # — no live call site.
    BAD_NO_LIVE_CALL = textwrap.dedent("""\
        def update(status, nightLight) {
            // ensureDebugWatchdog() -- disabled for testing
            applyStatus(status)
        }
        private void ensureDebugWatchdog() {
            // placeholder
        }
    """)

    def test_good_passes(self):
        """Driver with a live ensureDebugWatchdog() call: no findings."""
        findings = run_rule(check_rule25_bp16_watchdog_call_site, self.GOOD_HAS_CALL)
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_bad_no_live_call_fails(self):
        """Driver missing any live ensureDebugWatchdog() call: FAIL with severity == 'FAIL'."""
        findings = run_rule(check_rule25_bp16_watchdog_call_site, self.BAD_NO_LIVE_CALL)
        rule25 = [f for f in findings if f['rule_id'] == 'RULE25_bp16_watchdog_call_site']
        assert rule25, "Expected RULE25_bp16_watchdog_call_site finding on driver with no live call"
        # W11 dead-gate assertion: finding MUST carry severity='FAIL' to gate lint --strict.
        assert any(f['severity'] == 'FAIL' for f in rule25), (
            f"RULE25 finding must carry severity='FAIL' to gate lint --strict; got: {rule25}"
        )

    def test_library_file_skipped(self):
        """Library files (using library() block) are skipped — they have no debug pref."""
        lib_src = textwrap.dedent("""\
            library(
                name: "SomeLib",
                namespace: "level99",
                author: "a"
            )
            def someMethod() { logDebug "hello" }
        """)
        findings = run_rule(
            check_rule25_bp16_watchdog_call_site, lib_src, "SomethingLib"
        )
        assert findings == [], "Library files must be excluded from RULE25"


# ---------------------------------------------------------------------------
# RULE31 — BP24-A state.switch dead branch
# ---------------------------------------------------------------------------

class TestRule31StateSwitchDeadBranch:
    """
    RULE31 (Bug Pattern #24-A): reading ``state.switch`` in a conditional is a
    permanently-dead guard because ``state.switch`` is never written anywhere in the
    codebase.  Power state is tracked only via ``device.currentValue('switch')``.

    Good path:  driver reads ``device.currentValue('switch')`` — correct pattern.
    Bad path:   driver reads ``state.switch`` in a comparison — FAIL.
    """

    GOOD_CORRECT_GUARD = textwrap.dedent("""\
        def cycleSpeed() {
            ensureSwitchOn()
            state.speed = nextSpeed()
            setSpeed(state.speed)
        }
    """)

    GOOD_CURRENTVALUE_GUARD = textwrap.dedent("""\
        def cycleSpeed() {
            if (!state.turningOn && device.currentValue("switch") != "on") on()
            state.speed = nextSpeed()
            setSpeed(state.speed)
        }
    """)

    # The classic BP24-A dead-branch pattern found in Core line cycleSpeed() prior to v2.5.
    BAD_STATE_SWITCH_READ = textwrap.dedent("""\
        def cycleSpeed() {
            state.speed = nextSpeed()
            if (state.switch == "off") { on() }
            setSpeed(state.speed)
        }
    """)

    BAD_STATE_SWITCH_NEQ = textwrap.dedent("""\
        def setSpeed(speed) {
            if (state.switch != "on") { on() }
            handleSpeed(speed)
        }
    """)

    def test_good_correct_guard_passes(self):
        """Using ensureSwitchOn() — no state.switch reads: no findings."""
        findings = run_rule(check_rule31_state_switch_dead_branch, self.GOOD_CORRECT_GUARD)
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_good_currentvalue_guard_passes(self):
        """device.currentValue('switch') read is correct — no state.switch: no findings."""
        findings = run_rule(check_rule31_state_switch_dead_branch, self.GOOD_CURRENTVALUE_GUARD)
        assert findings == [], f"Expected no findings, got: {findings}"

    def test_bad_state_switch_eq_fails(self):
        """``if (state.switch == 'off')`` is a dead branch — FAIL with severity == 'FAIL'."""
        findings = run_rule(check_rule31_state_switch_dead_branch, self.BAD_STATE_SWITCH_READ)
        rule31 = [f for f in findings if f['rule_id'] == 'RULE31_state_switch_dead_branch']
        assert rule31, "Expected RULE31_state_switch_dead_branch finding"
        # W11 dead-gate assertion: finding MUST carry severity='FAIL' to gate lint --strict.
        assert any(f['severity'] == 'FAIL' for f in rule31), (
            f"RULE31 finding must carry severity='FAIL' to gate lint --strict; got: {rule31}"
        )

    def test_bad_state_switch_neq_fails(self):
        """``if (state.switch != 'on')`` is also a dead branch — FAIL."""
        findings = run_rule(check_rule31_state_switch_dead_branch, self.BAD_STATE_SWITCH_NEQ)
        rule31 = [f for f in findings if f['rule_id'] == 'RULE31_state_switch_dead_branch']
        assert rule31, "Expected RULE31_state_switch_dead_branch finding on != form"
        assert any(f['severity'] == 'FAIL' for f in rule31), (
            f"RULE31 finding must carry severity='FAIL'; got: {rule31}"
        )


# ---------------------------------------------------------------------------
# RULE32 — BP24-B/C auto-on guard missing on SHOULD-ON commands
# ---------------------------------------------------------------------------

class TestRule32AutoOnGuardMissing:
    """
    RULE32 (Bug Pattern #24-B/C): SHOULD-ON configure-style commands (cycleSpeed,
    setFanSpeed, setSpeed, setMistLevel, setWarmMistLevel, setMode) that make a
    direct API call must have a preceding auto-on guard.

    Good path: method calls ensureSwitchOn() (canonical) or has inline
    device.currentValue("switch") + state.turningOn guard.
    Bad path:  API call without any guard — FAIL with severity == 'FAIL'.
    """

    GOOD_ENSURE_SWITCH_ON = textwrap.dedent("""\
        def cycleSpeed() {
            ensureSwitchOn()
            state.speed = nextSpeed()
            parent.sendBypassRequest(device, [
                data: [level: mapSpeedToInteger(state.speed), id: 0, type: "wind"],
                "method": "setLevel", "source": "APP"
            ]) { resp -> }
        }
    """)

    GOOD_INLINE_GUARD = textwrap.dedent("""\
        def setSpeed(speed) {
            if (!state.turningOn && device.currentValue("switch") != "on") on()
            parent.sendBypassRequest(device, [
                data: [level: mapSpeedToInteger(speed), id: 0, type: "wind"],
                "method": "setLevel", "source": "APP"
            ]) { resp -> }
        }
    """)

    # BP24-B: API call present, no guard at all.
    BAD_NO_GUARD = textwrap.dedent("""\
        def cycleSpeed() {
            state.speed = nextSpeed()
            parent.sendBypassRequest(device, [
                data: [level: mapSpeedToInteger(state.speed), id: 0, type: "wind"],
                "method": "setLevel", "source": "APP"
            ]) { resp -> }
        }
    """)

    def test_good_ensure_switch_on_passes(self):
        """ensureSwitchOn() present — RULE32 must not fire."""
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_ENSURE_SWITCH_ON)
        rule32 = [f for f in findings if f['rule_id'] == 'RULE32_auto_on_guard_missing']
        assert rule32 == [], f"Expected no RULE32 with ensureSwitchOn(), got: {rule32}"

    def test_good_inline_guard_passes(self):
        """Inline device.currentValue + state.turningOn guard present — RULE32 must not fire."""
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_INLINE_GUARD)
        rule32 = [f for f in findings if f['rule_id'] == 'RULE32_auto_on_guard_missing']
        assert rule32 == [], f"Expected no RULE32 with inline guard, got: {rule32}"

    def test_bad_no_guard_fails(self):
        """API call in SHOULD-ON method with no guard — FAIL with severity == 'FAIL'."""
        findings = run_rule(check_rule32_auto_on_guard_missing, self.BAD_NO_GUARD)
        rule32 = [f for f in findings if f['rule_id'] == 'RULE32_auto_on_guard_missing']
        assert rule32, (
            "Expected RULE32_auto_on_guard_missing finding on cycleSpeed() with no guard"
        )
        # W11 dead-gate assertion: finding MUST carry severity='FAIL' to gate lint --strict.
        assert any(f['severity'] == 'FAIL' for f in rule32), (
            f"RULE32 finding must carry severity='FAIL' to gate lint --strict; got: {rule32}"
        )


# ---------------------------------------------------------------------------
# End-to-end call-site regression guard for _assert_all_severities_valid
# ---------------------------------------------------------------------------

class TestLintMainInvalidSeverityAborts:
    """
    Proves that the CALL to _assert_all_severities_valid at lint.py:~505
    (not just its function body) is what terminates a run carrying a bad severity.

    The existing TestLintSeverityHardCheck tests call the function directly —
    they verify the function body is correct but cannot detect if the call line
    were deleted while the body remained.

    This guard addresses a vacuity that was empirically discovered: an earlier
    version used a `code != 0` discriminator that was satisfied by incidental
    LINT_UNUSED_EXEMPTION WARN findings in strict mode even when the choke-point
    call was deleted.  The fix:
    (a) Uses an empty exemptions config so no LINT_UNUSED_EXEMPTION noise fires.
    (b) Asserts RuntimeError specifically — any SystemExit (code 0 or non-zero)
        is a test FAILURE, meaning the choke-point did NOT fire.

    Deletion proof: with `pass` replacing the call at lint.py:~505, lint.main()
    runs to completion (no FAILs or WARNs in the clean temp tree, empty config),
    emits sys.exit(0), which is a SystemExit — pytest.raises(RuntimeError) FAILs
    as required, proving this guard is non-vacuous.
    """

    def test_bad_severity_in_rule_aborts_lint_main(self, monkeypatch, tmp_path):
        """
        Proves that the CALL to _assert_all_severities_valid at lint.py:~505
        (not just its function body) terminates a run carrying a bad severity
        — by asserting a RuntimeError with the specific 'invalid severity'
        message, NOT a SystemExit of any code.

        Vacuity fix: the prior discriminator (`code != 0`) was satisfied by
        incidental LINT_UNUSED_EXEMPTION WARN findings in strict mode even when the
        choke-point call was deleted, making the guard empirically false-green.

        This version:
        (a) Points lint at a private temp config with ZERO exemptions so no
            LINT_UNUSED_EXEMPTION WARNs can fire — eliminating all incidental
            exit-1 paths.
        (b) Asserts specifically RuntimeError with 'invalid severity' in the message.
            Any SystemExit (regardless of code) is treated as a TEST FAILURE,
            meaning the choke-point did NOT fire.

        Deletion proof: with the _assert_all_severities_valid(all_findings) call
        at lint.py:~505 replaced by `pass`, lint.main() runs to completion with an
        INFO finding, exits via sys.exit(0) (no FAILs, no WARNs in temp tree, no
        strict WARNs because config is empty), which is a SystemExit(0) — the
        `with pytest.raises(RuntimeError)` block then FAILS as expected, proving
        the guard is non-vacuous.
        """
        import importlib.util

        # --- Build a minimal temp driver tree with an empty exemption config ---
        drivers_dir = tmp_path / "Drivers" / "Levoit"
        drivers_dir.mkdir(parents=True)
        (drivers_dir / "Dummy.groovy").write_text(
            'metadata { definition(name: "Dummy") {} }', encoding='utf-8'
        )
        # Empty exemptions config — no LINT_UNUSED_EXEMPTION noise can fire.
        empty_cfg = tmp_path / "empty_lint_config.yaml"
        empty_cfg.write_text("exemptions: []\n", encoding='utf-8')

        # Load lint as a fresh module instance so monkeypatching is isolated.
        spec = importlib.util.spec_from_file_location("lint_t12", TESTS_DIR / "lint.py")
        lint_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lint_mod)

        # Inject a rule that emits a raw dict with severity='INFO' — bypassing
        # make_finding's ValueError gate to simulate a future rule that
        # hand-constructs findings without the helper's validation.
        def _bad_rule(path, raw_lines, cleaned_lines, raw_text, config, rel_base):
            return [{'severity': 'INFO', 'rule_id': 'T12_BAD_SEV', 'title': 'test',
                      'file': str(path), 'line': 1, 'context': '', 'why': '', 'fix': ''}]

        monkeypatch.setattr(lint_mod, '_collect_per_file_rules', lambda: [_bad_rule])
        monkeypatch.setattr(lint_mod, '_collect_repo_level_rules', lambda: [])

        # Point sys.argv at our temp tree with the empty exemptions config.
        # --strict is intentionally OMITTED: with an empty config there are no
        # WARN findings, so strict vs non-strict makes no difference — the only
        # possible non-zero exit is the RuntimeError from the choke-point.
        monkeypatch.setattr(sys, 'argv', [
            'lint.py',
            '--paths', str(tmp_path),
            '--config', str(empty_cfg),
        ])

        # MUST raise RuntimeError with 'invalid severity' in the message.
        # A SystemExit of ANY code (0 or non-zero) means the choke-point did
        # NOT fire — that is the exact failure this test guards against.
        with pytest.raises(RuntimeError) as exc_info:
            lint_mod.main()

        assert 'invalid severity' in str(exc_info.value).lower() or \
               'lint internal error' in str(exc_info.value).lower(), (
            f"RuntimeError was raised but message did not contain expected choke-point "
            f"text. Got: {exc_info.value!r}. The choke-point message changed — "
            f"update this assertion to match the new wording."
        )


# ---------------------------------------------------------------------------
# Severity-asserting tests for previously untested FAIL rules
# ---------------------------------------------------------------------------

class TestRule23DriverAppOnlyApi:
    """
    RULE23 (Bug Pattern #15): subscribe() and unsubscribe() in driver code.
    Good path: neither call present.
    Bad path: subscribe() present in driver code — FAIL.
    """
    from lint_rules.driver_app_only_api import check_rule23_driver_app_only_api

    GOOD = textwrap.dedent("""\
        def setupPoll() {
            schedule("0/30 * * * * ?", "updateDevices")
        }
    """)

    BAD = textwrap.dedent("""\
        def initialize() {
            subscribe(location, "systemStart", restartHandler)
        }
    """)

    def test_good_passes(self):
        from lint_rules.driver_app_only_api import check_rule23_driver_app_only_api
        findings = run_rule(check_rule23_driver_app_only_api, self.GOOD)
        assert findings == [], f"Expected no findings on clean source, got: {findings}"

    def test_bad_subscribe_fails(self):
        from lint_rules.driver_app_only_api import check_rule23_driver_app_only_api
        findings = run_rule(check_rule23_driver_app_only_api, self.BAD)
        rule23 = [f for f in findings if f['rule_id'] == 'RULE23_driver_app_only_api']
        assert rule23, "Expected RULE23 finding on driver source with subscribe()"
        assert any(f['severity'] == 'FAIL' for f in rule23), (
            f"RULE23 finding must carry severity='FAIL'; got: {rule23}"
        )


class TestRule24AgentPointerIntegrity:
    """
    RULE24: broken section pointer in .claude/agents/*.md.
    Good path: pointer to a real section.
    Bad path: pointer to a non-existent section — FAIL.
    """

    def _run_rule24(self, src, fname):
        """Run RULE24 on source with a path under .claude/agents/ so the rule triggers."""
        from lint_rules.agent_pointer_integrity import check_rule24_agent_pointer_integrity
        from lint_rules.groovy_lite import clean_source
        path = REPO_ROOT / ".claude" / "agents" / fname
        raw_lines = src.splitlines()
        _, cleaned_lines = clean_source(src)
        return check_rule24_agent_pointer_integrity(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    GOOD = textwrap.dedent("""\
        See `CONTRIBUTING.md` "Codebase orientation"
    """)

    # Two blank lines before the pointer put it on line 3:
    #   line 1: (blank)
    #   line 2: (blank)
    #   line 3: See `CONTRIBUTING.md` "..."   ← lineno = 3 (from enumerate(raw_lines, 1))
    # Regression guard for the make_finding_for_file context-preservation fix:
    # old make_finding_for_file with raw_lines=[ctx] and lineno=3:
    #   range(max(0,3-2), min(1,3+1)) = range(1, 1) → empty → context blanked.
    # Fixed: make_finding_for_file now stores context directly → non-empty.
    # Verified arithmetic: range(1, min(1, 4)) = range(1, 1) = [] (empty). ✓
    BAD = textwrap.dedent("""\


        See `CONTRIBUTING.md` "Nonexistent Section That Does Not Exist XYZ987"
    """)

    def test_good_passes(self):
        # Only passes if CONTRIBUTING.md has the section. Use the real file.
        # If CONTRIBUTING.md doesn't exist we get WARN (not FAIL) — still passes test.
        findings = self._run_rule24(self.GOOD, "test_agent.md")
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], f"Expected no FAIL findings on clean pointer, got: {fail_findings}"

    def test_bad_broken_pointer_fails(self):
        findings = self._run_rule24(self.BAD, "test_agent.md")
        rule24 = [f for f in findings if f['rule_id'] == 'RULE24_broken_section_pointer']
        assert rule24, (
            "Expected RULE24_broken_section_pointer finding on non-existent section pointer"
        )
        assert any(f['severity'] == 'FAIL' for f in rule24), (
            f"RULE24_broken_section_pointer must carry severity='FAIL'; got: {rule24}"
        )
        # Regression guard for the make_finding_for_file context-preservation fix:
        # pointer is on line 3 of BAD fixture; old make_finding_for_file:
        # range(1, min(1,4))=range(1,1)=[] → context blanked.
        # This assert FAILs if the context-preservation fix is reverted.
        assert any(f['context'] for f in rule24), (
            "Regression: context blanked for RULE24_broken_section_pointer at lineno=3 "
            "(range(1,min(1,4))=[] in old make_finding_for_file → should be non-empty post-fix)"
        )


class TestRule18ManifestConsistency:
    """
    RULE18: levoitManifest.json must exist and cover every .groovy driver.
    Good path: manifest present and consistent.
    Bad path: manifest missing — FAIL.
    """

    def test_good_manifest_passes(self):
        """Real repo root has a valid manifest — rule must produce no FAIL findings."""
        from lint_rules.manifest_consistency import check_rule18_manifest_consistency
        findings = check_rule18_manifest_consistency(repo_root=REPO_ROOT, config={})
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], (
            f"Expected no FAIL on real manifest; got: {fail_findings}"
        )

    def test_missing_manifest_fails(self):
        """No levoitManifest.json in temp dir — FAIL with severity='FAIL'."""
        from lint_rules.manifest_consistency import check_rule18_manifest_consistency
        with tempfile.TemporaryDirectory() as td:
            fake_root = Path(td)
            (fake_root / "Drivers" / "Levoit").mkdir(parents=True)
            findings = check_rule18_manifest_consistency(repo_root=fake_root, config={})
        rule18 = [f for f in findings if f['rule_id'] == 'RULE18_manifest_missing']
        assert rule18, "Expected RULE18_manifest_missing finding when manifest absent"
        assert any(f['severity'] == 'FAIL' for f in rule18), (
            f"RULE18 finding must carry severity='FAIL'; got: {rule18}"
        )


class TestRule19DocSync:
    """
    RULE19: readme.md must document every driver.
    Good path: readme exists and mentions the driver.
    Bad path: readme missing — FAIL.
    """

    def test_good_readme_passes(self):
        """Real repo root has readme.md — rule must produce no FAIL findings."""
        from lint_rules.doc_sync import check_rule19_doc_sync
        findings = check_rule19_doc_sync(repo_root=REPO_ROOT, config={})
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], (
            f"Expected no FAIL on real readme; got: {fail_findings}"
        )

    def test_missing_readme_fails(self):
        """No readme.md present — FAIL with severity='FAIL'."""
        from lint_rules.doc_sync import check_rule19_doc_sync
        with tempfile.TemporaryDirectory() as td:
            fake_root = Path(td)
            drivers_dir = fake_root / "Drivers" / "Levoit"
            drivers_dir.mkdir(parents=True)
            # Add a driver file that would require a readme entry
            (drivers_dir / "LevoitVital200S.groovy").write_text(
                'metadata { definition(name: "Levoit Vital 200S Air Purifier") {} }',
                encoding='utf-8',
            )
            findings = check_rule19_doc_sync(repo_root=fake_root, config={})
        rule19 = [f for f in findings if f['severity'] == 'FAIL']
        assert rule19, "Expected FAIL finding when readme.md is absent"
        assert any(f['rule_id'].startswith('RULE19') for f in rule19), (
            f"Expected a RULE19 FAIL finding; got: {rule19}"
        )


class TestRule20VersionLockstep:
    """
    RULE20: every driver's version must match levoitManifest.json.
    Good path: real repo passes (all drivers at matching version).
    Bad path: driver version differs from manifest — FAIL.
    """

    def test_good_version_passes(self):
        """Real repo root — rule must produce no FAIL findings."""
        from lint_rules.version_lockstep import check_rule20_version_lockstep
        findings = check_rule20_version_lockstep(repo_root=REPO_ROOT, config={})
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], (
            f"Expected no FAIL on real codebase; got: {fail_findings}"
        )

    def test_version_mismatch_fails(self):
        """Driver version != manifest version — FAIL with severity='FAIL'."""
        from lint_rules.version_lockstep import check_rule20_version_lockstep
        with tempfile.TemporaryDirectory() as td:
            fake_root = Path(td)
            drivers_dir = fake_root / "Drivers" / "Levoit"
            drivers_dir.mkdir(parents=True)
            # Manifest at version "9.9.9"
            import json as _json
            manifest = {
                "packageName": "Test",
                "version": "9.9.9",
                "drivers": [
                    {
                        "id": "aaaaaaaa-0000-0000-0000-000000000001",
                        "name": "Test Driver",
                        "namespace": "level99",
                        "location": "https://example.com/TestDriver.groovy",
                        "required": True,
                    }
                ],
            }
            (fake_root / "levoitManifest.json").write_text(
                _json.dumps(manifest), encoding='utf-8'
            )
            # Driver at version "1.0.0" — intentional mismatch.
            # Two leading comment lines pad the file so `definition(` lands on line 4:
            #   line 1: // padding comment A
            #   line 2: // padding comment B
            #   line 3: metadata {
            #   line 4: definition(   ← def_lineno = 4
            # Regression guard for the make_finding_for_file context-preservation fix:
            # old make_finding_for_file with raw_lines=[ctx] and lineno=4:
            #   range(max(0,4-2), min(1,4+1)) = range(2, 1) → empty → context blanked.
            # Fixed: make_finding_for_file now stores context directly → non-empty.
            # Verified arithmetic: range(2, min(1, 5)) = range(2, 1) = [] (empty). ✓
            (drivers_dir / "TestDriver.groovy").write_text(
                textwrap.dedent("""\
                    // padding comment A
                    // padding comment B
                    metadata {
                        definition(
                            name: "Test Driver",
                            namespace: "level99",
                            version: "1.0.0") {
                        }
                    }
                """),
                encoding='utf-8',
            )
            findings = check_rule20_version_lockstep(repo_root=fake_root, config={})
        rule20 = [f for f in findings if f['rule_id'] == 'RULE20_version_drift']
        assert rule20, "Expected RULE20_version_drift finding for version mismatch"
        assert any(f['severity'] == 'FAIL' for f in rule20), (
            f"RULE20 finding must carry severity='FAIL'; got: {rule20}"
        )
        # Regression guard for the make_finding_for_file context-preservation fix:
        # fixture yields def_lineno=4 (definition( at line 4 of the padded source).
        # Old make_finding_for_file: range(2, min(1,5))=range(2,1)=[] → context blanked.
        # This assert FAILs if the context-preservation fix is reverted.
        assert any(f['context'] for f in rule20), (
            "Regression: context blanked for RULE20_version_drift at lineno=4 "
            "(range(2,min(1,5))=[] in old make_finding_for_file → should be non-empty post-fix)"
        )


class TestRule21ReadmeDevicesSync:
    """
    RULE21: every driver must appear in README.md's Supported devices section.
    Good path: real repo passes.
    Bad path: driver not in README — FAIL.
    """

    def test_good_readme_passes(self):
        """Real repo root — rule must produce no FAIL findings."""
        from lint_rules.readme_devices_sync import check_rule21_readme_devices_sync
        findings = check_rule21_readme_devices_sync(repo_root=REPO_ROOT, config={})
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], (
            f"Expected no FAIL on real codebase; got: {fail_findings}"
        )

    def test_driver_missing_from_readme_fails(self):
        """Driver present in Drivers/ but not in README — FAIL with severity='FAIL'."""
        from lint_rules.readme_devices_sync import check_rule21_readme_devices_sync
        with tempfile.TemporaryDirectory() as td:
            fake_root = Path(td)
            drivers_dir = fake_root / "Drivers" / "Levoit"
            drivers_dir.mkdir(parents=True)
            # Driver with a distinctive name not in the README.
            # Two leading comment lines pad the file so `definition(` lands on line 4:
            #   line 1: // padding comment A
            #   line 2: // padding comment B
            #   line 3: metadata {
            #   line 4: definition(   ← def_lineno = 4
            # Regression guard for the make_finding_for_file context-preservation fix:
            # old make_finding_for_file with raw_lines=[ctx] and lineno=4:
            #   range(max(0,4-2), min(1,4+1)) = range(2, 1) → empty → context blanked.
            # Fixed: make_finding_for_file now stores context directly → non-empty.
            (drivers_dir / "LevoitTestXXX999.groovy").write_text(
                textwrap.dedent("""\
                    // padding comment A
                    // padding comment B
                    metadata {
                        definition(
                            name: "Levoit Test XXX999 Purifier",
                            namespace: "NiklasGustafsson",
                            version: "1.0") {
                        }
                    }
                """),
                encoding='utf-8',
            )
            # README that does NOT mention "Levoit Test XXX999 Purifier"
            (fake_root / "README.md").write_text(
                textwrap.dedent("""\
                    ## Supported devices

                    | Device | Notes |
                    | --- | --- |
                    | **Levoit Core 200S** | Supported |
                """),
                encoding='utf-8',
            )
            findings = check_rule21_readme_devices_sync(repo_root=fake_root, config={})
        rule21 = [f for f in findings if f['severity'] == 'FAIL']
        assert rule21, "Expected FAIL finding when driver not in README"
        assert any(f['rule_id'].startswith('RULE21') for f in rule21), (
            f"Expected a RULE21 FAIL finding; got: {rule21}"
        )
        # Regression guard for the make_finding_for_file context-preservation fix:
        # fixture yields def_lineno=4; old make_finding_for_file:
        # range(2, min(1,5))=range(2,1)=[] → context blanked.
        # This assert FAILs if the context-preservation fix is reverted.
        assert any(f['context'] for f in rule21), (
            "Regression: context blanked for RULE21 finding at lineno=4 "
            "(range(2,min(1,5))=[] in old make_finding_for_file → should be non-empty post-fix)"
        )


class TestRule22WhitelistParity:
    """
    RULE22: isLevoitClimateDevice() must cover every prefix from deviceType().
    Good path: real VeSyncIntegration.groovy passes.
    Bad path: prefix in deviceType() but missing from isLevoitClimateDevice() — FAIL.
    """

    def test_good_parity_passes(self):
        """Real repo root — rule must produce no FAIL findings."""
        from lint_rules.whitelist_parity import check_rule22_whitelist_parity
        findings = check_rule22_whitelist_parity(repo_root=REPO_ROOT, config={})
        fail_findings = [f for f in findings if f['severity'] == 'FAIL']
        assert fail_findings == [], (
            f"Expected no FAIL on real codebase; got: {fail_findings}"
        )

    def test_missing_whitelist_prefix_fails(self):
        """Prefix in deviceType() absent from isLevoitClimateDevice() — FAIL."""
        from lint_rules.whitelist_parity import check_rule22_whitelist_parity
        with tempfile.TemporaryDirectory() as td:
            fake_root = Path(td)
            drivers_dir = fake_root / "Drivers" / "Levoit"
            drivers_dir.mkdir(parents=True)
            # Parent driver: deviceType has "ZZZZ-" prefix, whitelist doesn't
            parent_src = textwrap.dedent("""\
                metadata {
                    definition(name: "VeSync Integration", namespace: "NiklasGustafsson", version: "1.0") {}
                }

                private String deviceType(String code) {
                    switch (code) {
                        case { it.startsWith("ZZZZ-") }: return "TestDevice"
                        default: return "GENERIC"
                    }
                }

                private boolean isLevoitClimateDevice(String code) {
                    return (code.startsWith("AAAA-"))
                }
            """)
            (drivers_dir / "VeSyncIntegration.groovy").write_text(parent_src, encoding='utf-8')
            findings = check_rule22_whitelist_parity(repo_root=fake_root, config={})
        rule22 = [f for f in findings if f['severity'] == 'FAIL']
        assert rule22, "Expected FAIL finding when prefix in deviceType() missing from whitelist"
        assert any(f['rule_id'].startswith('RULE22') for f in rule22), (
            f"Expected a RULE22 FAIL finding; got: {rule22}"
        )
        # NOTE: no context-preservation regression guard here. RULE22 prefix/literal findings
        # are emitted with hardcoded lineno=0 (see whitelist_parity.py). At lineno=0 the old
        # make_finding_for_file produced range(0, min(1,1))=range(0,1)=[0] → raw_lines[0]
        # = the hardcoded context string → context was always preserved, even before the fix.
        # The context-preservation fix only changed behaviour for lineno>2; lineno=0 was
        # never the broken path.


# ---------------------------------------------------------------------------
# Verifier internals — _strip_comments_and_strings
# ---------------------------------------------------------------------------

class TestStripCommentsAndStrings:
    """
    Persisted pytest suite for check_bp24_classification._strip_comments_and_strings.

    Covers ALL handled literal/comment forms including Groovy slashy strings
    and dollar-slashy strings (slashy-opener regression guards).

    Non-vacuity contracts (slashy-opener regression guards):
      - test_slashy_with_embedded_block_comment_* tests MUST FAIL when
        slashy-string detection is removed from _strip_comments_and_strings
        and replaced with code that dispatches // then /* without a prior
        slashy check.
      - These are the load-bearing slashy-opener regression guards.
    """

    @staticmethod
    def _strip(text: str) -> str:
        from _groovy_lex import _strip_comments_and_strings
        return _strip_comments_and_strings(text)

    # ---- // line comment ----

    def test_line_comment_removed(self):
        """// comment text must be stripped; trailing newline preserved."""
        out = self._strip('int x = 1 // some safeIntArg(x) comment\nreturn x\n')
        assert 'safeIntArg(' not in out
        assert 'return x' in out

    def test_line_comment_at_eof_removed(self):
        """// comment with no trailing newline must be stripped (break path)."""
        out = self._strip('int x = 1 // trailing')
        assert 'trailing' not in out

    # ---- /* */ block comment ----

    def test_block_comment_removed(self):
        """/* */ block comment must be stripped; embedded safeIntArg must not survive."""
        src = 'def x = 1\n/* safeIntArg(x) is described here */\nreturn x\n'
        out = self._strip(src)
        assert 'safeIntArg(' not in out
        assert 'return x' in out

    def test_block_comment_newlines_preserved(self):
        """Block comment spanning multiple lines must preserve line count."""
        src = 'a\n/* line1\nline2\nline3 */\nb\n'
        out = self._strip(src)
        assert out.count('\n') == src.count('\n')

    def test_unterminated_block_comment_truncates(self):
        """Unterminated /* is treated as rest-of-input stripped (break path)."""
        out = self._strip('int x = 1\n/* never closed\nsafeIntArg(x)\n')
        assert 'safeIntArg(' not in out

    # ---- terminated block comment mentioning safeIntArg (must strip; real call on a later line must survive) ----

    def test_terminated_comment_mentioning_safeintarg_stripped(self):
        """
        A terminated /* */ comment that mentions safeIntArg must be stripped,
        and the real safeIntArg call on a LATER line must survive.

        Regression guard: the verifier must not treat comment text mentioning
        safeIntArg as evidence the primary param is coerced.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    // safeIntArg( would be used here if this were a numeric setter\n'
            '    /* exclude: safeIntArg(onOff) is in this comment only */\n'
            '    Integer sw = (onOff == "on") ? 1 : 0\n'
            '    hubBypass("setDryingMode", [autoDryingSwitch: sw])\n'
            '}\n'
        )
        out = self._strip(src)
        # The comment-embedded safeIntArg must be stripped.
        # There is no real safeIntArg call in the code — after stripping, none
        # should appear.
        assert 'safeIntArg(' not in out, (
            "Terminated comment mentioning safeIntArg must be stripped; "
            f"survived in stripped output: {out!r}"
        )

    # ---- Double-quoted strings ----

    def test_double_quoted_string_contents_stripped(self):
        """String literal contents must be replaced; outer quotes preserved."""
        out = self._strip('def s = "safeIntArg(x) inside string"\nreturn s\n')
        assert 'safeIntArg(' not in out
        assert '""' in out  # placeholder present

    def test_double_quoted_escaped_quote(self):
        """Escaped \" inside a string must not close the string prematurely."""
        out = self._strip(r'def s = "he said \"safeIntArg(x)\"" + y')
        assert 'safeIntArg(' not in out

    # ---- Triple-quoted strings ----

    def test_triple_quoted_string_stripped(self):
        """Triple-quoted string contents must be stripped."""
        src = 'def s = """multi\nline\nsafeIntArg(x)"""\nreturn s\n'
        out = self._strip(src)
        assert 'safeIntArg(' not in out

    def test_triple_quoted_newlines_preserved(self):
        """Triple-quoted string must preserve line count via placeholder."""
        src = 'def s = """line1\nline2\nline3"""\nend\n'
        out = self._strip(src)
        assert out.count('\n') == src.count('\n')

    # ---- Single-quoted strings ----

    def test_single_quoted_string_stripped(self):
        """Single-quoted string contents must be stripped."""
        out = self._strip("def s = 'safeIntArg(x)'\nreturn s\n")
        assert 'safeIntArg(' not in out

    # ---- GString ${...} ----

    def test_gstring_expression_contents_stripped(self):
        """GString body including ${...} is stripped as part of the string literal."""
        out = self._strip('def s = "value: ${safeIntArg(x)}"\n')
        assert 'safeIntArg(' not in out

    # ---- Escape sequences ----

    def test_escape_sequences_inside_double_quote(self):
        """\\n, \\t, \\\\ inside string must not cause premature string close."""
        out = self._strip(r'def s = "a\nb\tc\\safeIntArg(x)"' + '\nreturn\n')
        assert 'safeIntArg(' not in out

    # ---- Dollar-slashy strings ----

    def test_dollar_slashy_stripped(self):
        """Dollar-slashy string $/.../$  body must be stripped."""
        src = 'def re = $/safeIntArg(x) inside dollar-slashy/$\nreturn\n'
        out = self._strip(src)
        assert 'safeIntArg(' not in out

    def test_dollar_slashy_with_embedded_block_comment_chars_stripped(self):
        """
        Dollar-slashy string containing /* must NOT open a block comment.

        If the dollar-slashy check fires BEFORE the /* check (correct), the
        entire string is consumed as a literal and safeIntArg on a later line
        survives in the stripped output.

        Regression guard (dollar-slashy variant): removing the dollar-slashy
        check causes $/ to be emitted as '$' then '/' where '/' may or may not
        enter slashy-string mode depending on context — but the embedded '/*'
        is then encountered as a bare / followed by *, which opens a block
        comment, truncating the remaining source including the real safeIntArg
        call.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    def re = $/a /* b/$\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'safeIntArg(seconds' in out, (
            "safeIntArg(seconds must survive stripping when dollar-slashy "
            "string contains /* — dollar-slashy must be consumed before /* dispatch. "
            f"Got stripped output: {out!r}"
        )

    # ---- Slashy strings (slashy-opener core regression guards) ----

    def test_slashy_stripped(self):
        """Groovy slashy string /.../  body must be stripped."""
        src = 'def re = /safeIntArg(x)/\nreturn\n'
        out = self._strip(src)
        assert 'safeIntArg(' not in out

    def test_slashy_with_embedded_block_comment_survives_safeintarg(self):
        """
        Slashy string /a/*b/ must NOT trigger block-comment parsing.
        The safeIntArg call on a subsequent line must survive in the
        stripped output.

        Regression guard (adversarial form 1 — no backslash):
        Without the slashy-opener check, the tokenizer sees '/*' inside the
        slashy literal and opens a block comment.  The '*/'-free remainder
        causes the 'break' path (unterminated block comment), truncating
        the rest of the body including the real safeIntArg call.
        This test FAILS without the slashy-opener check and PASSES with it.

        Non-vacuity: removing the slashy-string detection from
        _strip_comments_and_strings (i.e. reverting so '/' is never treated as
        a slashy opener) causes this test to FAIL.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    def re = /a/*b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'safeIntArg(seconds' in out, (
            "safeIntArg(seconds must survive stripping when slashy string "
            "contains /*; the slashy check must fire BEFORE the /* dispatch. "
            f"Got stripped output: {out!r}"
        )

    def test_slashy_with_backslash_embedded_block_comment_survives_safeintarg(self):
        """
        Slashy string /a\\/*b/ (with explicit \\/  escape) must not trigger
        block-comment parsing.

        Regression guard (adversarial form 2 — with backslash): this test
        FAILS without the slashy-opener check and PASSES with it applied.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    def re = /a\\/*b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'safeIntArg(seconds' in out, (
            "safeIntArg(seconds must survive stripping when slashy string "
            "contains \\/*. Got stripped output: {out!r}"
        )

    def test_division_operator_not_misread_as_slashy(self):
        """
        A '/' after an identifier (division context) must NOT open a slashy
        string.  The code after the '/' must survive in the stripped output.
        """
        src = 'def x = a / b\nint secs = safeIntArg(seconds, 0)\n'
        out = self._strip(src)
        assert 'safeIntArg(seconds' in out, (
            "Division operator '/' must not open a slashy string; "
            f"safeIntArg must survive. Got: {out!r}"
        )

    def test_slashy_after_equals_sign(self):
        """Slashy string opened after '=' (expression-start) must be stripped."""
        src = 'def re = /abc/\nint secs = safeIntArg(seconds, 0)\n'
        out = self._strip(src)
        # The slashy body /abc/ is stripped; safeIntArg on next line survives.
        assert 'safeIntArg(seconds' in out
        assert 'abc' not in out


# ---------------------------------------------------------------------------
# Verifier internals — _find_struct_braces / extract_method_body
# ---------------------------------------------------------------------------

class TestFindStructBraces:
    """
    Persisted pytest suite for check_bp24_classification._find_struct_braces
    and extract_method_body.

    Covers slashy-string brace desync (slashy-brace-desync guard).
    """

    @staticmethod
    def _braces(src: str, start: int = 0):
        from _groovy_lex import _find_struct_braces
        return _find_struct_braces(src, start)

    @staticmethod
    def _body(src: str, def_pos: int = 0) -> str:
        from _groovy_lex import extract_method_body
        return extract_method_body(src, def_pos)

    def test_simple_method_body(self):
        """Simple method body is extracted correctly."""
        src = 'def foo() { return 1 }'
        body = self._body(src)
        assert body == src

    def test_nested_braces_method_body(self):
        """Nested braces tracked correctly — body ends at outermost close."""
        src = 'def foo() { if (x) { return 1 } return 0 } def bar() { }'
        body = self._body(src)
        assert body == 'def foo() { if (x) { return 1 } return 0 }'

    def test_string_braces_not_structural(self):
        """Braces inside string literals must not affect depth tracking."""
        src = 'def foo() { def s = "{ not structural }" }'
        body = self._body(src)
        assert body == src

    def test_line_comment_brace_not_structural(self):
        """Braces inside // comments must not affect depth tracking."""
        src = 'def foo() {\n    // { not structural }\n    return 1\n}'
        body = self._body(src)
        assert body == src

    def test_block_comment_brace_not_structural(self):
        """Braces inside /* */ comments must not affect depth tracking."""
        src = 'def foo() {\n    /* { not structural } */\n    return 1\n}'
        body = self._body(src)
        assert body == src

    def test_slashy_string_open_brace_not_structural(self):
        """
        A '{' inside a slashy string must not increment brace depth.

        Regression guard (slashy-open-brace): without slashy-string recognition,
        the '{' inside the slashy literal is counted as a structural open-brace,
        increasing depth to 2.  The method body then extends to the next '}'
        that brings depth to 1, then the subsequent '}' that brings depth to 0
        — which is the close-brace of the FOLLOWING method.  With the
        slashy-opener check applied, the slashy string is consumed correctly
        and depth tracking is accurate.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    def re = /a{b/\n'
            '    hubBypass("setDryingMode", [sw: 1])\n'
            '}\n'
            'def otherMethod() { return 2 }\n'
        )
        body = self._body(src)
        # Body must end at the first method's closing brace, not leak into otherMethod.
        assert 'otherMethod' not in body, (
            "Slashy '{' must not extend body into next method. "
            f"Got body: {body!r}"
        )
        assert 'hubBypass' in body

    def test_slashy_string_close_brace_not_structural(self):
        """
        A '}' inside a slashy string must not decrement brace depth.

        Regression guard (slashy-close-brace): without slashy-string recognition,
        the '}' inside the slashy literal decrements depth prematurely and
        extract_method_body returns before reaching the real closing brace,
        truncating the body.
        """
        src = (
            'def setDryingMode(onOff) {\n'
            '    def re = /a}b/\n'
            '    hubBypass("setDryingMode", [sw: 1])\n'
            '}\n'
        )
        body = self._body(src)
        # Body must include hubBypass — not truncated by the slashy '}'.
        assert 'hubBypass' in body, (
            "Slashy '}' must not truncate method body early. "
            f"Got body: {body!r}"
        )

    def test_dollar_slashy_brace_not_structural(self):
        """Braces inside a dollar-slashy string must not affect depth tracking."""
        src = 'def foo() {\n    def re = $/a{b}c/$\n    return 1\n}'
        body = self._body(src)
        assert 'return 1' in body
        assert body.endswith('}')

    # ---- Keyword expression-start context (return, in, etc.) ----

    def test_return_slashy_close_brace_not_structural(self):
        """
        Regression guard: 'return /a}b/' — the '}' inside a slashy string
        opened after the keyword 'return' must NOT be counted structural.

        Without the keyword-opener set in _is_slashy_open_position, 'n' (last
        char of 'return') is not in _SLASHY_OPENER_PREV so the '/' is treated
        as division, the '}' is counted structural, and extract_method_body
        truncates the body early — hiding any safeIntArg call that follows.

        Non-vacuity: this test FAILS when _SLASHY_OPENER_KEYWORDS is removed
        from _is_slashy_open_position (i.e. when only single-char openers are
        checked) because 'return' ends in 'n', which is not in _SLASHY_OPENER_PREV.
        """
        src = (
            'def setTimer(seconds) {\n'
            '    if (x) return /a}b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        # _strip: the safeIntArg call must survive stripping
        from _groovy_lex import _strip_comments_and_strings
        stripped = _strip_comments_and_strings(src)
        assert 'safeIntArg(seconds' in stripped, (
            "_strip_comments_and_strings must not truncate source at '}' inside "
            "'return /a}b/'; the safeIntArg call after it must survive."
        )
        # extract_method_body: the body must not truncate at the slashy '}'
        body = self._body(src)
        assert 'safeIntArg(seconds' in body, (
            "extract_method_body must not truncate the method body at '}' inside "
            "'return /a}b/'; the safeIntArg call after it must be in the body."
        )

    def test_in_keyword_slashy_close_brace_not_structural(self):
        """
        Regression guard: 'x in /a}b/' — '}' inside slashy after 'in'
        must not be counted structural.  Companion to the 'return' test above.
        """
        src = (
            'def setTimer(seconds) {\n'
            '    def flag = x in /a}b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        body = self._body(src)
        assert 'safeIntArg(seconds' in body, (
            "extract_method_body must not truncate the method body at '}' inside "
            "'x in /a}b/'; 'in' must be recognized as an expression-start keyword."
        )

    # ---- Dollar-slashy $$ escape ----

    def test_dollar_slashy_double_dollar_escape_survives(self):
        """
        Regression guard (dollar-slashy-$$-escape): a dollar-slashy string '$/$$/$' (body = '$$', which
        in Groovy is an escaped '$') must close correctly so that following code is
        visible as real source.

        The pathological form is '$/$$/$':

          With the '$$' fix, _skip_dollar_slashy_string processes the '$$' escape
          (advancing past both dollars), then finds '/$' immediately and closes.
          The string spans only those 6 characters; the method body after it is
          real code visible to safeIntArg detection.

          Without the '$$' fix, the '$$' branch is absent.  The scanner processes
          the first '$' (no branch fires since text[i+1]='$', not '/'), advances
          by 1.  The second '$' has text[i+1]='/', so the '$/' escaped-slash branch
          fires, advancing by 2 (consuming the second '$' and the '/').  Now at the
          '$' of the real '/$' close marker.  That '$' has no following '/' that
          would form another '/$', so the scanner advances through it and on through
          the rest of the file without finding a close — _skip returns n (runs to
          end of input).  Everything after the opening '$/' including the safeIntArg
          call is consumed as string content and becomes invisible to the verifier.

        Non-vacuity: reverting the '$$' branch causes _skip to return n, so
        _strip_comments_and_strings treats the entire remainder of the source as
        a string literal — 'safeIntArg(seconds' is NOT in the stripped output and
        the assertion FAILs.
        """
        src = (
            'def setTimer(seconds) {\n'
            '    def re = $/$$/$\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        from _groovy_lex import _strip_comments_and_strings
        stripped = _strip_comments_and_strings(src)
        assert 'safeIntArg(seconds' in stripped, (
            "_strip_comments_and_strings: '$/$$/$' must close correctly so the "
            "safeIntArg call on the next line is visible as real code; without the "
            "'$$' escape fix the string runs to end-of-input hiding the call."
        )
        # extract_method_body: regardless of whether the string is correctly closed,
        # the safeIntArg call must be in the returned body.  (With fix: correctly
        # bounded body.  Without fix: _find_struct_braces finds no close brace after
        # the runaway string, so extract_method_body returns source[def_pos:] which
        # still contains safeIntArg — this assertion is a correctness check, not the
        # non-vacuous regression guard; the strip assertion above is load-bearing.)
        body = self._body(src)
        assert 'safeIntArg(seconds' in body, (
            "extract_method_body: the safeIntArg call must be reachable in the method "
            "body even when the dollar-slashy literal is present."
        )


# ---------------------------------------------------------------------------
# Verifier internals — is_behavioral_onoff_setter
# ---------------------------------------------------------------------------

class TestIsBehavioralOnoffSetter:
    """
    Persisted pytest suite for check_bp24_classification.is_behavioral_onoff_setter.

    Covers the key discriminator cases documented in the verifier's module docstring.
    """

    @staticmethod
    def _is_setter(name: str, body: str, source: str = '') -> bool:
        from check_bp24_classification import is_behavioral_onoff_setter
        return is_behavioral_onoff_setter(name, body, source or body)

    # escape-a: safeIntArg in a comment → method classified True (setter)
    def test_escape_a_safeintarg_in_comment_classified_setter(self):
        """
        A genuine on/off setter whose body has safeIntArg only in a comment
        must be classified True (is a boolean on/off setter).

        Non-vacuity: this test fails if _strip_comments_and_strings is broken
        and safeIntArg in the comment bleeds through as a structural match,
        causing primary_is_safeint=True and the non-emitting shape branch to
        return False (incorrectly excluding the setter).
        """
        body = (
            'def setDryingMode(onOff) {\n'
            '    // safeIntArg( would be used for a numeric setter\n'
            '    if (!requireNotNull(onOff, "setDryingMode")) return\n'
            '    String v = (onOff as String).trim().toLowerCase()\n'
            '    Integer sw = (v == "on") ? 1 : 0\n'
            '    hubBypass("setDryingMode", [autoDryingSwitch: sw])\n'
            '}\n'
        )
        result = self._is_setter('setDryingMode', body)
        assert result is True, (
            "setDryingMode with safeIntArg only in a comment must be "
            f"classified True (is a boolean on/off setter), got: {result}"
        )

    # escape-b: safeIntArg on optional secondary numeric param → classified True
    def test_escape_b_safeintarg_on_secondary_param_classified_setter(self):
        """
        An on/off setter that calls safeIntArg on an optional SECONDARY numeric
        parameter must still be classified True.

        The non-emitting shape discriminator checks whether the FIRST/primary
        parameter is safeIntArg-coerced; a secondary-param coercion must not
        exclude the method from on/off-setter classification.
        """
        body = (
            'def setDryingMode(onOff, level) {\n'
            '    if (!requireNotNull(onOff, "setDryingMode")) return\n'
            '    String v = (onOff as String).trim().toLowerCase()\n'
            '    Integer lvl = safeIntArg(level, 1)\n'
            '    Integer sw = (v == "on") ? 1 : 0\n'
            '    hubBypass("setDryingMode", [autoDryingSwitch: sw, level: lvl])\n'
            '}\n'
        )
        result = self._is_setter('setDryingMode', body)
        assert result is True, (
            "setDryingMode with safeIntArg on secondary param must be "
            f"classified True, got: {result}"
        )

    # setTimer shape: first param is safeIntArg-coerced → excluded (False)
    def test_settimer_excluded_because_primary_param_is_safeintarg(self):
        """
        setTimer whose first/primary parameter is numeric and safeIntArg-coerced
        must be classified False (not a boolean on/off setter).

        This is the exclusion that prevents duration commands from being
        enumerated as NO-ON sites.
        """
        body = (
            'def setTimer(seconds, action) {\n'
            '    if (!requireNotNull(seconds, "setTimer")) return\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    if (secs <= 0) { cancelTimer(); return }\n'
            '    String a = (action as String).trim().toLowerCase()\n'
            '    Integer sw = (a == "on") ? 1 : 0\n'
            '    hubBypass("addTimerV2", [enabled: sw, tmgEvt: [clkSec: secs]])\n'
            '}\n'
        )
        result = self._is_setter('setTimer', body)
        assert result is False, (
            "setTimer with safeIntArg on primary param must be classified "
            f"False (not a boolean on/off setter), got: {result}"
        )

    # setDryingMode genuine non-emitting binary on/off → classified True
    def test_setdryingmode_genuine_nonemitting_classified_setter(self):
        """
        setDryingMode — the canonical non-emitting binary on/off setter —
        must be classified True regardless of whether it has safeIntArg in
        comments or not.

        This exercises the comment-aware primary-param discriminator from the
        pytest side.
        """
        body = (
            'def setDryingMode(onOff) {\n'
            '    if (!requireNotNull(onOff, "setDryingMode")) return\n'
            '    String v = (onOff as String).trim().toLowerCase()\n'
            '    Integer sw = (v == "on") ? 1 : 0\n'
            '    hubBypass("setDryingMode", [autoDryingSwitch: sw])\n'
            '}\n'
        )
        result = self._is_setter('setDryingMode', body)
        assert result is True, (
            "setDryingMode must be classified True (non-emitting binary on/off setter), "
            f"got: {result}"
        )

    # canonOnOff emit form with a payload that is not `? 1 : 0` (a boolean body):
    # must-catch, or the setter is never checked for its BP24 comment.
    def test_canononoff_setter_with_boolean_payload_classified_setter(self):
        body = (
            'def setWaterShortageDrying(onOff) {\n'
            '    if (!requireNonEmptyEnum(onOff, "setWaterShortageDrying")) return false\n'
            '    String val = (onOff as String).trim().toLowerCase()\n'
            '    String canon = canonOnOff(val)\n'
            '    if (device.currentValue("waterShortageDrying") == canon) return true\n'
            '    Boolean v = (canon == "on")\n'
            '    def resp = hubBypass("setWaterShortageDrying", [waterShortageDryingSwitch: v], "t")\n'
            '    if (httpOk(resp)) device.sendEvent(name:"waterShortageDrying", value: canon)\n'
            '}\n'
        )
        result = self._is_setter('setWaterShortageDrying', body)
        assert result is True, (
            "a canonOnOff setter with a boolean payload must be classified True, "
            f"got: {result}"
        )

    # Must-not-catch: a mode setter whose emitted var comes from another helper.
    def test_mode_setter_emitting_other_helper_value_not_setter(self):
        body = (
            'def setMode(mode) {\n'
            '    String m = (mode as String).trim().toLowerCase()\n'
            '    String api = canonMode(m)\n'
            '    def resp = hubBypass("setHumidityMode", [workMode: api], "t")\n'
            '    if (httpOk(resp)) device.sendEvent(name:"mode", value: api)\n'
            '}\n'
        )
        result = self._is_setter('setMode', body)
        assert result is False, (
            f"a mode setter must not be classified as an on/off setter, got: {result}"
        )


# ---------------------------------------------------------------------------
# Verifier internals — find_safeintarg_command_methods (bp26)
# ---------------------------------------------------------------------------

class TestFindSafeIntArgCommandMethods:
    """
    Persisted pytest suite for check_bp26_spec_coverage.find_safeintarg_command_methods.

    Covers body-content scoping, the deleted-short-circuit no-op invariant,
    and skip-list exclusions.
    """

    @staticmethod
    def _find(src: str) -> list:
        from check_bp26_spec_coverage import find_safeintarg_command_methods
        return find_safeintarg_command_methods(src)

    def test_method_with_safeintarg_in_scope(self):
        """A public set* method with safeIntArg in body is in scope."""
        src = (
            'def setMistLevel(level) {\n'
            '    int lvl = safeIntArg(level, 0)\n'
            '    hubBypass("setVirtualLevel", [level: lvl])\n'
            '}\n'
        )
        result = self._find(src)
        assert 'setMistLevel' in result, (
            f"setMistLevel with safeIntArg must be in scope; got: {result}"
        )

    def test_method_without_safeintarg_excluded(self):
        """A public set* method without safeIntArg in body is out of scope."""
        src = (
            'def setChildLock(onOff) {\n'
            '    String v = (onOff as String).trim().toLowerCase()\n'
            '    hubBypass("setChildLock", [childLockSwitch: (v == "on") ? 1 : 0])\n'
            '}\n'
        )
        result = self._find(src)
        assert 'setChildLock' not in result, (
            f"setChildLock without safeIntArg must be excluded; got: {result}"
        )

    def test_skip_list_method_excluded(self):
        """Methods in the skip list (e.g. safeIntArg itself) must not appear."""
        src = (
            'def safeIntArg(val, fallback) {\n'
            '    try { return safeIntArg(val, fallback) }\n'
            '    catch (e) { return fallback }\n'
            '}\n'
        )
        result = self._find(src)
        assert 'safeIntArg' not in result, (
            f"safeIntArg helper must be excluded by skip list; got: {result}"
        )

    def test_body_scoping_limits_to_own_method(self):
        """
        safeIntArg in method B's body must NOT cause method A (which lacks it)
        to appear in results.

        This verifies brace-depth body scoping: method A's body ends at its own
        closing brace; method B's safeIntArg call is in B's scope only.
        """
        src = (
            'def setChildLock(onOff) {\n'
            '    String v = (onOff as String).toLowerCase()\n'
            '    hubBypass("setChildLock", [sw: (v=="on")?1:0])\n'
            '}\n'
            'def setMistLevel(level) {\n'
            '    int lvl = safeIntArg(level, 0)\n'
            '    hubBypass("setVirtualLevel", [level: lvl])\n'
            '}\n'
        )
        result = self._find(src)
        assert 'setMistLevel' in result
        assert 'setChildLock' not in result, (
            "setChildLock must not be in results because safeIntArg is in "
            f"setMistLevel's scope only; got: {result}"
        )


# ---------------------------------------------------------------------------
# Verifier internals — _is_onoff_emitting (c3 gate coverage)
# ---------------------------------------------------------------------------

class TestIsOnoffEmitting:
    """
    Persisted pytest suite for check_c3_gate_coverage._is_onoff_emitting
    and _resolve_delegate_callee_body core contracts.
    """

    @staticmethod
    def _emit(body: str) -> bool:
        from check_c3_gate_coverage import _is_onoff_emitting
        return _is_onoff_emitting(body)

    def test_direct_on_literal_emitting(self):
        """sendEvent with literal "on" value → emitting."""
        body = 'def f() { device.sendEvent(name:"switch", value: "on") }'
        assert self._emit(body) is True

    def test_direct_off_literal_emitting(self):
        """sendEvent with literal "off" value → emitting."""
        body = 'def f() { device.sendEvent(name:"switch", value: "off") }'
        assert self._emit(body) is True

    def test_identifier_via_tolowercase_emitting(self):
        """sendEvent emits var assigned via .toLowerCase() with on/off comparison → emitting."""
        body = (
            'def f(onOff) {\n'
            '    String v = (onOff as String).trim().toLowerCase()\n'
            '    if (v in ["on","off"]) { }\n'
            '    device.sendEvent(name:"switch", value: v)\n'
            '}\n'
        )
        assert self._emit(body) is True

    def test_identifier_via_truthy_ternary_emitting(self):
        """sendEvent emits var assigned via ? "on" : "off" ternary → emitting."""
        body = (
            'def f(onOff) {\n'
            '    String canon = (v in ["on","true","1","yes"]) ? "on" : "off"\n'
            '    device.sendEvent(name:"switch", value: canon)\n'
            '}\n'
        )
        assert self._emit(body) is True

    def test_mode_enum_identifier_not_emitting(self):
        """sendEvent emitting a mode-enum identifier (not on/off) → not emitting."""
        body = (
            'def setMode(mode) {\n'
            '    String m = (mode as String).trim().toLowerCase()\n'
            '    if (m in ["auto","sleep","manual"]) { }\n'
            '    device.sendEvent(name:"mode", value: m)\n'
            '}\n'
        )
        # m is assigned via .toLowerCase() but comparison is NOT on/off → not emitting.
        assert self._emit(body) is False

    def test_no_sendevent_not_emitting(self):
        """Body with no sendEvent → not emitting."""
        body = (
            'def setDryingMode(onOff) {\n'
            '    Integer sw = (onOff == "on") ? 1 : 0\n'
            '    hubBypass("setDryingMode", [autoDryingSwitch: sw])\n'
            '}\n'
        )
        assert self._emit(body) is False

    # Shape (d): X = canonOnOff(...). Must-catch: before it, every setter written in the
    # blessed BP25 helper form was outside the C3 check's scope.
    def test_identifier_via_canononoff_emitting(self):
        """sendEvent emits var assigned from canonOnOff() → emitting."""
        body = (
            'def setWaterShortageDrying(onOff) {\n'
            '    String val = (onOff as String).trim().toLowerCase()\n'
            '    String canon = canonOnOff(val)\n'
            '    Boolean v = (canon == "on")\n'
            '    def resp = hubBypass("setWaterShortageDrying", [waterShortageDryingSwitch: v], "t")\n'
            '    if (httpOk(resp)) device.sendEvent(name:"waterShortageDrying", value: canon)\n'
            '}\n'
        )
        assert self._emit(body) is True

    def test_identifier_via_other_helper_not_emitting(self):
        """Must-not-catch: a var assigned from a different helper (a mode mapper) → not emitting."""
        body = (
            'def setMode(mode) {\n'
            '    String m = canonMode(mode)\n'
            '    device.sendEvent(name:"mode", value: m)\n'
            '}\n'
        )
        assert self._emit(body) is False

    def test_canononoff_on_a_different_var_not_emitting(self):
        """Must-not-catch: canonOnOff assigns one var, sendEvent emits another (a mode string)."""
        body = (
            'def setMode(mode, onOff) {\n'
            '    String canon = canonOnOff(onOff)\n'
            '    String m = mode as String\n'
            '    device.sendEvent(name:"mode", value: m)\n'
            '}\n'
        )
        assert self._emit(body) is False

    def test_ungated_canononoff_setter_classified_neither(self):
        """
        Must-catch end to end: a canonOnOff setter with no C3 gate and no rationale is in
        scope and classified NEITHER (the check's failing verdict).
        """
        from check_c3_gate_coverage import is_behavioral_onoff_setter, classify
        src = (
            'def setWaterShortageDrying(onOff) {\n'
            '    if (!requireNonEmptyEnum(onOff, "setWaterShortageDrying")) return false\n'
            '    String val = (onOff as String).trim().toLowerCase()\n'
            '    String canon = canonOnOff(val)\n'
            '    Boolean v = (canon == "on")\n'
            '    def resp = hubBypass("setWaterShortageDrying", [waterShortageDryingSwitch: v], "t")\n'
            '    if (httpOk(resp)) device.sendEvent(name:"waterShortageDrying", value: canon)\n'
            '}\n'
        )
        assert is_behavioral_onoff_setter('setWaterShortageDrying', src, src) is True
        assert classify(src, 0, src) == "NEITHER"

    def test_resolve_delegate_callee_body_same_file(self):
        """_resolve_delegate_callee_body resolves a doSet* callee in the same source."""
        from check_c3_gate_coverage import _resolve_delegate_callee_body
        source = (
            'def setDisplay(onOff) {\n'
            '    String v = (onOff as String).toLowerCase()\n'
            '    doSetDisplayScreenSwitch(v)\n'
            '}\n'
            'def doSetDisplayScreenSwitch(val) {\n'
            '    Integer sw = (val == "on") ? 1 : 0\n'
            '    hubBypass("setDisplay", [screenSwitch: sw])\n'
            '    device.sendEvent(name:"displayOn", value: val)\n'
            '}\n'
        )
        callee_body = _resolve_delegate_callee_body('setDisplay', source, source)
        assert callee_body is not None, "Callee body must be resolved from same-file source"
        assert 'hubBypass' in callee_body

    def test_resolve_delegate_callee_body_missing_returns_none(self):
        """_resolve_delegate_callee_body returns None when callee not in source."""
        from check_c3_gate_coverage import _resolve_delegate_callee_body
        source = (
            'def setDisplay(onOff) {\n'
            '    doSetDisplayScreenSwitch(onOff)\n'
            '}\n'
        )
        # doSetDisplayScreenSwitch is not defined in this source snippet.
        result = _resolve_delegate_callee_body('setDisplay', source, source)
        assert result is None


class TestBp26SlashyDesync:
    """
    Slashy-string desync reproduction tests for find_safeintarg_command_methods.

    A slashy literal whose body contains '{' or '}' causes a slashy-unaware
    _find_struct_braces to miscount brace depth, truncating the method body early
    and causing find_safeintarg_command_methods to report the safeIntArg call as
    absent (false negative) or to include a method from the NEXT def in the
    brace-scan slice (false positive).

    These tests are the per-verifier counterpart to the TestFindStructBraces guards
    and verify that the fix propagated correctly through the shared module import.
    """

    @staticmethod
    def _find(source: str):
        from check_bp26_spec_coverage import find_safeintarg_command_methods
        return find_safeintarg_command_methods(source)

    def test_slashy_with_open_brace_safeintarg_found(self):
        """safeIntArg in a method that contains a slashy literal with '{' must be detected."""
        src = (
            'def setTimer(seconds) {\n'
            '    def re = /a{b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        methods = self._find(src)
        assert 'setTimer' in methods, (
            "find_safeintarg_command_methods must find setTimer when safeIntArg is present "
            "after a slashy literal with embedded '{'; old slashy-unaware brace scanner "
            "would mis-close the method body at the /{/ and miss the safeIntArg call."
        )

    def test_slashy_with_block_comment_marker_safeintarg_found(self):
        """safeIntArg after a slashy literal containing '/*' must be detected."""
        src = (
            'def setTimer(seconds) {\n'
            '    def re = /a/*b/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        methods = self._find(src)
        assert 'setTimer' in methods, (
            "find_safeintarg_command_methods must find setTimer when safeIntArg follows a "
            "slashy literal containing '/*'; old code treated /* as block-comment opener "
            "and truncated source, hiding the safeIntArg call."
        )

    def test_clean_method_without_safeintarg_not_reported(self):
        """A method with a slashy literal but no safeIntArg must NOT be reported."""
        src = (
            'def setMode(mode) {\n'
            '    def re = /a{b/\n'
            '    hubBypass("setPurifierMode", [workMode: mode])\n'
            '}\n'
        )
        methods = self._find(src)
        assert 'setMode' not in methods, (
            "find_safeintarg_command_methods must NOT report a method that lacks safeIntArg "
            "even when the method body contains a slashy literal with a brace."
        )

    def test_dollar_slashy_with_block_comment_marker_safeintarg_found(self):
        """safeIntArg after a dollar-slashy literal containing '/*' must be detected."""
        src = (
            'def setTimer(seconds) {\n'
            '    def re = $/a /* b/$\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        methods = self._find(src)
        assert 'setTimer' in methods, (
            "find_safeintarg_command_methods must find setTimer when safeIntArg follows a "
            "dollar-slashy literal containing '/*'."
        )


class TestC3SlashyDesync:
    """
    Slashy-string desync reproduction tests for check_c3_gate_coverage classify path.

    A slashy literal whose body contains '{' or '}' causes a slashy-unaware
    extract_method_body to return a truncated body, so the behavioral predicates
    (on/off comparison, API call, sendEvent) could be evaluated against an incomplete
    snippet — potentially misclassifying an in-scope setter as out-of-scope (false
    negative) or absorbing a neighboring method's content (false positive that
    inflates predicate matches).

    These tests drive the classify path via is_behavioral_onoff_setter + extract_method_body
    + classify directly, and verify that the fix propagated correctly through the shared
    module import.
    """

    @staticmethod
    def _run(source: str):
        """
        Run the c3 classify pipeline on a source snippet and return a dict
        mapping method_name -> classification string.

        Mirrors the inner loop of check_c3_gate_coverage.main() but operates on
        an in-memory source string rather than a real driver file.
        """
        from check_c3_gate_coverage import (
            ANY_METHOD_RE, is_behavioral_onoff_setter, is_delegator, classify
        )
        from _groovy_lex import extract_method_body

        all_starts = [
            (m.start(), m.group(1)) for m in ANY_METHOD_RE.finditer(source)
        ]
        all_starts.append((len(source), None))

        results = {}
        for i, (pos, method_name) in enumerate(all_starts[:-1]):
            if method_name is None:
                continue
            body = extract_method_body(source, pos)
            def_line = body.splitlines()[0] if body.splitlines() else ""
            if not is_behavioral_onoff_setter(method_name, body, source):
                continue
            if is_delegator(def_line, body):
                continue
            results[method_name] = classify(source, pos, body)
        return results

    def test_slashy_with_open_brace_setter_classified(self):
        """An on/off setter whose body has a slashy literal with '{' must be classified."""
        src = (
            'def setDisplay(onOff) {\n'
            '    def re = /a{b/\n'
            '    String val = (onOff as String).trim().toLowerCase()\n'
            '    String canon = (val in ["on","true","1","yes"]) ? "on" : "off"\n'
            '    Integer v = (canon == "on") ? 1 : 0\n'
            '    hubBypass("setDisplay", [screenSwitch: v])\n'
            '    // No C3 idempotency gate: display state not polled in this driver.\n'
            '    device.sendEvent(name:"displayOn", value: canon)\n'
            '}\n'
        )
        results = self._run(src)
        assert 'setDisplay' in results, (
            "classify pipeline must find setDisplay when the body contains a slashy literal "
            "with '{'; old slashy-unaware extract_method_body truncated the body at the /{/ "
            "closing slash, causing the method to fail all three behavioral predicates."
        )
        assert results['setDisplay'] == 'HAS_RATIONALE', (
            f"setDisplay must be classified HAS_RATIONALE; got {results['setDisplay']!r}"
        )

    def test_slashy_with_block_comment_marker_setter_classified(self):
        """An on/off setter whose body has a slashy literal containing '/*' must be classified."""
        src = (
            'def setChildLock(onOff) {\n'
            '    def re = /a/*b/\n'
            '    String val = (onOff as String).trim().toLowerCase()\n'
            '    String canon = (val in ["on","true","1","yes"]) ? "on" : "off"\n'
            '    Integer v = (canon == "on") ? 1 : 0\n'
            '    if (device.currentValue("childLock") == canon) return\n'
            '    hubBypass("setChildLock", [childLockSwitch: v])\n'
            '    device.sendEvent(name:"childLock", value: canon)\n'
            '}\n'
        )
        results = self._run(src)
        assert 'setChildLock' in results, (
            "classify pipeline must find setChildLock when body contains slashy literal "
            "with '/*'; old code treated /* as block-comment opener and truncated the body."
        )
        assert results['setChildLock'] == 'HAS_GATE', (
            f"setChildLock must be classified HAS_GATE; got {results['setChildLock']!r}"
        )


# ---------------------------------------------------------------------------
# Slashy-opener: ~ operator guards and structural-char token reset
# ---------------------------------------------------------------------------

class TestSlashyOpenerTildeOperator:
    """
    Regression guards for the '~' addition to _SLASHY_OPENER_PREV.

    A Groovy regex-find expression 'x =~ /pattern/' has '~' as the last
    character before the opening '/'.  If '~' is absent from _SLASHY_OPENER_PREV
    the '/' is mis-classified as a division operator: the lexer walks INTO the
    regex body, misreads trailing metacharacters as source tokens, and
    _find_struct_braces returns an unbalanced brace stream.

    Concrete real-corpus instance (LevoitDiagnosticsLib.groovy):
        def m = tn =~ /v?(\d+\.\d+(?:\.\d+)?)\s*$/
    At that line the '/' after '~' is a slashy opener; misclassifying it as
    division causes the lexer to walk into the pattern and misread the trailing
    '\\s*$/' span — an unbalanced brace stream follows, causing _find_struct_braces
    to report incorrect depth and silently drop any following safeIntArg() calls
    or on/off setter bodies from verifier scope.

    Non-vacuity contracts:
      - Each test MUST FAIL when '~' is removed from _SLASHY_OPENER_PREV and
        MUST PASS with it present.
      - The :415-shape test is the canonical real-corpus guard; the others cover
        the ==~ match operator and ~/re/ Pattern-literal forms.
    """

    @staticmethod
    def _strip(text: str) -> str:
        from _groovy_lex import _strip_comments_and_strings
        return _strip_comments_and_strings(text)

    @staticmethod
    def _braces(src: str, start: int = 0):
        from _groovy_lex import _find_struct_braces
        return _find_struct_braces(src, start)

    # ---- Real-corpus :415 shape ----

    def test_tilde_regex_find_safeintarg_survives(self):
        """
        Regression guard (real-corpus :415 shape): 'def m = tn =~ /pat}ern/'
        — the slashy body must be consumed by _strip so the embedded '}' does
        NOT appear in stripped output.

        The last char before '/' is '~' (the =~ find-operator).  With '~' in
        _SLASHY_OPENER_PREV: '/' opens a slashy string → body consumed →
        'pat}ern' absent from output → PASS.  Without '~': '/' treated as
        division → body NOT consumed → 'pat}ern' present in output → FAIL.

        Non-vacuity: removing '~' from _SLASHY_OPENER_PREV causes this test
        to FAIL (discriminating property: slashy-body-consumption).
        """
        src = (
            'def getDriverVersion() {\n'
            '    String tn = device?.typeName as String\n'
            '    def m = tn =~ /pat}ern/\n'
            '    int secs = safeIntArg(retrySeconds, 0)\n'
            '    hubBypass("getStatus", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'pat}ern' not in out, (
            "The slashy body 'pat}ern' must be consumed (absent from stripped "
            "output) when '~' is in _SLASHY_OPENER_PREV.  If '~' is removed, "
            "'/' is treated as division, the body is NOT consumed, and 'pat}ern' "
            f"remains in output.  Got stripped output: {out!r}"
        )

    def test_tilde_regex_find_brace_balance(self):
        """
        Regression guard (brace balance): 'def m = tn =~ /pattern\\s*$/' must
        not perturb _find_struct_braces brace counting.

        Without '~' in _SLASHY_OPENER_PREV the '/' is misread as division and
        the pattern body is scanned as source — metacharacters like '\\s*$/'
        and the method's real closing '}' together produce an unbalanced stream.

        Non-vacuity: removing '~' from _SLASHY_OPENER_PREV causes this test
        to FAIL (unbalanced open/close counts).
        """
        src = (
            'def getDriverVersion() {\n'
            '    String tn = device?.typeName as String\n'
            '    def m = tn =~ /v?(\\d+\\.\\d+(?:\\.\\d+)?)\\s*$/\n'
            '    if (m) return m[0][1]\n'
            '}\n'
            'def otherMethod() {\n'
            '    return 42\n'
            '}\n'
        )
        braces = self._braces(src)
        opens = sum(1 for _, k in braces if k == '{')
        closes = sum(1 for _, k in braces if k == '}')
        assert opens == closes, (
            f"_find_struct_braces must return a balanced brace stream when "
            f"source contains '=~ /pattern/'; got opens={opens} closes={closes}. "
            "Removing '~' from _SLASHY_OPENER_PREV causes the regex body to be "
            "scanned as source, producing extra phantom closes."
        )

    # ---- Operator-class guards ----

    def test_tilde_match_operator_slashy_opened(self):
        """
        Regression guard: 'x ==~ /auto}sleep/' — the slashy body must be
        consumed by _strip so the embedded '}' does NOT appear in stripped
        output.

        '~' is the last char before '/' (from the ==~ match operator).  With
        '~' in _SLASHY_OPENER_PREV: '/' opens a slashy string → body consumed
        → 'auto}sleep' absent from output → PASS.  Without '~': '/' treated
        as division → body NOT consumed → 'auto}sleep' present → FAIL.

        Non-vacuity: removing '~' from _SLASHY_OPENER_PREV causes this test
        to FAIL (discriminating property: slashy-body-consumption).
        """
        src = (
            'def setMode(m) {\n'
            '    if (m ==~ /auto}sleep/) { }\n'
            '    int secs = safeIntArg(retrySeconds, 0)\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'auto}sleep' not in out, (
            "The slashy body 'auto}sleep' must be consumed (absent from stripped "
            "output) when '~' is in _SLASHY_OPENER_PREV.  If '~' is removed, "
            "'/' is treated as division, the body is NOT consumed, and 'auto}sleep' "
            f"remains in output.  Got: {out!r}"
        )

    def test_tilde_pattern_literal(self):
        """
        Regression guard: '~/auto}sleep/' is a Groovy Pattern literal — the
        slashy body must be consumed by _strip so the embedded '}' does NOT
        appear in stripped output.

        Unary '~' directly precedes the slashy opener.  With '~' in
        _SLASHY_OPENER_PREV: '/' opens a slashy string → body consumed →
        'auto}sleep' absent from output → PASS.  Without '~': '/' treated as
        division → body NOT consumed → 'auto}sleep' present → FAIL.

        Non-vacuity: removing '~' from _SLASHY_OPENER_PREV causes this test
        to FAIL (discriminating property: slashy-body-consumption).
        """
        src = (
            'def setMode(m) {\n'
            '    def pat = ~/auto}sleep/\n'
            '    int secs = safeIntArg(retrySeconds, 0)\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'auto}sleep' not in out, (
            "The slashy body 'auto}sleep' must be consumed (absent from stripped "
            "output) when '~' is in _SLASHY_OPENER_PREV.  If '~' is removed, "
            "'/' is treated as division, the body is NOT consumed, and 'auto}sleep' "
            f"remains in output.  Got: {out!r}"
        )



# ---------------------------------------------------------------------------
# Structural-char token-boundary reset in _strip_comments_and_strings
# ---------------------------------------------------------------------------

class TestStripStructuralCharTokenReset:
    """
    Regression guards for the structural-char branch in _strip_comments_and_strings
    and _find_struct_braces.

    When a non-whitespace, non-ident character is encountered, the cur_token /
    prev_token boundary must be committed so the GOVERNING token for a subsequent
    '/' resolves correctly.

    The discriminating shape is 'foo}return /x}y/' (NO space between '}' and
    'return').  The '}' is a structural char NOT in _SLASHY_OPENER_PREV:

      With reset ACTIVE: '}' commits cur_token='foo' → prev_token='foo',
      cur_token=''.  'return' accumulates as a fresh cur_token.  Space commits
      prev_token='return'.  At '/', last_structural='}' (not in set) → keyword
      path → 'return' in _SLASHY_OPENER_KEYWORDS → slashy → inner '}' not
      counted as a structural brace → balanced stream.

      With reset REVERTED to 'pass': '}' records as a structural brace but does
      NOT clear cur_token='foo'.  The following 'r','e',...'n' ALL satisfy
      c.isalpha() and cur_token is non-empty, so they APPEND to cur_token →
      cur_token='fooreturn'.  Space commits prev_token='fooreturn'.  At '/',
      governing='fooreturn' NOT in keywords → division → inner '}' counted as
      a structural close-brace → imbalanced / safeIntArg swallowed.

    This shape is load-bearing: a space between '}' and 'return' would allow the
    whitespace-commit branch to independently commit cur_token before 'return'
    accumulates, making the structural-char reset appear redundant for that path
    and the test vacuous.  The no-space form is the minimal discriminating shape.

    Non-vacuity contracts:
      - test_structural_char_resets_token_for_return_slashy: reverting the
        structural-char reset block ('if cur_token: prev_token = cur_token;
        cur_token = ""' inside 'if c not in " \\t\\n\\r":') in
        _strip_comments_and_strings to 'pass' causes this test to FAIL —
        'fooreturn' is accumulated, '/' is treated as division, the body /x}y/
        is NOT consumed, and 'x}y' remains in stripped output, triggering the
        'x}y' not in out assertion.
      - test_structural_char_reset_brace_balance: reverting the analogous reset
        block in _find_struct_braces to 'pass' causes this test to FAIL —
        'fooreturn' is accumulated, '/' is treated as division, the inner '}'
        of /x}y/ is counted as a structural close-brace → unbalanced stream.
    """

    @staticmethod
    def _strip(text: str) -> str:
        from _groovy_lex import _strip_comments_and_strings
        return _strip_comments_and_strings(text)

    @staticmethod
    def _braces(src: str, start: int = 0):
        from _groovy_lex import _find_struct_braces
        return _find_struct_braces(src, start)

    def test_structural_char_resets_token_for_return_slashy(self):
        """
        Regression guard: 'if (cond) {foo}return /x}y/' (no space between '}'
        and 'return') — the slashy body 'x}y' must be consumed by _strip so it
        does NOT appear in stripped output.

        With reset ACTIVE: '}' commits 'foo'→prev_token, clears cur_token.
        'return' accumulates fresh → keyword path → slashy opened → body /x}y/
        consumed → 'x}y' absent from output → PASS.

        Non-vacuity: reverting the structural-char reset block in
        _strip_comments_and_strings to 'pass' causes this test to FAIL:
        'fooreturn' is accumulated instead of 'return', '/' is treated as
        division, body /x}y/ is NOT consumed, and 'x}y' remains in stripped
        output, triggering the 'x}y' not in out assertion.
        """
        # 'foo}return' — no whitespace between the prior-token-ending '}' and 'return'.
        # The '}' is NOT in _SLASHY_OPENER_PREV so the slashy decision falls to
        # the keyword path, which requires 'return' to be correctly isolated as
        # prev_token.  The slashy body /x}y/ must be consumed, leaving 'x}y' absent.
        src = (
            'def setTimer(seconds) {\n'
            '    if (cond) {foo}return /x}y/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        out = self._strip(src)
        assert 'x}y' not in out, (
            "The slashy body 'x}y' must be consumed (absent from stripped output) "
            "when the structural-char reset correctly isolates 'return' as the "
            "governing token.  If the reset is reverted to 'pass', 'fooreturn' is "
            "accumulated instead of 'return', '/' is treated as division, the body "
            "is NOT consumed, and 'x}y' remains in output.  "
            f"Got: {out!r}"
        )

    def test_structural_char_reset_brace_balance(self):
        """
        Brace-balance companion: 'if (cond) {foo}return /x}y/' — _find_struct_braces
        must return a balanced stream (the '}' inside the slashy is not structural).

        Non-vacuity: reverting the structural-char reset block in _find_struct_braces
        (the analogous 'if cur_token:...' inside 'if c not in " \\t\\n\\r":') to
        'pass' causes this test to FAIL: 'fooreturn' is accumulated, '/' is treated
        as division, and the '}' inside /x}y/ is counted as a structural close-brace,
        producing one extra close relative to opens.
        """
        src = (
            'def setTimer(seconds) {\n'
            '    if (cond) {foo}return /x}y/\n'
            '    int secs = safeIntArg(seconds, 0)\n'
            '    hubBypass("addTimerV2", [tmgEvt:[clkSec:secs]])\n'
            '}\n'
        )
        braces = self._braces(src)
        opens = sum(1 for _, k in braces if k == '{')
        closes = sum(1 for _, k in braces if k == '}')
        assert opens == closes, (
            f"_find_struct_braces must return a balanced stream when source "
            f"contains 'foo}}return /x}}y/'; got opens={opens} closes={closes}. "
            "Without the structural-char token reset 'fooreturn' is accumulated, "
            "'/' is treated as division, and the inner '}}' is counted as a "
            "structural close-brace."
        )


# ---------------------------------------------------------------------------
# RULE37 extension — BP26 Map-field coercion inside set*(Map mapParam) methods
# ---------------------------------------------------------------------------

class TestRule37BP26MapFieldCoercion:
    """
    RULE37 B2 extension: set*(Map mapParam) methods must not use bare
    ``as Integer`` / ``.toInteger()`` on Map-field accesses
    (e.g. ``colorMap?.hue as Integer``).

    The original RULE37 implementation only scanned the FIRST UNTYPED parameter
    of each set*/cycle* method.  A Map-typed first parameter (``Map colorMap``)
    caused the method to be skipped entirely, making Map-field coercions invisible
    to lint.

    Hubitat ColorControl ``setColor(Map colorMap)`` receives Map values from:
    - Rule Machine 'Set Color' action -- values are Strings in hub-variable bindings
    - Dashboard color-picker tiles -- decimal strings ("55.5") are common
    - Any external integration passing a Groovy Map literal with String values

    A bare ``colorMap?.hue as Integer`` throws ``NumberFormatException`` on
    "55.5" BEFORE ``?:`` can rescue, and the sandbox swallows it silently.

    Non-vacuity contracts:
      - test_map_field_as_integer_fails: reverting the Map-field extension (removing
        SET_MAP_METHOD_RE loop from the rule) causes this test to FAIL because the
        rule returns [] for the BAD_MAP_FIELD_AS_INTEGER source.
      - test_map_field_safeintarg_passes: must NOT flag when safeIntArg() is used --
        confirms the extension does not over-fire on already-safe code.
    """

    from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion as _rule

    # Must-catch: bare `colorMap?.hue as Integer` inside set*(Map ...) — classic BP26 miss.
    BAD_MAP_FIELD_AS_INTEGER = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue  = (colorMap?.hue as Integer) ?: 0
            Integer sat  = (colorMap?.saturation as Integer) ?: 100
            Integer bri  = colorMap?.level as Integer
            hubBypass("setLightStatus", [brightness: bri])
        }
    """)

    # Must-catch: toInteger() form on Map field.
    BAD_MAP_FIELD_TO_INTEGER = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = colorMap?.hue.toInteger()
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # Must-not-catch: safeIntArg-guarded Map-field access — already safe.
    GOOD_MAP_FIELD_SAFEINTARG = textwrap.dedent("""\
        def setColor(Map colorMap){
            if (colorMap == null) { logWarn "null colorMap"; return }
            Integer hue100 = Math.max(0, Math.min(100, safeIntArg(colorMap?.hue, 0)))
            Integer sat100 = Math.max(0, Math.min(100, safeIntArg(colorMap?.saturation, 100)))
            Integer bri    = (colorMap?.level != null)
                ? Math.max(40, Math.min(100, safeIntArg(colorMap.level, 100)))
                : safeIntArg(state.nightlightBrightness, 100)
            hubBypass("setLightStatus", [brightness: bri])
        }
    """)

    # Must-not-catch: typed Integer param (not a Map) — original rule exemption still holds.
    GOOD_TYPED_INT_PARAM = textwrap.dedent("""\
        def setMistLevel(Integer level) {
            Integer lvl = (level as Integer) ?: 0
            hubBypass("setVirtualLevel", [level: lvl])
        }
    """)

    def test_map_field_as_integer_fails(self):
        """
        ``colorMap?.hue as Integer`` inside set*(Map ...) must flag RULE37 FAIL.

        Non-vacuity: removing SET_MAP_METHOD_RE loop from the rule returns [] here,
        making this test FAIL (no finding emitted when bug is present).
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_MAP_FIELD_AS_INTEGER)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for Map-field 'as Integer', got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 Map-field finding must carry severity='FAIL'; got: {findings}"
        )

    def test_map_field_to_integer_fails(self):
        """``colorMap?.hue.toInteger()`` inside set*(Map ...) must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_MAP_FIELD_TO_INTEGER)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for Map-field toInteger(), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 Map-field finding must carry severity='FAIL'; got: {findings}"
        )

    def test_map_field_safeintarg_passes(self):
        """
        safeIntArg-guarded Map-field access must NOT flag — correct form, already safe.

        Non-vacuity: over-firing here would block all setColor(Map) implementations
        from passing lint, which is the wrong behavior.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_MAP_FIELD_SAFEINTARG)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"safeIntArg-guarded Map-field must not flag RULE37, got: {findings}"
        )

    def test_typed_int_param_passes(self):
        """Typed Integer param (not Map) remains exempt from Map-field extension."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_TYPED_INT_PARAM)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Typed Integer param must not flag via Map-field extension, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Blind-spot closures (a)-(f): each was missed by the original B2 pass.
    # -----------------------------------------------------------------------

    # (a) paren-before-as: (colorMap.hue) as Integer
    BAD_PAREN_BEFORE_AS = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = (colorMap.hue) as Integer
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # (b) multi-level chain: colorMap.color.hue as Integer
    BAD_MULTI_LEVEL_CHAIN = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = colorMap.color.hue as Integer
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # (c) aliased local: def h = colorMap.hue; h as Integer
    BAD_ALIASED_LOCAL = textwrap.dedent("""\
        def setColor(Map colorMap){
            def h = colorMap.hue
            Integer hue = h as Integer
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # (d) Integer.parseInt on a Map field
    BAD_PARSEINT = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = Integer.parseInt(colorMap.hue)
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # (e) bracket access: colorMap['hue'] as Integer
    BAD_BRACKET_ACCESS = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = colorMap['hue'] as Integer
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # (f) untyped Map param: def setColor(colorMap) with colorMap.hue as Integer
    BAD_UNTYPED_MAP_PARAM = textwrap.dedent("""\
        def setColor(colorMap){
            Integer hue = colorMap.hue as Integer
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    # Must-not-catch: safeIntArg on bracket access — already safe
    GOOD_BRACKET_SAFEINTARG = textwrap.dedent("""\
        def setColor(Map colorMap){
            Integer hue = safeIntArg(colorMap['hue'], 0)
            hubBypass("setLightStatus", [hue: hue])
        }
    """)

    def test_paren_before_as_fails(self):
        """(a) ``(colorMap.hue) as Integer`` must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_PAREN_BEFORE_AS)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for (colorMap.hue) as Integer, got: {findings}"
        )

    def test_multi_level_chain_fails(self):
        """(b) ``colorMap.color.hue as Integer`` (two-hop) must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_MULTI_LEVEL_CHAIN)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for multi-level chain, got: {findings}"
        )

    def test_aliased_local_fails(self):
        """(c) ``def h = colorMap.hue; h as Integer`` must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_ALIASED_LOCAL)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for aliased local, got: {findings}"
        )

    def test_parseint_fails(self):
        """(d) ``Integer.parseInt(colorMap.hue)`` must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_PARSEINT)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for Integer.parseInt, got: {findings}"
        )

    def test_bracket_access_fails(self):
        """(e) ``colorMap['hue'] as Integer`` must flag RULE37 FAIL."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_BRACKET_ACCESS)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for bracket access, got: {findings}"
        )

    def test_untyped_map_param_fails(self):
        """(f) ``def setColor(colorMap)`` (no Map keyword) with ``colorMap.hue as Integer`` must flag."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_UNTYPED_MAP_PARAM)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for untyped Map param, got: {findings}"
        )

    def test_bracket_safeintarg_passes(self):
        """safeIntArg on bracket access must NOT flag — correct form, already safe."""
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_BRACKET_SAFEINTARG)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"safeIntArg bracket access must not flag RULE37, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Item 1: partially-guarded method — safeIntArg on m.a but raw cast on m.b
    # -----------------------------------------------------------------------

    BAD_PARTIALLY_GUARDED = textwrap.dedent("""\
        def setX(Map m){
            Integer a = safeIntArg(m.a, 0)
            Integer b = m.b as Integer
            hubBypass("setX", [a: a, b: b])
        }
    """)

    GOOD_FULLY_GUARDED = textwrap.dedent("""\
        def setX(Map m){
            Integer a = safeIntArg(m.a, 0)
            Integer b = safeIntArg(m.b, 0)
            hubBypass("setX", [a: a, b: b])
        }
    """)

    def test_partially_guarded_map_method_flags_unguarded_field(self):
        """
        A set*(Map) body that guards m.a via safeIntArg but raw-casts m.b must
        STILL FLAG RULE37 for the m.b cast — the whole-method safeIntArg exemption
        must not suppress detection of unguarded fields.

        Non-vacuity: reverting the partial-guard fix (restoring the old
        ``if SAFE_INT_ARG_RE.search(body_clean): ... continue`` in the Map-field
        pass) causes this test to FAIL because the rule returns [] for the
        BAD_PARTIALLY_GUARDED source (whole-method skipped).
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_PARTIALLY_GUARDED)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37 for partially-guarded Map method (m.b unguarded), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 finding for partially-guarded method must carry severity='FAIL'; got: {findings}"
        )

    def test_fully_guarded_map_method_passes(self):
        """
        A set*(Map) body where ALL Map-field coercions go through safeIntArg must
        NOT flag — all fields are already safe.

        Non-vacuity: over-firing here would block all fully-safe setX(Map) from
        passing lint, which is the wrong behavior.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_FULLY_GUARDED)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Fully-guarded Map method must not flag RULE37, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE37 extension — BP26 doSet* shared-helper coverage
# ---------------------------------------------------------------------------

class TestRule37BP26DoSetMethod:
    """
    RULE37 Item-3a extension: doSet* shared-helper definitions receive the same
    user-supplied numeric inputs as set* callers (the public set* normalises on/off,
    then delegates; the doSet* helper still coerces the integer payload).
    Bare ``param as Integer`` / ``.toInteger()`` in a doSet* body must be flagged.

    Non-vacuity contracts:
      - test_doset_method_as_integer_fails: reverting SET_METHOD_RE to exclude
        ``doSet`` (e.g. ``(?:set|cycle)`` only) causes this test to FAIL because
        the rule returns [] for the BAD_DOSET source (method not matched).
      - test_doset_method_safeintarg_passes: must NOT flag when safeIntArg() is
        used — confirms the extension does not over-fire on already-safe helpers.
    """

    from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion as _rule

    BAD_DOSET = textwrap.dedent("""\
        def doSetX(numericParam) {
            Integer v = numericParam as Integer
            hubBypass("setX", [val: v])
        }
    """)

    GOOD_DOSET = textwrap.dedent("""\
        def doSetX(numericParam) {
            Integer v = safeIntArg(numericParam, 0)
            hubBypass("setX", [val: v])
        }
    """)

    def test_doset_method_as_integer_fails(self):
        """
        ``param as Integer`` inside doSetX(param) must flag RULE37 FAIL.

        Non-vacuity: reverting SET_METHOD_RE to ``(?:set|cycle)`` only (removing
        ``doSet``) returns [] here, making this test FAIL.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_DOSET)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37_unsafe_int_coercion for doSetX bare 'as Integer', got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 doSet* finding must carry severity='FAIL'; got: {findings}"
        )

    def test_doset_method_safeintarg_passes(self):
        """
        safeIntArg-guarded doSetX body must NOT flag -- correct form.

        Non-vacuity: over-firing here would block all safe doSet* helpers from
        passing lint.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_DOSET)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"safeIntArg-guarded doSet* must not flag RULE37, got: {findings}"
        )

    def test_dosettle_not_matched_as_setter(self):
        """
        doSettle(x) must NOT flag RULE37 -- lowercase letter after 'doSet' prefix
        means the [A-Z] anchor correctly excludes it from the setter regex.

        Non-vacuity: removing the [A-Z] anchor (reverting to ``doSet\\w+``) causes
        this test to FAIL because doSettle would be matched as a setter.
        """
        src = textwrap.dedent("""\
            def doSettle(x) {
                Integer v = x as Integer
            }
        """)
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, src)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"doSettle() has lowercase 't' after doSet -- must not match as setter, got: {findings}"
        )

    def test_settings_not_matched_as_setter(self):
        """
        settings(x) must NOT flag RULE37 -- lowercase letter after 'set' prefix
        means the [A-Z] anchor correctly excludes it from the setter regex.

        Non-vacuity: removing the [A-Z] anchor (reverting to ``set\\w+``) causes
        this test to FAIL because settings would be matched as a setter.
        """
        src = textwrap.dedent("""\
            def settings(x) {
                Integer v = x as Integer
            }
        """)
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, src)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"settings() has lowercase 's' after 'set' -- must not match as setter, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE37 Pass-1 partial-guard — scalar-param safeIntArg must not exempt OTHER
# unguarded raw casts in the same method (closed-mechanism fix #9).
# ---------------------------------------------------------------------------

class TestRule37BP26ScalarPartialGuard:
    """
    RULE37 scalar-param partial-guard: the original Pass-1 implementation bailed
    out of the per-param cast scan the moment ``safeIntArg(`` appeared ANYWHERE
    in the method body.  A method that guards one param via safeIntArg but
    raw-casts the FIRST (untyped) param on a different statement therefore went
    unflagged.  The fix mirrors the Map-field partial-guard: only the SPECIFIC
    safeIntArg-guarded receiver is exempt; an unguarded raw cast on the first
    param is still flagged.
    """

    # Bad: setX(level) guards `other` via safeIntArg but raw-casts the first param `level`.
    BAD_SCALAR_PARTIAL_GUARD = textwrap.dedent("""\
        def setX(level) {
            Integer o = safeIntArg(other, 0)
            Integer v = level as Integer
            hubBypass("setX", [v: v, o: o])
        }
    """)

    # Good: the first param `level` itself goes through safeIntArg; the other coercion is also guarded.
    GOOD_SCALAR_FULLY_GUARDED = textwrap.dedent("""\
        def setX(level) {
            Integer v = safeIntArg(level, 0)
            Integer o = safeIntArg(other, 0)
            hubBypass("setX", [v: v, o: o])
        }
    """)

    def test_scalar_partial_guard_flags_unguarded_first_param(self):
        """
        Must-catch: safeIntArg on a non-first param does NOT exempt a raw
        ``level as Integer`` cast on the first param.

        Non-vacuity: reverting the fix (restoring the unconditional
        ``if SAFE_INT_ARG_RE.search(body_clean): ... continue``) makes the rule
        return [] for BAD_SCALAR_PARTIAL_GUARD, failing this assertion.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.BAD_SCALAR_PARTIAL_GUARD)
        assert any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Expected RULE37 for scalar partial-guard (level raw-cast, other guarded), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE37_unsafe_int_coercion'), (
            f"RULE37 scalar partial-guard finding must carry severity='FAIL'; got: {findings}"
        )

    def test_scalar_fully_guarded_passes(self):
        """
        Must-not-catch: when the first param itself is safeIntArg-guarded (and all
        other coercions too), the method must NOT flag.
        """
        from lint_rules.bp26_unsafe_int_coercion import check_rule37_unsafe_int_coercion
        findings = run_rule(check_rule37_unsafe_int_coercion, self.GOOD_SCALAR_FULLY_GUARDED)
        assert not any(f['rule_id'] == 'RULE37_unsafe_int_coercion' for f in findings), (
            f"Fully-guarded scalar method must not flag RULE37, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE32 delegation-following — SHOULD-ON method delegating to a lib helper that
# lacks ensureSwitchOn() must be flagged (closed-mechanism fix #10).
# ---------------------------------------------------------------------------

class TestRule32DelegationFollowing:
    """
    RULE32 delegation-following: a SHOULD-ON method (setSpeed/setMode/etc.) with
    no DIRECT API call previously escaped the auto-on scan entirely
    (``if not API_CALL_RE.search(body_clean): continue``).  The fix follows a
    same-file delegate (handleX/doSetX/setFanSpeed-style); if the delegate makes
    the API call but neither the caller nor the delegate calls ensureSwitchOn(),
    the auto-on guard is missing across the delegation boundary → BP24-B.
    """

    # Bad: setSpeed delegates to handleSpeed (which makes the API call) but neither
    # setSpeed nor handleSpeed calls ensureSwitchOn().
    BAD_DELEGATE_NO_GUARD = textwrap.dedent("""\
        def setSpeed(spd) {
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Good: the delegate handleSpeed carries the ensureSwitchOn() guard.
    GOOD_DELEGATE_CALLEE_GUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            ensureSwitchOn()
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Also-good: the caller itself carries the guard before delegating.
    GOOD_DELEGATE_CALLER_GUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            ensureSwitchOn()
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Bad (multi-delegate gap): setSpeed delegates FIRST to setMode (an auto-path
    # helper with NO direct API call — itself guarded) and THEN to handleSpeed
    # (the normal path, which makes the real API call and has NO own guard).
    # setSpeed itself has no ensureSwitchOn().  This is the exact shape RULE32's
    # first-delegate-only resolution missed: it followed setMode (no direct API
    # → bailed) and never reached handleSpeed.  Following all first-hop delegates
    # must flag this.
    BAD_MULTI_DELEGATE_LATER_UNGUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            if (spd == "auto") {
                setMode(spd)
                return
            }
            handleSpeed(spd)
        }

        def setMode(mode) {
            ensureSwitchOn()
            handleMode(mode)
        }

        def handleMode(mode) {
            hubBypass("setPurifierMode", [mode: mode])
        }

        def handleSpeed(spd) {
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Good (multi-delegate, all protected): setSpeed delegates to setMode (no
    # direct API, guarded) AND handleSpeed — but handleSpeed carries its own
    # ensureSwitchOn().  Every API-calling delegate is guarded → no finding.
    GOOD_MULTI_DELEGATE_ALL_GUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            if (spd == "auto") {
                setMode(spd)
                return
            }
            handleSpeed(spd)
        }

        def setMode(mode) {
            ensureSwitchOn()
            handleMode(mode)
        }

        def handleMode(mode) {
            hubBypass("setPurifierMode", [mode: mode])
        }

        def handleSpeed(spd) {
            ensureSwitchOn()
            hubBypass("setLevel", [level: spd])
        }
    """)

    def test_delegate_callee_unguarded_flags(self):
        """
        Must-catch: SHOULD-ON method delegating to an unguarded API-calling callee
        must flag RULE32 BP24-B.

        Non-vacuity: reverting the fix (restoring ``if not API_CALL_RE.search:
        continue``) makes the rule return [] for BAD_DELEGATE_NO_GUARD (setSpeed
        has no direct API call so it would be skipped entirely), failing this.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.BAD_DELEGATE_NO_GUARD)
        assert any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"Expected RULE32 for SHOULD-ON method delegating to unguarded callee, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE32_auto_on_guard_missing'), (
            f"RULE32 delegation finding must carry severity='FAIL'; got: {findings}"
        )

    def test_delegate_callee_guarded_passes(self):
        """Must-not-catch: when the delegate callee has ensureSwitchOn(), no finding."""
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_DELEGATE_CALLEE_GUARDED)
        assert not any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"Delegate callee with ensureSwitchOn() must not flag RULE32, got: {findings}"
        )

    def test_delegate_caller_guarded_passes(self):
        """Must-not-catch: when the caller itself has ensureSwitchOn() before delegating, no finding."""
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_DELEGATE_CALLER_GUARDED)
        assert not any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"Caller with ensureSwitchOn() before delegate must not flag RULE32, got: {findings}"
        )

    def test_multi_delegate_later_unguarded_flags(self):
        """
        Must-catch (closed-mechanism gap fix): SHOULD-ON method with NO own guard
        that delegates FIRST to a no-direct-API (guarded) helper (setMode) and
        THEN to an unguarded API-calling helper (handleSpeed) must flag RULE32.

        This is the exact setSpeed→setMode→handleSpeed shape that first-delegate-
        only resolution missed: it followed setMode (no direct API → bailed) and
        never reached handleSpeed.  Following ALL first-hop delegates catches it.

        Non-vacuity: reverting the fix (returning only the FIRST resolvable
        delegate body) makes the rule resolve setMode, find no direct API call,
        skip, and return [] for this fixture — failing this assertion.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(
            check_rule32_auto_on_guard_missing, self.BAD_MULTI_DELEGATE_LATER_UNGUARDED
        )
        assert any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            "Expected RULE32 for SHOULD-ON method whose LATER delegate makes an "
            f"unguarded API call, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE32_auto_on_guard_missing'), (
            f"RULE32 multi-delegate finding must carry severity='FAIL'; got: {findings}"
        )

    def test_multi_delegate_all_guarded_passes(self):
        """
        Must-not-catch: SHOULD-ON method delegating to multiple helpers where
        every API-calling delegate carries ensureSwitchOn() — no finding even
        though following all delegates now reaches handleSpeed.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(
            check_rule32_auto_on_guard_missing, self.GOOD_MULTI_DELEGATE_ALL_GUARDED
        )
        assert not any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"All API-calling delegates guarded must not flag RULE32, got: {findings}"
        )

    # Bad (2-hop transitive gap): setSpeed → setSpeedLevel (no direct API, no
    # guard) → handleSpeed (unguarded API).  The unguarded API call is TWO hops
    # from setSpeed.  First-hop-only resolution reached setSpeedLevel, found no
    # direct API call, and stopped — never reaching handleSpeed.  Transitive
    # following walks setSpeed → setSpeedLevel → handleSpeed and flags the
    # unguarded leaf.  (All three names are in _DELEGATE_CALL_RE's vocabulary so
    # the chain is actually followed.)
    BAD_TWO_HOP_UNGUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            setSpeedLevel(spd)
        }

        def setSpeedLevel(spd) {
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Good (2-hop transitive, guard on the path at the middle hop): setSpeed →
    # setSpeedLevel (ensureSwitchOn, no direct API) → handleSpeed (unguarded
    # API).  Because setSpeedLevel powers the device on before delegating,
    # handleSpeed's API call is protected.  The guard on the intermediate hop
    # must prune handleSpeed's subtree.
    GOOD_TWO_HOP_GUARD_ON_PATH = textwrap.dedent("""\
        def setSpeed(spd) {
            setSpeedLevel(spd)
        }

        def setSpeedLevel(spd) {
            ensureSwitchOn()
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Good (2-hop transitive, guard on the leaf): setSpeed → setSpeedLevel (no
    # guard, no direct API) → handleSpeed (ensureSwitchOn + API).  The leaf
    # guards itself.
    GOOD_TWO_HOP_GUARD_ON_LEAF = textwrap.dedent("""\
        def setSpeed(spd) {
            setSpeedLevel(spd)
        }

        def setSpeedLevel(spd) {
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            ensureSwitchOn()
            hubBypass("setLevel", [level: spd])
        }
    """)

    # Bad (delegation cycle + unguarded leaf): exercises the visited-set's
    # cycle-safety.  setSpeed → setSpeedLevel → handleSpeed → handleLoop →
    # setSpeedLevel (cycle back) and handleSpeed also makes an unguarded API
    # call.  Without the visited-set this would loop forever; with it, the
    # traversal terminates and still flags the unguarded API call in handleSpeed.
    BAD_CYCLE_UNGUARDED = textwrap.dedent("""\
        def setSpeed(spd) {
            setSpeedLevel(spd)
        }

        def setSpeedLevel(spd) {
            handleSpeed(spd)
        }

        def handleSpeed(spd) {
            handleLoop(spd)
            hubBypass("setLevel", [level: spd])
        }

        def handleLoop(spd) {
            setSpeedLevel(spd)
        }
    """)

    def test_two_hop_unguarded_flags(self):
        """
        Must-catch (closed-mechanism transitive fix): SHOULD-ON method whose
        unguarded API call is reached only via a 2-hop chain
        (setSpeed → helperA no-direct-API/guard-clean → helperB unguarded API)
        must flag RULE32 BP24-B.

        Non-vacuity: reverting the traversal back to first-hop-only resolution
        makes the rule resolve helperA, find no direct API call, stop without
        recursing into helperB, and return [] for this fixture — failing this
        assertion.  Only transitive following reaches the unguarded leaf.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.BAD_TWO_HOP_UNGUARDED)
        assert any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            "Expected RULE32 for SHOULD-ON method whose 2-hop-deep delegate makes "
            f"an unguarded API call, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE32_auto_on_guard_missing'), (
            f"RULE32 two-hop finding must carry severity='FAIL'; got: {findings}"
        )

    def test_two_hop_guard_on_path_passes(self):
        """
        Must-not-catch: a 2-hop chain where the intermediate hop (helperA)
        carries ensureSwitchOn() before delegating to helperB.  The guard on the
        path powers the device on first, so helperB's API call is protected — no
        finding even though following the chain reaches the API-calling leaf.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_TWO_HOP_GUARD_ON_PATH)
        assert not any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"Guard on the intermediate delegation hop must protect the leaf, got: {findings}"
        )

    def test_two_hop_guard_on_leaf_passes(self):
        """
        Must-not-catch: a 2-hop chain where the API-calling leaf (helperB) guards
        itself with ensureSwitchOn().  No finding.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.GOOD_TWO_HOP_GUARD_ON_LEAF)
        assert not any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            f"API-calling leaf guarding itself must not flag RULE32, got: {findings}"
        )

    def test_delegation_cycle_terminates_and_flags(self):
        """
        Cycle-safety: a delegation cycle (setSpeed → helperA → helperB → handleA
        → helperA) with an unguarded API call in helperB must terminate (the
        visited-set breaks the cycle) and still flag the unguarded call.  A
        non-terminating traversal would hang the test run.
        """
        from lint_rules.bp24_auto_on_guard_missing import check_rule32_auto_on_guard_missing
        findings = run_rule(check_rule32_auto_on_guard_missing, self.BAD_CYCLE_UNGUARDED)
        assert any(f['rule_id'] == 'RULE32_auto_on_guard_missing' for f in findings), (
            "Expected RULE32 for SHOULD-ON method reaching an unguarded API call "
            f"through a delegation cycle (and traversal must terminate), got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE39 -- CHANGELOG user-facing TMI lint
# ---------------------------------------------------------------------------

from lint_rules.changelog_tmi import check_rule39_changelog_tmi


class TestRule39ChangelogTmi:
    """
    RULE39: implementation-detail jargon must not appear in CHANGELOG.md
    user-facing version-section bullets (### Fixed / ### Changed / ### Added).

    Covers four jargon categories:
      (i)   Exception class names (NullPointerException, etc.)
      (ii)  Internal method names not in the public-command allowlist
      (iii) Tracker references (issue #N, PR #N)
      (iv)  Bare catalog labels (BP<N>, RULE<N>)

    Non-vacuity contracts:
      - must-catch tests FAIL if the rule predicate is disabled or narrowed.
      - must-not-catch tests FAIL if the rule over-fires on clean content.
      - The ### Internal exclusion test confirms the scope boundary.
      - The preamble exclusion test confirms the preamble is out of scope.

    Both-ways proof: orchestrator-owned.
    """

    @staticmethod
    def _run(src: str) -> list:
        """Invoke RULE39 against src as if it were CHANGELOG.md."""
        path = REPO_ROOT / 'CHANGELOG.md'
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        return check_rule39_changelog_tmi(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    @staticmethod
    def _run_nonchangelog(src: str) -> list:
        """Invoke RULE39 against src as a non-CHANGELOG file -- must return []."""
        path = REPO_ROOT / 'Drivers' / 'Levoit' / 'SomeDriver.groovy'
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        return check_rule39_changelog_tmi(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    # -----------------------------------------------------------------------
    # Must-catch: category (i) -- exception-class jargon
    # -----------------------------------------------------------------------

    def test_catches_exception_class_name(self):
        """
        NullPointerException in a user-facing Fixed bullet must flag RULE39.

        Non-vacuity: removing the _EXCEPTION_CLASS_RE scan loop returns [] here,
        making this test FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Command silently fails.** A NullPointerException in the polling loop caused no output.
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE39_changelog_tmi' for f in findings), (
            f"Expected RULE39_changelog_tmi for exception class name, got: {findings}"
        )
        assert any('NullPointerException' in f['title'] for f in findings
                   if f['rule_id'] == 'RULE39_changelog_tmi'), (
            f"Finding should name the matched exception class, got: {findings}"
        )

    def test_catches_groovy_cast_exception(self):
        """GroovyCastException in a user-facing bullet must flag RULE39."""
        src = textwrap.dedent("""\
            ## [2.5] - 2026-05-04

            ### Fixed

            - **Blank parameter silently fails.** GroovyCastException thrown on empty Rule Machine slot.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'GroovyCastException' in f['title']
            for f in findings
        ), f"Expected GroovyCastException finding, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-catch: category (ii) -- internal method-name jargon
    # -----------------------------------------------------------------------

    def test_catches_internal_method_name(self):
        """
        updateDevices() in a user-facing Fixed bullet must flag RULE39.

        Non-vacuity: removing the _METHOD_CALL_RE scan loop returns [] here.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Polling resumes after reboot.** Fixed a bug in updateDevices() that skipped re-registration.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'updateDevices()' in f['title']
            for f in findings
        ), f"Expected updateDevices() finding, got: {findings}"

    def test_catches_sendbypassrequest_method(self):
        """sendBypassRequest() is an internal method and must flag."""
        src = textwrap.dedent("""\
            ## [2.4] - 2026-05-01

            ### Fixed

            - **API call silently dropped.** sendBypassRequest() now retries on transient 500.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'sendBypassRequest()' in f['title']
            for f in findings
        ), f"Expected sendBypassRequest() finding, got: {findings}"

    def test_bare_requirenonemptyenum_in_fixed_section_flagged(self):
        """
        requireNonEmptyEnum (bare, no parens) in a user-facing Fixed bullet must flag RULE39.

        Non-vacuity: removing 'requireNonEmptyEnum' from _INTERNAL_JARGON_NAMES in
        changelog_tmi.py causes this test to FAIL (no RULE39 finding is emitted).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Blank string no longer slips past guard.** A new requireNonEmptyEnum guard rejects empty inputs.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'requireNonEmptyEnum' in f['title']
            for f in findings
        ), f"Expected requireNonEmptyEnum bare-name RULE39 finding, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-catch: category (iii) -- tracker references
    # -----------------------------------------------------------------------

    def test_catches_issue_hash_n(self):
        """
        issue #N in a user-facing bullet must flag RULE39.

        Non-vacuity: removing the _TRACKER_REF_RE scan loop returns [] here.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Changed

            - **Poll routing refactored** (issue #3 AC #3). Substring matching replaced.
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE39_changelog_tmi' for f in findings), (
            f"Expected RULE39_changelog_tmi for issue #N, got: {findings}"
        )

    def test_catches_pr_hash_n(self):
        """PR #N in a user-facing bullet must flag RULE39."""
        src = textwrap.dedent("""\
            ## [2.3] - 2026-04-28

            ### Added

            - **OasisMist 1000S support.** Based on PR #502 (OPEN/CHANGES_REQUESTED).
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE39_changelog_tmi' for f in findings), (
            f"Expected RULE39_changelog_tmi for PR #N, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-catch: category (iv) -- bare catalog labels
    # -----------------------------------------------------------------------

    def test_catches_bp_label(self):
        """
        BP22 in a user-facing bullet must flag RULE39.

        Non-vacuity: removing the _CATALOG_LABEL_RE scan loop returns [] here.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Network outage no longer spams ERROR log (BP22).** One-time WARN is logged instead.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'BP22' in f['title']
            for f in findings
        ), f"Expected BP22 catalog label finding, got: {findings}"

    def test_catches_rule_label(self):
        """RULE37 in a user-facing bullet must flag RULE39."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Blank number input now falls back safely.** Enforced by RULE37 going forward.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'RULE37' in f['title']
            for f in findings
        ), f"Expected RULE37 catalog label finding, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-not-catch: public command allowlist
    # -----------------------------------------------------------------------

    def test_setlevel_is_allowed(self):
        """
        setLevel() is a public driver command and must NOT flag RULE39.

        Non-vacuity: removing 'setLevel' from _PUBLIC_COMMANDS causes this test
        to FAIL (the rule would flag it as an internal method name).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **setLevel(null) from Rule Machine no longer silently fails.**
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'setLevel()' in f['title']
            for f in findings
        ), f"setLevel() is a public command and must not flag, got: {findings}"

    def test_setmistlevel_is_allowed(self):
        """setMistLevel() is a public driver command and must NOT flag RULE39."""
        src = textwrap.dedent("""\
            ## [2.5] - 2026-05-04

            ### Fixed

            - **setMistLevel(0) now turns the device off.**
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'setMistLevel()' in f['title']
            for f in findings
        ), f"setMistLevel() is a public command and must not flag, got: {findings}"

    def test_clean_bullet_passes(self):
        """A plain-language user-facing bullet with no jargon must not flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Polling resumes after a hub reboot.** The poll schedule now persists across reboots.
            - **Network outage no longer spams the error log.** One warning is logged when the outage begins.
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE39_changelog_tmi' for f in findings), (
            f"Clean bullets must not flag RULE39, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: ### Internal exclusion
    # -----------------------------------------------------------------------

    def test_internal_section_excluded(self):
        """
        Exception class names and method names in ### Internal bullets must NOT flag.

        Non-vacuity: removing the _INTERNAL_HEADER exclusion causes this test
        to FAIL (both internal items would be flagged).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Internal

            - Lint rule RULE37 catches NullPointerException-class coercions. sendBypassRequest() retries on 500.
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE39_changelog_tmi' for f in findings), (
            f"### Internal bullets must not trigger RULE39, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: preamble exclusion
    # -----------------------------------------------------------------------

    def test_preamble_excluded(self):
        """
        Content before the first ## [ line must not flag, even if it contains jargon.

        Non-vacuity: removing the in_version_section guard causes this test
        to FAIL (the preamble line would be flagged).
        """
        src = textwrap.dedent("""\
            # Changelog

            This tracks NullPointerException fixes and RULE37 enforcement.

            ## [Unreleased]

            ### Fixed

            - **Plain-language bullet.** No jargon here.
        """)
        findings = self._run(src)
        # Should not flag the preamble line
        flagged_lines = [f['line'] for f in findings if f['rule_id'] == 'RULE39_changelog_tmi']
        preamble_line = 3  # "This tracks NullPointerException fixes..."
        assert preamble_line not in flagged_lines, (
            f"Preamble line {preamble_line} must not flag RULE39, got findings at lines: {flagged_lines}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: non-CHANGELOG file
    # -----------------------------------------------------------------------

    def test_non_changelog_file_not_checked(self):
        """
        RULE39 must return [] for any file that is not named CHANGELOG.md.

        Non-vacuity: removing the path.name != 'CHANGELOG.md' gate causes this
        test to FAIL when exception class names appear in non-changelog files.
        """
        src = "- **NullPointerException fix (BP22, RULE37).** issue #3 sendBypassRequest()\n"
        findings = self._run_nonchangelog(src)
        assert findings == [], (
            f"RULE39 must not fire on non-CHANGELOG files, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: additional public-command allowlist entries (NIT 2)
    # -----------------------------------------------------------------------

    def test_configure_is_allowed(self):
        """
        configure() is a Hubitat Configuration-capability command and must NOT
        flag RULE39.

        Non-vacuity: removing 'configure' from _PUBLIC_COMMANDS causes this test
        to FAIL (the rule would flag it as an internal method name).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **configure() no longer throws on first run.** The command now initialises state before polling.
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'configure()' in f['title']
            for f in findings
        ), f"configure() is a public command and must not flag, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-catch: category (iv) broadened -- BP#N / RULE#N hash forms
    # -----------------------------------------------------------------------

    def test_bp_hash_form_in_fixed_section_flagged(self):
        """
        BP#1, BP#26, RULE#37, RULE#39 in user-facing bullets must flag RULE39.

        Non-vacuity: reverting _CATALOG_LABEL_RE to r'\\b(BP\\d+|RULE\\d+)\\b'
        (removing optional '#') causes this test to FAIL -- the hash forms are
        no longer matched.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Blank parameter no longer silently fails (BP#26).** Safe fallback applied.
            - **Two-arg update signature enforced (BP#1).** Polling no longer throws.
            - **Coercion enforced by RULE#37 going forward.** No behavior change.
            - **Scope tracked by RULE#39.** No behavior change.
        """)
        findings = self._run(src)
        flagged_labels = {
            f['title'].split("'")[1]
            for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'catalog label' in f['title']
        }
        for label in ('BP#26', 'BP#1', 'RULE#37', 'RULE#39'):
            assert label in flagged_labels, (
                f"Expected catalog label {label!r} to flag RULE39, got flagged: {flagged_labels}"
            )

    # -----------------------------------------------------------------------
    # Must-not-catch: BREAKING keyword is not a catalog label
    # -----------------------------------------------------------------------

    def test_breaking_not_flagged_as_catalog_label(self):
        """
        BREAKING in a user-facing bullet must NOT be flagged as a catalog label.

        Non-vacuity: adding r'\\bBREAKING\\b' to _CATALOG_LABEL_RE would cause
        this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **BREAKING (Core 300S/400S/600S):** Some user-facing prose.
        """)
        findings = self._run(src)
        catalog_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'catalog label' in f['title']
        ]
        assert not catalog_findings, (
            f"BREAKING must not be flagged as a catalog label, got: {catalog_findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: non-digit suffixes are not catalog labels
    # -----------------------------------------------------------------------

    def test_bp_no_digit_after_prefix_not_flagged(self):
        """
        BP, BPx, BP123BC, RULEa1, RULEx -- forms with no digit-only suffix
        immediately after BP/RULE -- must NOT flag as catalog labels.

        Non-vacuity: a broad regex like r'\\bBP\\w+\\b' would flag BPx and
        BP123BC, making this test FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **BP tracking discipline improved.** BPx notation is avoided; BP123BC is not a real label. RULEa1 and RULEx are similarly unrelated tokens. This BP-style sentence has no trailing digit sequence.
        """)
        findings = self._run(src)
        catalog_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'catalog label' in f['title']
        ]
        assert not catalog_findings, (
            f"Non-digit-suffix BP/RULE tokens must not flag as catalog labels, got: {catalog_findings}"
        )

    # -----------------------------------------------------------------------
    # Must-catch: bare applyStatus / sendBypassRequest (no parens)
    # -----------------------------------------------------------------------

    def test_bare_applystatus_in_fixed_section_flagged(self):
        """
        Bare 'applyStatus' (no parens) in a user-facing Fixed bullet must flag RULE39.

        Non-vacuity: removing 'applyStatus' from _INTERNAL_JARGON_NAMES causes
        this test to FAIL (the bare form is no longer matched).
        """
        src = textwrap.dedent("""\
            ## [2.2] - 2026-04-27

            ### Added

            - **Spock unit-test spec** for LV600S -- happy-path applyStatus from fixture plus field assertions.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'applyStatus' in f['title']
            for f in findings
        ), f"Expected bare 'applyStatus' to flag RULE39, got: {findings}"

    def test_bare_sendbypassrequest_in_added_section_flagged(self):
        """
        Bare 'sendBypassRequest' (no parens) in a user-facing Added bullet must flag.

        Non-vacuity: removing 'sendBypassRequest' from _INTERNAL_JARGON_NAMES
        causes this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **API call retry added.** The sendBypassRequest path now retries once on 500.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'sendBypassRequest' in f['title']
            for f in findings
        ), f"Expected bare 'sendBypassRequest' to flag RULE39, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-not-catch: plain English words that superficially resemble internals
    # -----------------------------------------------------------------------

    def test_english_updated_not_flagged(self):
        """
        The English verb 'updated' in a bullet must NOT flag as internal jargon.

        Non-vacuity: adding 'update' or 'updated' to _INTERNAL_JARGON_NAMES
        would cause this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Changed

            - **Polling schedule updated** to use a persistent cron.
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'jargon' in f['title'].lower()
               and 'updated' in f['title']
        ]
        assert not jargon_findings, (
            f"English 'updated' must not flag as internal jargon, got: {jargon_findings}"
        )

    def test_english_installed_not_flagged(self):
        """'installed' as English verb must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - **Levoit Dual 200S Humidifier driver installed** via HPM.
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'installed' in f['title']
        ]
        assert not jargon_findings, (
            f"English 'installed' must not flag as internal jargon, got: {jargon_findings}"
        )

    def test_english_configure_not_flagged(self):
        """'configure' as English verb (no parens) must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **No need to configure the parent after upgrading.**
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'configure' in f['title']
               and 'jargon' in f['title'].lower()
        ]
        assert not jargon_findings, (
            f"English 'configure' (bare, no parens) must not flag, got: {jargon_findings}"
        )

    def test_applyStatus_with_parens_still_flagged_via_method_call_re(self):
        """
        applyStatus() WITH parens must still flag via _METHOD_CALL_RE path.

        This preserves the existing parens-required predicate; the bare-name
        path is additive, not a replacement.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Status parsing improved.** The applyStatus() function now handles missing fields.
        """)
        findings = self._run(src)
        assert any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'applyStatus()' in f['title']
            for f in findings
        ), f"Expected applyStatus() (with parens) to flag RULE39, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-not-catch: forceReinitialize / resetAllChildren / resyncEquipment /
    #                 probeNightLight are public parent-driver commands
    # -----------------------------------------------------------------------

    def test_forceReinitialize_is_allowed(self):
        """
        forceReinitialize() is a public parent-driver command and must NOT flag.

        Non-vacuity: removing 'forceReinitialize' from _PUBLIC_COMMANDS causes
        this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Run forceReinitialize() on the parent device after upgrading** to re-arm the poll schedule.
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'forceReinitialize()' in f['title']
            for f in findings
        ), f"forceReinitialize() is a public command and must not flag, got: {findings}"

    def test_resetAllChildren_is_allowed(self):
        """resetAllChildren() is a public parent-driver command and must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Use resetAllChildren() to re-create child devices** if they show stale state.
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'resetAllChildren()' in f['title']
            for f in findings
        ), f"resetAllChildren() is a public command and must not flag, got: {findings}"

    def test_resyncEquipment_is_allowed(self):
        """resyncEquipment() is a public parent-driver command and must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - **Run resyncEquipment() from the parent device** to refresh all child configModule assignments.
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'resyncEquipment()' in f['title']
            for f in findings
        ), f"resyncEquipment() is a public command and must not flag, got: {findings}"

    def test_probeNightLight_is_allowed(self):
        """probeNightLight() is a public parent-driver command and must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - **Run probeNightLight() from the parent device** to detect nightlight hardware presence.
        """)
        findings = self._run(src)
        assert not any(
            f['rule_id'] == 'RULE39_changelog_tmi' and 'probeNightLight()' in f['title']
            for f in findings
        ), f"probeNightLight() is a public command and must not flag, got: {findings}"

    # -----------------------------------------------------------------------
    # Must-catch: section-transition -- user-facing scope re-entered after Internal
    # -----------------------------------------------------------------------

    def test_user_facing_reentered_after_internal(self):
        """
        After a ### Internal subsection, a subsequent ### Changed section must
        re-enter user-facing scope, and jargon in that ### Changed section must
        flag RULE39.

        Non-vacuity: removing the '### changed' entry from _USER_FACING_HEADERS
        would cause this test to FAIL (### Changed would not re-enter scope and
        the Exception class in it would not be flagged).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - **Some good user-facing fix.** No jargon here.

            ### Internal

            - **safeIntArg() refactored.** Internal implementation change, intentional jargon.

            ### Changed

            - **NullPointerException no longer thrown on blank input.** Exceptions were silently swallowed.
        """)
        findings = self._run(src)
        # The ### Internal bullet must NOT flag
        internal_flags = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and f['line'] == 9
        ]
        assert not internal_flags, (
            f"### Internal bullet must not flag RULE39, got: {internal_flags}"
        )
        # The ### Changed bullet MUST flag for NullPointerException
        changed_flags = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'NullPointerException' in f['title']
        ]
        assert changed_flags, (
            f"NullPointerException in ### Changed (after ### Internal) must flag RULE39, "
            f"got findings: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch: names deliberately excluded from _INTERNAL_JARGON_NAMES
    # peelEnvelope / seedPrefs / handleEvent.  Excluded under the reactive-grow
    # policy: peelEnvelope and seedPrefs have zero codebase presence (anticipatory
    # inclusions are not eligible per docstring policy); handleEvent is also
    # Hubitat platform vocabulary (lifecycle callback name) so the bare-name
    # path could over-suppress legitimate user-facing prose.  Parens-form
    # `handleEvent()` is still flagged via _METHOD_CALL_RE.  These tests lock
    # the exclusion: re-adding any of these three names to the frozenset
    # causes the corresponding test to FAIL.
    # -----------------------------------------------------------------------

    def test_bare_peelenvelope_not_flagged(self):
        """
        'peelEnvelope' bare (no parens) in a user-facing bullet must NOT flag RULE39.

        Non-vacuity: re-adding 'peelEnvelope' to _INTERNAL_JARGON_NAMES causes
        this test to FAIL (the bare-name path then matches).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - The peelEnvelope helper now skips empty results.
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'peelEnvelope' in f['title']
        ]
        assert not jargon_findings, (
            f"'peelEnvelope' is NOT in _INTERNAL_JARGON_NAMES and must not flag, got: {jargon_findings}"
        )

    def test_bare_seedprefs_not_flagged(self):
        """
        'seedPrefs' bare (no parens) in a user-facing bullet must NOT flag RULE39.

        Non-vacuity: re-adding 'seedPrefs' to _INTERNAL_JARGON_NAMES causes
        this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - seedPrefs runs once per device lifecycle.
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'seedPrefs' in f['title']
        ]
        assert not jargon_findings, (
            f"'seedPrefs' is NOT in _INTERNAL_JARGON_NAMES and must not flag, got: {jargon_findings}"
        )

    def test_bare_handleevent_not_flagged(self):
        """
        'handleEvent' bare (no parens) in a user-facing bullet must NOT flag RULE39.

        This exact phrasing is the 'Hubitat platform vocabulary' usage the WARN-2
        removal protects: a user-facing note about the lifecycle callback is NOT
        jargon-dump.  The parens-form handleEvent() is still flagged via
        _METHOD_CALL_RE (analogous shape to test_applyStatus_with_parens_still_flagged_via_method_call_re).

        Non-vacuity: re-adding 'handleEvent' to _INTERNAL_JARGON_NAMES causes
        this test to FAIL.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - The driver's handleEvent lifecycle callback now registers on install.
        """)
        findings = self._run(src)
        jargon_findings = [
            f for f in findings
            if f['rule_id'] == 'RULE39_changelog_tmi' and 'handleEvent' in f['title']
               and 'jargon' in f['title'].lower()
        ]
        assert not jargon_findings, (
            f"'handleEvent' (bare, no parens) is NOT in _INTERNAL_JARGON_NAMES and must not flag, "
            f"got: {jargon_findings}"
        )


# ---------------------------------------------------------------------------
# RULE41 -- internal device-name shorthand leak into user-facing prose
# ---------------------------------------------------------------------------

from lint_rules.device_shorthand_leak import check_rule41_device_shorthand_leak


class TestRule41DeviceShorthandLeak:
    """
    RULE41: internal device-name shorthands (Sup6000S, OM1000S, Core200S, ...)
    must not appear in user-facing prose (levoitManifest.json releaseNotes,
    CHANGELOG.md, Drivers/Levoit/readme.md).

    Non-vacuity contracts:
      - must-catch tests FAIL if the denylist entry is removed or the scan is
        disabled.
      - must-not-catch tests FAIL if the rule over-fires on public names, real
        hardware model codes, or out-of-scope dev-doc paths.

    Both-ways proof: orchestrator-owned.
    """

    @staticmethod
    def _run(src: str, basename: str = 'CHANGELOG.md', parent: str = None) -> list:
        """Invoke RULE41 against src as a named in-scope user-facing file."""
        if basename == 'readme.md':
            path = REPO_ROOT / 'Drivers' / 'Levoit' / 'readme.md'
        elif basename == 'levoitManifest.json':
            path = REPO_ROOT / 'levoitManifest.json'
        else:
            path = REPO_ROOT / basename
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        return check_rule41_device_shorthand_leak(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    @staticmethod
    def _run_at_path(src: str, path: Path) -> list:
        """Invoke RULE41 against src at an arbitrary path (for out-of-scope tests)."""
        raw_lines = src.splitlines()
        from lint_rules.groovy_lite import clean_source
        _, cleaned_lines = clean_source(src)
        return check_rule41_device_shorthand_leak(
            path=path,
            raw_lines=raw_lines,
            cleaned_lines=cleaned_lines,
            raw_text=src,
            config={},
            rel_base=REPO_ROOT,
        )

    # -----------------------------------------------------------------------
    # Must-catch
    # -----------------------------------------------------------------------

    def test_catches_sup6000s_in_releasenotes_shaped_string(self):
        """
        'Sup6000S' in the manifest releaseNotes value must flag RULE41 with the
        'Superior 6000S' suggestion. This is the confirmed v2.6 leak.

        Non-vacuity: removing the 'Sup6000S' denylist entry returns [] here.
        """
        src = '  "releaseNotes": "2.6 - Fixes Sup6000S setDisplay in sleep mode.",'
        findings = self._run(src, basename='levoitManifest.json')
        matches = [f for f in findings if f['rule_id'] == 'RULE41_device_shorthand_leak'
                   and 'Sup6000S' in f['title']]
        assert matches, f"Expected Sup6000S RULE41 finding, got: {findings}"
        assert 'Superior 6000S' in matches[0]['title'], (
            f"Finding should suggest the public name 'Superior 6000S', got: {matches[0]['title']}"
        )

    def test_catches_om1000s_in_changelog(self):
        """'OM1000S' in a CHANGELOG user-facing subsection must flag with 'OasisMist 1000S'."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - Fixes OM1000S mist level reporting.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        matches = [f for f in findings if f['rule_id'] == 'RULE41_device_shorthand_leak'
                   and 'OM1000S' in f['title']]
        assert matches, f"Expected OM1000S RULE41 finding, got: {findings}"
        assert 'OasisMist 1000S' in matches[0]['title'], (
            f"Should suggest 'OasisMist 1000S', got: {matches[0]['title']}"
        )

    def test_catches_om450s_in_readme(self):
        """'OM450S' contraction in bare readme prose must flag with 'OasisMist 450S'."""
        src = "OM450S now reports humidity."
        findings = self._run(src, basename='readme.md')
        assert any(f['rule_id'] == 'RULE41_device_shorthand_leak' and 'OM450S' in f['title']
                   for f in findings), f"Expected OM450S finding, got: {findings}"

    def test_catches_multiple_shorthands_one_line(self):
        """Two contraction shorthands on one line produce two findings."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - Sup6000S and OM1000S now share the mist-level logic.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        names = {f['title'].split("'")[1] for f in findings
                 if f['rule_id'] == 'RULE41_device_shorthand_leak'}
        assert 'Sup6000S' in names and 'OM1000S' in names, (
            f"Expected both Sup6000S and OM1000S, got: {names}"
        )

    def test_catches_lv600shc_abbreviation(self):
        """'LV600SHC' must flag with 'LV600S Hub Connect'."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - LV600SHC mist fix.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert any('LV600S Hub Connect' in f['title'] for f in findings
                   if f['rule_id'] == 'RULE41_device_shorthand_leak'), (
            f"Expected LV600S Hub Connect suggestion, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch
    # -----------------------------------------------------------------------

    def test_does_not_catch_public_superior_name(self):
        """The public 'Superior 6000S' (with space) must NOT flag."""
        src = '  "releaseNotes": "2.6 - Fixes Superior 6000S setDisplay in sleep mode.",'
        findings = self._run(src, basename='levoitManifest.json')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Public name 'Superior 6000S' must not flag, got: {findings}"
        )

    def test_does_not_catch_real_model_code(self):
        """A real hardware model code 'LEH-S601S-WUS' must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - Adds support for LEH-S601S-WUS regional variant.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Real model code must not flag, got: {findings}"
        )

    def test_does_not_catch_public_oasismist_with_space(self):
        """The public 'OasisMist 1000S' (with space) must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - OasisMist 1000S mist fix.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Public 'OasisMist 1000S' must not flag, got: {findings}"
        )

    def test_does_not_catch_lv600s_public_name(self):
        """'LV600S' alone IS the public name (not a leak) -- must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - LV600S mist level fix.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"'LV600S' is the public name and must not flag, got: {findings}"
        )

    def test_does_not_catch_core_family_public_no_space_name(self):
        """
        'Core200S'/'Core600S' (no space) ARE the manifest public names, NOT
        leaks -- must NOT flag. This is the authoritative-derivation correction:
        the Core family genuinely uses the no-space form in driver metadata.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Fixed

            - Core200S and Core600S now report PM2.5 on dashboards.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Core family no-space form is the public name and must not flag, got: {findings}"
        )

    def test_does_not_catch_manifest_non_releasenotes_line(self):
        """
        A manifest line that is NOT the releaseNotes value is out of scope, even
        if it contains a contraction -- only the releaseNotes value is scanned.
        Uses a contraction (Sup6000S) so the scope gate is genuinely exercised:
        if the rule scanned all manifest lines, this WOULD flag.
        """
        src = '      "description": "alias Sup6000S for the Superior 6000S driver",'
        findings = self._run(src, basename='levoitManifest.json')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Non-releaseNotes manifest line is out of scope, got: {findings}"
        )

    def test_does_not_catch_real_vesync_device_type_literal(self):
        """
        'Dual200S' / 'Classic200S' / 'Vital200S' are real VeSync device-type
        literals the cloud API reports verbatim -- they legitimately appear in
        technical user-facing prose and must NOT flag (they are NOT contractions).
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - Levoit Dual 200S Humidifier driver (Dual200S literal device type);
              Classic200S and Vital200S routing unchanged.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Real VeSync device-type literals must not flag, got: {findings}"
        )

    def test_does_not_catch_backticked_contraction(self):
        """
        A backticked contraction (`` `Sup6000S` ``) is suppressed as a code
        reference (defense in depth) -- must NOT flag.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - Internal device-type alias `Sup6000S` documented for contributors.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Backticked contraction must not flag, got: {findings}"
        )

    def test_does_not_catch_contraction_filename(self):
        """A '*.yaml' filename context suppresses a contraction match -- must NOT flag."""
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Added

            - Vendored fixture sourced from upstream Sup6000S.yaml.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Filename context must not flag, got: {findings}"
        )

    def test_does_not_catch_changelog_internal_subsection(self):
        """
        A contraction in the CHANGELOG ### Internal subsection is OUT of scope --
        implementation detail belongs there; must NOT flag.
        """
        src = textwrap.dedent("""\
            ## [Unreleased]

            ### Internal

            - Sup6000S router wiring refactor; no user-visible change.
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"### Internal subsection is out of scope, got: {findings}"
        )

    def test_does_not_catch_changelog_preamble(self):
        """
        A contraction in the top-of-file CHANGELOG preamble (before the first
        ``## [`` section) is OUT of scope -- must NOT flag.
        """
        src = textwrap.dedent("""\
            # Changelog

            Notes for maintainers: Sup6000S is the dev shorthand we avoid in prose.

            ## [Unreleased]
        """)
        findings = self._run(src, basename='CHANGELOG.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"CHANGELOG preamble is out of scope, got: {findings}"
        )

    def test_out_of_scope_dev_doc_path_not_scanned(self):
        """
        The shorthand 'Sup6000S' appearing in a dev-doc path (CLAUDE.md) is
        OUT of scope and must NOT flag -- internal shorthand is fine there.
        """
        src = "BP25 fix re-blessed; Sup6000S was the v2.6 leak example."
        findings = self._run_at_path(src, REPO_ROOT / 'CLAUDE.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Dev-doc CLAUDE.md is out of scope and must not flag, got: {findings}"
        )

    def test_out_of_scope_roadmap_not_scanned(self):
        """ROADMAP.md is dev-facing -- out of scope, must NOT flag."""
        src = "Future: OM450S regional variants under evaluation."
        findings = self._run_at_path(src, REPO_ROOT / 'ROADMAP.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"ROADMAP.md is out of scope and must not flag, got: {findings}"
        )

    def test_out_of_scope_stray_readme_not_scanned(self):
        """
        A readme.md outside Drivers/Levoit/ must NOT be scanned. Uses a
        contraction (Sup6000S) so the parent-dir scope gate is genuinely
        exercised: the same content under Drivers/Levoit/readme.md WOULD flag.
        """
        src = "Sup6000S example."
        findings = self._run_at_path(src, REPO_ROOT / 'readme.md')
        assert not any(f['rule_id'] == 'RULE41_device_shorthand_leak' for f in findings), (
            f"Stray top-level readme.md is out of scope, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE42 — Malformed capability name (embedded space)
# ---------------------------------------------------------------------------

class TestRule42MalformedCapability:
    """
    RULE42: a `capability "..."` declaration MUST NOT contain a space in the
    capability name. Hubitat capability identifiers are single CamelCase tokens
    (e.g. "SwitchLevel"); an embedded space (e.g. "Switch Level") is silently
    ignored by the platform, so the capability fails to register with no error.
    """

    from lint_rules.malformed_capability import check_rule42_malformed_capability as _rule

    # MUST-CATCH: the reported typo — "Switch Level" (two words).
    BAD_SWITCH_LEVEL = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Core200S Air Purifier Light") {
                capability "Switch"
                capability "Switch Level"
            }
        }
    """)

    # MUST-CATCH: a different multi-word capability typo, to prove the rule is
    # class-wide (any embedded space), not pinned to the one reported instance.
    BAD_FAN_CONTROL = textwrap.dedent("""\
        metadata {
            definition(name: "Some Fan") {
                capability "Fan Control"
            }
        }
    """)

    # MUST-CATCH: single-quoted form — Groovy accepts both quote styles, so the
    # rule must catch `capability 'Switch Level'` exactly as the double-quoted form.
    BAD_SINGLE_QUOTE = textwrap.dedent("""\
        metadata {
            definition(name: "Some Driver") {
                capability 'Switch Level'
            }
        }
    """)

    # MUST-NOT-CATCH: the canonical one-word form.
    GOOD_SWITCH_LEVEL = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Core 200S Air Purifier") {
                capability "Switch"
                capability "SwitchLevel"
                capability "FanControl"
            }
        }
    """)

    # MUST-NOT-CATCH: single-quoted one-word capability (valid Groovy, no space).
    GOOD_SINGLE_QUOTE = textwrap.dedent("""\
        metadata {
            definition(name: "Some Driver") {
                capability 'SwitchLevel'
            }
        }
    """)

    # MUST-NOT-CATCH: a normal string literal with a space that is NOT a
    # capability declaration (proves the rule is anchored to `capability`).
    GOOD_OTHER_STRING = textwrap.dedent("""\
        metadata {
            definition(name: "Levoit Pedestal Fan", description: "fan speed 1-12") {
                capability "SwitchLevel"
                command "setMode", [[name:"Mode*", type:"ENUM"]]
            }
        }
    """)

    def test_switch_level_typo_fails(self):
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.BAD_SWITCH_LEVEL)
        assert any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f'Expected RULE42 for `capability "Switch Level"`, got: {findings}'
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE42_malformed_capability'), (
            f"RULE42 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_fan_control_typo_fails(self):
        """Class-wide: any embedded-space capability name flags, not just the reported one."""
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.BAD_FAN_CONTROL)
        assert any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f'Expected RULE42 for `capability "Fan Control"`, got: {findings}'
        )

    def test_single_quoted_typo_fails(self):
        """Both quote styles flag: `capability 'Switch Level'` must flag like the double-quoted form."""
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.BAD_SINGLE_QUOTE)
        assert any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f"Expected RULE42 for `capability 'Switch Level'` (single-quote), got: {findings}"
        )

    def test_canonical_one_word_passes(self):
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.GOOD_SWITCH_LEVEL)
        assert not any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f"Canonical one-word capability names must not flag RULE42, got: {findings}"
        )

    def test_single_quoted_one_word_passes(self):
        """Single-quoted one-word capability must NOT flag (valid Groovy, no space)."""
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.GOOD_SINGLE_QUOTE)
        assert not any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f"Single-quoted one-word capability must not flag RULE42, got: {findings}"
        )

    def test_non_capability_string_with_space_passes(self):
        """A space in a non-capability string literal must NOT flag (anchored to `capability`)."""
        from lint_rules.malformed_capability import check_rule42_malformed_capability
        findings = run_rule(check_rule42_malformed_capability, self.GOOD_OTHER_STRING)
        assert not any(f['rule_id'] == 'RULE42_malformed_capability' for f in findings), (
            f"Non-capability string with a space must not flag RULE42, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE43 — recordError ctx-map key style (site: -> method:)
# ---------------------------------------------------------------------------

from lint_rules.recordError_key_style import check_rule43_recordError_key_style


class TestRule43RecordErrorKeyStyle:
    """
    RULE43: recordError ctx maps must use the canonical 'method:' key, never 'site:'.

    Non-vacuity contracts:
      - must-catch tests FAIL if the rule predicate is disabled or narrowed
        (the rule returns [] and the `any(...)` assertion fails).
      - must-not-catch tests FAIL if the rule over-fires on canonical 'method:'
        content or on a bare 'site:' outside a recordError call.

    Both-ways proof: orchestrator-owned.
    """

    @staticmethod
    def _run(src: str) -> list:
        """Invoke RULE43 against src as a .groovy file via the shared run_rule helper."""
        return run_rule(check_rule43_recordError_key_style, src, fname="TestDriver.groovy")

    # -----------------------------------------------------------------------
    # Must-catch
    # -----------------------------------------------------------------------

    def test_catches_site_key(self):
        """A recordError call with a [site:...] ctx map must flag RULE43."""
        src = textwrap.dedent("""\
            def setMode(mode) {
                recordError("Mode write failed", [site:"setMode"])
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Expected RULE43 for [site:...] recordError ctx, got: {findings}"
        )

    def test_catches_site_key_with_other_keys_preserved(self):
        """
        The 'site:' key flags even when other keys (value:) are present —
        the rename target is the 'site' key only, not the whole map.
        """
        src = textwrap.dedent("""\
            def setMode(mode) {
                recordError("Mode write failed", [site:"setMode", value:requestedMode])
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Expected RULE43 for [site:..., value:...] recordError ctx, got: {findings}"
        )

    def test_catches_site_key_with_trailing_dni_arg(self):
        """A 3-arg recordError(msg, [site:...], dni) still flags on the site key."""
        src = textwrap.dedent("""\
            def updateDevices() {
                recordError("No status returned", [site:"updateDevices"], dni)
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Expected RULE43 for 3-arg recordError with [site:...] ctx, got: {findings}"
        )

    def test_catches_multiline_site_key(self):
        """
        A recordError call whose ctx map wraps onto a continuation line must
        flag — the parent app's auth-flow calls use this shape.

        Non-vacuity: a single-line-only predicate returns [] here, FAILing this
        test.  Guards the multi-line awareness of _record_error_spans.
        """
        src = textwrap.dedent("""\
            def getAuthorizationCode() {
                recordError("getAuthorizationCode: cross-region at Stage 1",
                            [site:"getAuthorizationCode"])
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Expected RULE43 for multi-line recordError with [site:...] ctx, got: {findings}"
        )

    def test_catches_multiline_site_key_with_paren_in_message(self):
        """
        A recordError call whose message contains parentheses AND whose ctx map
        wraps onto a continuation line must still flag — paren-balancing must not
        terminate the span early on a paren inside the message string.
        """
        src = textwrap.dedent("""\
            def exchangeAuthCode() {
                recordError("exchangeAuthCode: inner failure (code=${innerCode})",
                            [site:"exchangeAuthCode"])
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Expected RULE43 for multi-line recordError with paren-in-message, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch
    # -----------------------------------------------------------------------

    def test_method_key_passes(self):
        """The canonical 'method:' ctx key must NOT flag RULE43."""
        src = textwrap.dedent("""\
            def setMode(mode) {
                recordError("Mode write failed", [method:"setMode", value:requestedMode])
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Canonical [method:...] recordError ctx must not flag RULE43, got: {findings}"
        )

    def test_bare_site_outside_recordError_passes(self):
        """
        A bare 'site:' map key NOT inside a recordError call must NOT flag —
        the rule requires the recordError( co-occurrence.
        """
        src = textwrap.dedent("""\
            def buildPayload() {
                def cfg = [site:"home", region:"us"]
                return cfg
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE43_recordError_key_style' for f in findings), (
            f"Bare [site:...] outside recordError must not flag RULE43, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE46 — NO-ON setter write-failure feedback (Bug Pattern #29)
# ---------------------------------------------------------------------------

from lint_rules.bp29_noon_write_feedback import check_rule46_noon_write_feedback


class TestRule46NoOnWriteFeedback:
    """
    RULE46: a NO-ON setter that issues a bypassV2 write + ``if (httpOk(resp))``
    check must route its failure branch through ``reportWriteFailure`` — else a
    genuine cloud failure (and the expected device-off rejection) is silently
    swallowed with no user feedback (Bug Pattern #29 class-completion).

    Non-vacuity contracts:
      - must-catch tests FAIL if the predicate is disabled/narrowed (rule returns
        [] and the ``any(...)`` assertion fails). The first must-catch is the
        verbatim pre-fix LevoitVital200S.setLightDetection shape — proving the rule
        would have caught the shipped bug.
      - must-not-catch tests FAIL if the rule over-fires on a fixed NO-ON setter,
        a SHOULD-ON setter, a pure-delegation NO-ON setter, or a power path.

    Both-ways proof: orchestrator-owned.
    """

    @staticmethod
    def _run(src: str) -> list:
        return run_rule(check_rule46_noon_write_feedback, src, fname="TestDriver.groovy")

    # -----------------------------------------------------------------------
    # Must-catch
    # -----------------------------------------------------------------------

    def test_catches_setlightdetection_prefix_shape(self):
        """
        The exact pre-fix LevoitVital200S.setLightDetection shape: NO-ON marker,
        hubBypass write, bare ``if (httpOk(resp))`` with NO else. MUST flag.
        """
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            def setLightDetection(onOff) {
                if (!requireNonEmptyEnum(onOff, "setLightDetection")) return
                String canon = canonOnOff((onOff as String).trim().toLowerCase())
                if (device.currentValue("lightDetection") == canon) return
                def resp = hubBypass("setLightDetection", [lightDetectionSwitch: (canon == "on") ? 1 : 0], "setLightDetection(${canon})")
                if (httpOk(resp)) device.sendEvent(name:"lightDetection", value: canon)
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Expected RULE46 for NO-ON setter with bare if(httpOk)-no-else, got: {findings}"
        )

    def test_catches_block_form_no_else(self):
        """
        Block-form ``if (httpOk(resp)) { ... }`` with NO else, NO-ON marker. MUST flag.
        """
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            def setDisplay(onOff) {
                String canon = canonOnOff((onOff as String).trim().toLowerCase())
                def resp = hubBypass("setDisplay", [screenSwitch: canon == "on" ? 1 : 0], "setDisplay")
                if (httpOk(resp)) {
                    device.sendEvent(name:"display", value: canon)
                    logInfo "Display: ${canon}"
                }
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Expected RULE46 for block-form NO-ON setter with no else, got: {findings}"
        )

    def test_catches_dash_variant_marker(self):
        """The ``// BP24: NO-ON -`` (ASCII hyphen) marker variant also keys the rule."""
        src = textwrap.dedent("""\
            // BP24: NO-ON - maintenance action; powering on is not implied.
            def resetFilter() {
                def resp = hubBypass("resetFilter", [:], "resetFilter")
                if (httpOk(resp)) logDebug "Filter reset requested"
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Expected RULE46 for dash-variant NO-ON marker, got: {findings}"
        )

    def test_catches_void_method_form(self):
        """D2: a NO-ON setter declared `void setX(y){` (typed return, not `def`) with a bare
        `if (httpOk(other))` (non-`resp` variable) and no else MUST flag — the prior regex
        only matched `def` + a hardcoded `resp`, so the void/typed form escaped."""
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            void setChildLock(onOff) {
                String canon = canonOnOff((onOff as String).trim().toLowerCase())
                def r = hubBypass("setChildLock", [childLockSwitch: canon == "on" ? 1 : 0], "setChildLock")
                if (httpOk(r)) device.sendEvent(name:"childLock", value: canon)
            }
        """)
        findings = self._run(src)
        assert any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Expected RULE46 for void-method NO-ON setter with no else, got: {findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch
    # -----------------------------------------------------------------------

    def test_fixed_noon_setter_passes(self):
        """A NO-ON setter WITH a reportWriteFailure else branch must NOT flag (the fix)."""
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            def setLightDetection(onOff) {
                String canon = canonOnOff((onOff as String).trim().toLowerCase())
                if (device.currentValue("lightDetection") == canon) return
                def resp = hubBypass("setLightDetection", [lightDetectionSwitch: (canon == "on") ? 1 : 0], "setLightDetection(${canon})")
                if (httpOk(resp)) {
                    device.sendEvent(name:"lightDetection", value: canon)
                } else {
                    reportWriteFailure("Light detection write failed", resp, [method:"setLightDetection"])
                }
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Fixed NO-ON setter (reportWriteFailure else) must not flag RULE46, got: {findings}"
        )

    def test_should_on_setter_passes(self):
        """
        A SHOULD-ON setter using reportWriteError (NOT reportWriteFailure) must NOT
        flag — it carries the ``// BP24: SHOULD-ON`` marker, not NO-ON, so it is out
        of scope by construction even without reportWriteFailure.
        """
        src = textwrap.dedent("""\
            // BP24: SHOULD-ON — mist-level command; calls ensureSwitchOn() (SwitchLevel convention).
            def setMistLevel(level) {
                Integer clamped = Math.max(1, Math.min(9, parseLevelOrNull(level) ?: 1))
                ensureSwitchOn()
                def resp = hubBypass("setVirtualLevel", [id: 0, level: clamped, type: "mist"], "setVirtualLevel(${clamped})")
                if (httpOk(resp)) {
                    device.sendEvent(name:"mistLevel", value: clamped)
                } else {
                    reportWriteError("Mist level write failed: ${clamped}", [method:"setVirtualLevel"])
                }
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"SHOULD-ON setter must not flag RULE46, got: {findings}"
        )

    def test_pure_delegation_noon_setter_passes(self):
        """
        A NO-ON setter that delegates to a shared doSet* helper (no own hubBypass /
        no own if(httpOk)) must NOT flag — the helper carries the reportWriteFailure
        branch.
        """
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            def setDisplay(onOff) { doSetDisplayStateSwitch(onOff) }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Pure-delegation NO-ON setter must not flag RULE46, got: {findings}"
        )

    def test_power_path_no_marker_passes(self):
        """
        A power path (on()) with hubBypass + if(httpOk) but NO ``// BP24: NO-ON``
        marker must NOT flag — power is SHOULD-ON and out of scope.
        """
        src = textwrap.dedent("""\
            def on() {
                def resp = hubBypass("setSwitch", [powerSwitch: 1, switchIdx: 0], "setSwitch(power=1)")
                if (httpOk(resp)) {
                    device.sendEvent(name:"switch", value:"on")
                } else {
                    logError "Power on failed"; recordError("Power on failed", [method:"setSwitch"])
                }
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"Power path with no NO-ON marker must not flag RULE46, got: {findings}"
        )

    def test_marker_for_earlier_method_does_not_leak(self):
        """
        A ``// BP24: NO-ON`` marker documenting an EARLIER method must not leak onto
        a later method separated by intervening code (the upward scan stops at the
        first non-blank, non-comment line).
        """
        src = textwrap.dedent("""\
            // BP24: NO-ON — configures a device preference; powering on is not implied.
            def setChildLock(onOff) {
                def resp = hubBypass("setChildLock", [childLockSwitch: 1], "setChildLock")
                if (httpOk(resp)) { device.sendEvent(name:"childLock", value:"on") }
                else { reportWriteFailure("Child lock write failed", resp, [method:"setChildLock"]) }
            }

            def someUnrelatedHelper() {
                def resp = hubBypass("doThing", [:], "doThing")
                if (httpOk(resp)) logDebug "ok"
            }
        """)
        findings = self._run(src)
        # setChildLock is fixed (has else); someUnrelatedHelper has no NO-ON marker
        # above it (the def setChildLock line is the first non-comment line above it),
        # so neither should flag.
        assert not any(f['rule_id'] == 'RULE46_noon_write_feedback' for f in findings), (
            f"NO-ON marker must not leak onto a later unrelated method, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE47 — capability coherence (declared capability must have required cmd/attr)
# ---------------------------------------------------------------------------

from lint_rules.capability_coherence import check_rule47_capability_coherence


class TestRule47CapabilityCoherence:
    """
    RULE47: a declared `capability "X"` must have its required command(s) present
    and its required attribute(s) emitted in the driver's EFFECTIVE source (driver
    body + every #include'd library).

    Non-vacuity contracts:
      - must-catch tests FAIL if the rule predicate is disabled or narrowed (the
        rule returns [] and the `any(...)` assertion fails).
      - must-not-catch tests FAIL if the rule over-fires on a coherent driver, on a
        lib-provided command/attribute (proves include resolution), or on a call
        site mistaken for a definition.

    Both-ways proof: orchestrator-owned.
    """

    @staticmethod
    def _run(src: str) -> list:
        """Invoke RULE47 against src as a .groovy driver file via the shared run_rule helper."""
        return run_rule(check_rule47_capability_coherence, src, fname="TestDriver.groovy")

    # -----------------------------------------------------------------------
    # Must-catch
    # -----------------------------------------------------------------------

    def test_catches_airquality_declared_but_only_airqualityindex_emitted(self):
        """
        The EverestAir-pre-fix shape: capability "AirQuality" declared, but only a
        custom airQualityIndex is emitted -- the standard airQuality attribute is
        never emitted. Must WARN (dead-capability).
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test AQ", namespace: "test", author: "t") {
                    capability "AirQuality"
                    capability "Sensor"
                }
            }
            def applyStatus(status) {
                def r = status.result
                if (r.AQLevel != null) device.sendEvent(name:"airQualityIndex", value: r.AQLevel as Integer)
            }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert rule_findings, f"Expected RULE47 for declared-but-unemitted airQuality, got: {findings}"
        assert any('airQuality' in f['title'] and 'AirQuality' in f['title'] for f in rule_findings), (
            f"RULE47 must name the airQuality attribute, got: {rule_findings}"
        )
        assert all(f['severity'] == 'WARN' for f in rule_findings), (
            f"missing-attribute RULE47 finding must be WARN (gates under --strict), got: {rule_findings}"
        )

    def test_catches_fancontrol_without_supportedfanspeeds(self):
        """
        A FanControl driver that emits speed but never emits supportedFanSpeeds must
        WARN -- the missing-supportedFanSpeeds class.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Fan", namespace: "test", author: "t") {
                    capability "FanControl"
                    command "setSpeed", [[name:"Speed*", type:"ENUM", constraints:["low","high"]]]
                }
            }
            def applyStatus(status) {
                device.sendEvent(name:"speed", value:"low")
            }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert rule_findings, f"Expected RULE47 for FanControl missing supportedFanSpeeds, got: {findings}"
        assert any('supportedFanSpeeds' in f['title'] for f in rule_findings), (
            f"RULE47 must name the supportedFanSpeeds attribute, got: {rule_findings}"
        )
        assert all(f['severity'] == 'WARN' for f in rule_findings if 'supportedFanSpeeds' in f['title']), (
            f"missing supportedFanSpeeds must be WARN, got: {rule_findings}"
        )

    def test_catches_fancontrol_without_cyclespeed(self):
        """
        FanControl requires BOTH setSpeed AND cycleSpeed (Hubitat capability contract).
        A driver providing setSpeed (+ speed + supportedFanSpeeds) but lacking cycleSpeed
        must FAIL on the missing command -- the EverestAir/Sprout-pre-fix shape, where a
        dashboard/Rule-Machine cycleSpeed call throws MissingMethodException.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Fan No Cycle", namespace: "test", author: "t") {
                    capability "FanControl"
                    command "setSpeed", [[name:"Speed*", type:"ENUM", constraints:["low","high"]]]
                }
            }
            def initialize() { device.sendEvent(name:"supportedFanSpeeds", value:'["low","high"]') }
            def applyStatus(status) { device.sendEvent(name:"speed", value:"low") }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        cmd_findings = [f for f in rule_findings if 'cycleSpeed' in f['title']]
        assert cmd_findings, f"Expected RULE47 FAIL for FanControl missing cycleSpeed, got: {rule_findings}"
        assert all(f['severity'] == 'FAIL' for f in cmd_findings), (
            f"missing cycleSpeed command must be FAIL (hard contract break), got: {cmd_findings}"
        )

    def test_catches_missing_required_command_as_fail(self):
        """
        A driver declaring SwitchLevel without a setLevel command (and no def setLevel,
        no lib providing it) must FAIL -- a hard command-contract break.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test SL", namespace: "test", author: "t") {
                    capability "SwitchLevel"
                }
            }
            def applyStatus(status) {
                device.sendEvent(name:"level", value: 50)
            }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert rule_findings, f"Expected RULE47 for SwitchLevel missing setLevel command, got: {findings}"
        cmd_findings = [f for f in rule_findings if 'setLevel' in f['title']]
        assert cmd_findings, f"RULE47 must name the missing setLevel command, got: {rule_findings}"
        assert all(f['severity'] == 'FAIL' for f in cmd_findings), (
            f"missing-command RULE47 finding must be FAIL (hard contract break), got: {cmd_findings}"
        )

    # -----------------------------------------------------------------------
    # Must-not-catch
    # -----------------------------------------------------------------------

    def test_lib_provided_commands_pass_via_include_resolution(self):
        """
        A driver declaring Switch + Refresh whose on()/off()/refresh() AND the emitted
        `switch` attribute are provided by an #include'd library (real LevoitFanLib) must
        NOT flag -- proves the rule resolves #include directives and scans lib source. The
        driver body itself has no def on/off/refresh and no switch emit.

        FS DEPENDENCY: this fixture reads the real Drivers/Levoit/LevoitFanLib.groovy from
        disk at test time (via the rule's included_lib_texts resolution against the fake
        path's parent dir). If that lib file moves or stops providing on/off/refresh +
        switch, this test will break -- by design, since it exercises real include resolution.
        """
        src = textwrap.dedent("""\
            #include level99.LevoitFan
            metadata {
                definition (name: "Test Include", namespace: "test", author: "t") {
                    capability "Switch"
                    capability "Refresh"
                    capability "Actuator"
                }
            }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert not rule_findings, (
            f"Lib-provided on/off/refresh (via #include) must not flag RULE47 -- "
            f"include resolution failed, got: {rule_findings}"
        )

    def test_coherent_airquality_driver_passes(self):
        """
        A coherent AirQuality driver that emits the standard airQuality attribute (the
        Core600S / post-fix EverestAir shape) must NOT flag.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test AQ OK", namespace: "test", author: "t") {
                    capability "AirQuality"
                    capability "Sensor"
                }
            }
            def applyStatus(status) {
                def r = status.result
                if (r.AQLevel != null) {
                    device.sendEvent(name:"airQualityIndex", value: r.AQLevel as Integer)
                    device.sendEvent(name:"airQuality", value: r.AQLevel as Integer)
                }
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"Coherent AirQuality driver (emits airQuality) must not flag RULE47, got: {findings}"
        )

    def test_fancontrol_with_setspeed_and_cyclespeed_passes(self):
        """
        A coherent FanControl driver providing BOTH setSpeed and cycleSpeed and emitting
        speed + supportedFanSpeeds must NOT flag -- the post-fix EverestAir/Sprout shape
        (cycleSpeed provided as a driver-local `def`, setSpeed via `command`).
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Fan OK", namespace: "test", author: "t") {
                    capability "FanControl"
                    command "setSpeed", [[name:"Speed*", type:"ENUM", constraints:["low","high"]]]
                }
            }
            def initialize() { device.sendEvent(name:"supportedFanSpeeds", value:'["low","high"]') }
            def cycleSpeed() { setSpeed("low") }
            def applyStatus(status) { device.sendEvent(name:"speed", value:"low") }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"Coherent FanControl (setSpeed + cycleSpeed) must not flag RULE47, got: {findings}"
        )

    def test_handleEvent_emit_satisfies_attribute(self):
        """
        An attribute emitted via handleEvent("X", ...) (the Core lib idiom) satisfies
        the contract -- must NOT flag. Mirrors how the Core AQ trio emits.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test HE", namespace: "test", author: "t") {
                    capability "AirQuality"
                }
            }
            def applyStatus(status) {
                handleEvent("airQuality", 2)
            }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"handleEvent-emitted airQuality must satisfy the contract, got: {findings}"
        )

    def test_catches_switch_declared_but_switch_attr_never_emitted(self):
        """
        Switch contract: a driver declaring `capability "Switch"` with on()/off() defined
        but that never emits the `switch` attribute must WARN. The `switch` attribute is
        NOT platform-auto-emitted (paid-Flash ship-gate finding). Same dead-capability class.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Switch", namespace: "test", author: "t") {
                    capability "Switch"
                }
            }
            def on()  { hubBypass("setSwitch", [powerSwitch: 1], "on") }
            def off() { hubBypass("setSwitch", [powerSwitch: 0], "off") }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert any('switch' in f['title'] and f['severity'] == 'WARN' for f in rule_findings), (
            f"Switch declared but `switch` attr never emitted must WARN, got: {rule_findings}"
        )

    def test_switch_attr_emitted_satisfies_switch_contract(self):
        """
        A Switch driver with on()/off() AND a `switch` sendEvent must NOT flag — proves the
        new Switch-attr requirement doesn't false-positive on the normal (emitting) shape.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Switch OK", namespace: "test", author: "t") {
                    capability "Switch"
                }
            }
            def on()  { device.sendEvent(name:"switch", value:"on") }
            def off() { device.sendEvent(name:"switch", value:"off") }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"Switch driver that emits `switch` must not flag RULE47, got: {findings}"
        )

    def test_call_site_not_mistaken_for_command_definition(self):
        """
        A bare call to a command name elsewhere (e.g. `setLevel(50)` inside another
        method) must NOT satisfy the command requirement -- only a real definition or a
        `command "..."` declaration does. Here SwitchLevel is declared, setLevel is only
        CALLED, never defined -> must still FAIL on the missing command.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Call", namespace: "test", author: "t") {
                    capability "SwitchLevel"
                }
            }
            def someOther() {
                setLevel(50)
                return setLevel(60)
            }
            def applyStatus(status) {
                device.sendEvent(name:"level", value: 50)
            }
        """)
        findings = self._run(src)
        rule_findings = [f for f in findings if f['rule_id'] == 'RULE47_capability_coherence']
        assert any('setLevel' in f['title'] and f['severity'] == 'FAIL' for f in rule_findings), (
            f"A bare setLevel() call must NOT satisfy the command contract; expected FAIL, got: {rule_findings}"
        )

    def test_void_method_definition_satisfies_command(self):
        """
        A `void` (not `def`) method definition satisfies the command contract -- the
        Notification Tile shape (`void deviceNotification(...)`, `void push()`,
        `void configure()`). Must NOT flag.
        """
        src = textwrap.dedent("""\
            metadata {
                definition (name: "Test Void", namespace: "test", author: "t") {
                    capability "Notification"
                    capability "Momentary"
                    capability "Configuration"
                }
            }
            void deviceNotification(notification) { logDebug "n" }
            void push() { configure() }
            void configure() { logDebug "c" }
        """)
        findings = self._run(src)
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"void-typed command definitions must satisfy the contract, got: {findings}"
        )

    def test_library_file_skipped(self):
        """A library file (library() block, no definition()) must be skipped entirely."""
        src = textwrap.dedent("""\
            library(name: "TestLib", namespace: "level99", author: "t", description: "d")
            def on() { logDebug "on" }
        """)
        findings = run_rule(check_rule47_capability_coherence, src, fname="TestLib.groovy")
        assert not any(f['rule_id'] == 'RULE47_capability_coherence' for f in findings), (
            f"Library files must be skipped by RULE47, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE51 — result-Map guard (result.code crash class)
# ---------------------------------------------------------------------------

class TestRule51ResultMapGuard:
    """
    RULE51: a `<recv>.data.result` read in a child driver method must be guarded
    by a `<recv>.data instanceof Map` check in the same method. A non-JSON gateway
    error body (HTML/proxy page with a 2xx) leaves resp.data a String; the `?.`
    operator guards null but not wrong-type, so the read throws
    MissingPropertyException and aborts the command.
    """

    # MUST-CATCH: unguarded `.result?.code` read (the httpOk / sendModeRequest shape).
    BAD_UNGUARDED = textwrap.dedent("""\
        private boolean sendModeRequest(String v){
            def resp = hubBypass("setHumidityMode", [mode: v], "m")
            def innerCode = resp?.data?.result?.code
            return innerCode == 0
        }
    """)

    # MUST-CATCH: unguarded `.result` read inside a sendBypassRequest closure.
    BAD_UNGUARDED_CLOSURE = textwrap.dedent("""\
        def update(){
            parent.sendBypassRequest(device, [:]) { resp ->
                def status = resp.data.result
                if (status == null) logError "none"
            }
        }
    """)

    # MUST-CATCH: unguarded `.result?.id` timer read.
    BAD_UNGUARDED_TID = textwrap.dedent("""\
        def setTimer(Integer n){
            def resp = hubBypass("addTimerV2", [:], "t")
            if (httpOk(resp)) {
                def tid = resp?.data?.result?.id
                if (tid != null) state.timerId = tid
            }
        }
    """)

    # MUST-NOT-CATCH: same-line instanceof-Map guard (the canonical fix shape).
    GOOD_SAME_LINE = textwrap.dedent("""\
        private boolean sendModeRequest(String v){
            def resp = hubBypass("setHumidityMode", [mode: v], "m")
            boolean bodyIsMap = resp?.data instanceof Map
            def innerCode = bodyIsMap ? resp.data.result?.code : null
            return bodyIsMap && innerCode == 0
        }
    """)

    # MUST-NOT-CATCH: early-return instanceof-Map guard (the httpOk fix shape).
    GOOD_EARLY_RETURN = textwrap.dedent("""\
        private boolean httpOk(resp){
            if (!resp) return false
            if (!(resp.data instanceof Map)) return false
            def inner = resp.data.result?.code
            return inner == null || inner == 0
        }
    """)

    # MUST-NOT-CATCH: ternary site-guard (the tid fix shape).
    GOOD_TERNARY = textwrap.dedent("""\
        def setTimer(Integer n){
            def resp = hubBypass("addTimerV2", [:], "t")
            if (httpOk(resp)) {
                def tid = (resp?.data instanceof Map) ? resp.data.result?.id : null
                if (tid != null) state.timerId = tid
            }
        }
    """)

    # MUST-NOT-CATCH: `.data.result` appears only in a comment and a string literal.
    GOOD_COMMENT_STRING = textwrap.dedent("""\
        private boolean f(x){
            // a bare resp?.data?.result?.code would throw
            def s = "resp.data.result"
            return true
        }
    """)

    def test_unguarded_result_code_fails(self):
        findings = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED)
        assert any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Expected RULE51 for unguarded resp?.data?.result?.code, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE51_result_map_guard'), (
            f"RULE51 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_unguarded_closure_result_fails(self):
        findings = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED_CLOSURE)
        assert any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Expected RULE51 for unguarded resp.data.result in closure, got: {findings}"
        )

    def test_unguarded_tid_fails(self):
        findings = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED_TID)
        assert any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Expected RULE51 for unguarded resp?.data?.result?.id, got: {findings}"
        )

    def test_same_line_guard_passes(self):
        findings = run_rule(check_rule51_result_map_guard, self.GOOD_SAME_LINE)
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Same-line instanceof-Map guard must not flag RULE51, got: {findings}"
        )

    def test_early_return_guard_passes(self):
        findings = run_rule(check_rule51_result_map_guard, self.GOOD_EARLY_RETURN)
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Early-return instanceof-Map guard must not flag RULE51, got: {findings}"
        )

    def test_ternary_site_guard_passes(self):
        findings = run_rule(check_rule51_result_map_guard, self.GOOD_TERNARY)
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Ternary site-guard must not flag RULE51, got: {findings}"
        )

    def test_comment_and_string_not_flagged(self):
        findings = run_rule(check_rule51_result_map_guard, self.GOOD_COMMENT_STRING)
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f".data.result in a comment/string literal must not flag RULE51, got: {findings}"
        )

    def test_parent_files_excluded(self):
        """The parent app-driver + virtual parent are a separate cluster — excluded by name."""
        findings = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED, fname="VeSyncIntegration.groovy")
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"VeSyncIntegration.groovy must be excluded from RULE51, got: {findings}"
        )
        findings2 = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED, fname="VeSyncIntegrationVirtual.groovy")
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings2), (
            f"VeSyncIntegrationVirtual.groovy must be excluded from RULE51, got: {findings2}"
        )

    def test_exemption_suppresses_finding(self):
        path = make_fake_path("TestDriver.groovy")
        file_rel = str(path.relative_to(REPO_ROOT)).replace('\\', '/')
        config = {
            'result_map_guard_exemptions': [
                {'file': file_rel, 'method': 'sendModeRequest', 'rationale': 'test exemption'}
            ]
        }
        findings = run_rule(check_rule51_result_map_guard, self.BAD_UNGUARDED, config=config)
        assert not any(f['rule_id'] == 'RULE51_result_map_guard' for f in findings), (
            f"Exempted method must not flag RULE51, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE52 — private scheduled handler (unreachable runIn target)
# ---------------------------------------------------------------------------

class TestRule52PrivateScheduledHandler:
    """
    RULE52: a `private` method used as a string-literal runIn/runInMillis/schedule
    handler in the same file will never fire — Hubitat's scheduler invokes handlers
    by name via the Groovy MOP, which cannot reach a `private` (INVOKESPECIAL) method.
    """

    # MUST-CATCH: private method scheduled via runIn (the getDevices BP17 self-heal shape).
    BAD_PRIVATE_RUNIN = textwrap.dedent("""\
        private Boolean getDevices() {
            return doFetch()
        }
        def ensurePollHealth() {
            runIn(2, "getDevices")
        }
    """)

    # MUST-CATCH: private method scheduled via schedule() (cron poll shape).
    BAD_PRIVATE_SCHEDULE = textwrap.dedent("""\
        private setupPoll() {
            schedule(cron, "runPoll")
        }
        private void runPoll() {
            updateDevices()
        }
    """)

    # MUST-CATCH: private method scheduled via runInMillis.
    BAD_PRIVATE_RUNINMILLIS = textwrap.dedent("""\
        private void deferredApply() {
            applyIt()
        }
        def kick() {
            runInMillis(500, "deferredApply")
        }
    """)

    # MUST-NOT-CATCH: non-private scheduled handler (the correct convention).
    GOOD_NONPRIVATE = textwrap.dedent("""\
        Boolean getDevices() {
            return doFetch()
        }
        def ensurePollHealth() {
            runIn(2, "getDevices")
        }
    """)

    # MUST-NOT-CATCH: a private method that is never scheduled.
    GOOD_PRIVATE_NEVER_SCHEDULED = textwrap.dedent("""\
        private String helper(x) {
            return x.toString()
        }
        def update(status) {
            def s = helper(status)
        }
    """)

    # MUST-NOT-CATCH: name appears only in unschedule() (does not invoke).
    GOOD_UNSCHEDULE_ONLY = textwrap.dedent("""\
        private void getDevices() {
            doFetch()
        }
        def teardown() {
            unschedule("getDevices")
        }
    """)

    # MUST-NOT-CATCH: private FIELD initialized with a method call (not a method decl).
    GOOD_PRIVATE_FIELD = textwrap.dedent("""\
        private Integer refreshInterval = computeDefault()
        def kick() {
            runIn(2, "refreshInterval")
        }
    """)

    def test_private_runin_handler_fails(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.BAD_PRIVATE_RUNIN, "VeSyncIntegration.groovy")
        assert any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"Expected RULE52 for private runIn handler, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE52_private_scheduled_handler'), (
            f"RULE52 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_private_schedule_handler_fails(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.BAD_PRIVATE_SCHEDULE, "VeSyncIntegration.groovy")
        assert any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"Expected RULE52 for private schedule() handler, got: {findings}"
        )

    def test_private_runinmillis_handler_fails(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.BAD_PRIVATE_RUNINMILLIS, "LevoitVital200S.groovy")
        assert any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"Expected RULE52 for private runInMillis handler, got: {findings}"
        )

    def test_nonprivate_handler_passes(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.GOOD_NONPRIVATE, "VeSyncIntegration.groovy")
        assert not any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"Non-private scheduled handler must not flag RULE52, got: {findings}"
        )

    def test_private_never_scheduled_passes(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.GOOD_PRIVATE_NEVER_SCHEDULED, "VeSyncIntegration.groovy")
        assert not any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"A private method that is never scheduled must not flag RULE52, got: {findings}"
        )

    def test_unschedule_only_passes(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.GOOD_UNSCHEDULE_ONLY, "VeSyncIntegration.groovy")
        assert not any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"A name used only in unschedule() must not flag RULE52, got: {findings}"
        )

    def test_private_field_not_flagged(self):
        findings = run_rule(check_rule52_private_scheduled_handler,
                            self.GOOD_PRIVATE_FIELD, "VeSyncIntegration.groovy")
        assert not any(f['rule_id'] == 'RULE52_private_scheduled_handler' for f in findings), (
            f"A private FIELD (not a method decl) must not flag RULE52, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE53 — power-write reporter (on/off bypass BP22 dedup)
# ---------------------------------------------------------------------------

class TestRule53PowerWriteReporter:
    """
    RULE53: a power-write failure in on()/off() must route through reportWriteError
    (or reportWriteFailure), not a raw logError + recordError — otherwise it bypasses
    the BP22 child-side network-outage dedup and spams an ERROR + a diagnostics record
    per device per retry during an outage.
    """

    # MUST-CATCH: on() with a raw recordError in the write-fail branch.
    BAD_ON_RAW = textwrap.dedent("""\
        def on(){
            def resp = hubBypass("setSwitch", [powerSwitch: 1], "on")
            if (httpOk(resp)) { device.sendEvent(name:"switch", value:"on") }
            else { clearPowerOnWindow(); logError "Power on failed"; recordError("Power on failed", [method:"setSwitch"]) }
        }
    """)

    # MUST-CATCH: off() with a raw recordError in the write-fail branch.
    BAD_OFF_RAW = textwrap.dedent("""\
        def off(){
            def resp = hubBypass("setSwitch", [powerSwitch: 0], "off")
            if (httpOk(resp)) { device.sendEvent(name:"switch", value:"off") }
            else { logError "Power off failed"; recordError("Power off failed", [method:"setSwitch"]) }
        }
    """)

    # MUST-NOT-CATCH: on() routed through reportWriteError (the fix).
    GOOD_ON_REPORTWRITEERROR = textwrap.dedent("""\
        def on(){
            def resp = hubBypass("setSwitch", [powerSwitch: 1], "on")
            if (httpOk(resp)) { device.sendEvent(name:"switch", value:"on") }
            else { clearPowerOnWindow(); reportWriteError("Power on failed", [method:"setSwitch"]) }
        }
    """)

    # MUST-NOT-CATCH: off() routed through reportWriteFailure (resp-in-scope variant).
    GOOD_OFF_REPORTWRITEFAILURE = textwrap.dedent("""\
        def off(){
            def resp = hubBypass("setSwitch", [powerSwitch: 0], "off")
            if (httpOk(resp)) { device.sendEvent(name:"switch", value:"off") }
            else reportWriteFailure("Power off failed", resp, [method:"setSwitch"])
        }
    """)

    # MUST-NOT-CATCH: a raw recordError in a NON-power method (setMode validation) is
    # out of this rule's scope — validation branches correctly use raw logError+recordError.
    GOOD_SETMODE_VALIDATION = textwrap.dedent("""\
        def setMode(mode){
            String m = (mode as String)?.toLowerCase()
            if (!(m in ["auto","sleep"])) { logError "Invalid mode: ${m}"; recordError("Invalid mode: ${m}", [method:"setMode"]); return }
            doSetMode(m)
        }
    """)

    # MUST-NOT-CATCH: update() read-failure "No status returned" is not a power write.
    GOOD_UPDATE_READ_FAIL = textwrap.dedent("""\
        def update(status){
            if (!status?.result) { logError "No status returned"; recordError("No status returned", [method:"update"]) }
        }
    """)

    def test_on_raw_recorderror_fails(self):
        findings = run_rule(check_rule53_power_write_reporter, self.BAD_ON_RAW, "LevoitEverestAir.groovy")
        assert any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"Expected RULE53 for raw recordError in on(), got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE53_power_write_reporter'), (
            f"RULE53 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_off_raw_recorderror_fails(self):
        findings = run_rule(check_rule53_power_write_reporter, self.BAD_OFF_RAW, "LevoitFanLib.groovy")
        assert any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"Expected RULE53 for raw recordError in off(), got: {findings}"
        )

    def test_on_reportwriteerror_passes(self):
        findings = run_rule(check_rule53_power_write_reporter, self.GOOD_ON_REPORTWRITEERROR, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"on() using reportWriteError must not flag RULE53, got: {findings}"
        )

    def test_off_reportwritefailure_passes(self):
        findings = run_rule(check_rule53_power_write_reporter, self.GOOD_OFF_REPORTWRITEFAILURE, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"off() using reportWriteFailure must not flag RULE53, got: {findings}"
        )

    def test_setmode_validation_not_flagged(self):
        findings = run_rule(check_rule53_power_write_reporter, self.GOOD_SETMODE_VALIDATION, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"A raw recordError in a non-power method (setMode validation) must not flag RULE53, got: {findings}"
        )

    def test_update_read_fail_not_flagged(self):
        findings = run_rule(check_rule53_power_write_reporter, self.GOOD_UPDATE_READ_FAIL, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE53_power_write_reporter' for f in findings), (
            f"A raw recordError in update() read-failure must not flag RULE53, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE54 — switch/toggle sync (toggle inverts wrong after external change)
# ---------------------------------------------------------------------------

class TestRule54SwitchToggleSync:
    """
    RULE54: a driver whose toggle() prefers state.lastSwitchSet must emit the poll switch
    attribute via emitSwitchState() (which syncs the mirror), not a raw ternary sendEvent —
    else an external power change seen only by the poll leaves a stale mirror that makes
    toggle() invert the wrong way.
    """

    # MUST-CATCH: own toggle-mirror read + raw ternary poll switch-emit.
    BAD_OWN = textwrap.dedent("""\
        def toggle(){
            String current = state.lastSwitchSet ?: device.currentValue("switch")
            current == "on" ? off() : on()
        }
        def applyStatus(status){
            def powerOn = status.powerSwitch == 1
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
        }
    """)

    # MUST-CATCH via include-resolution: the toggle-mirror read lives in the real
    # LevoitHumidifierLib (#include level99.LevoitHumidifier), and this driver body still
    # raw-emits the ternary switch. Exercises the include-scope predicate against a real lib.
    BAD_VIA_INCLUDE = textwrap.dedent("""\
        #include level99.LevoitHumidifier
        def applyStatus(status){
            def powerOn = status.powerSwitch == 1
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
        }
    """)

    # MUST-NOT-CATCH: the fix — emitSwitchState() (emits + syncs the mirror).
    GOOD_HELPER = textwrap.dedent("""\
        def toggle(){
            String current = state.lastSwitchSet ?: device.currentValue("switch")
            current == "on" ? off() : on()
        }
        def applyStatus(status){
            def powerOn = status.powerSwitch == 1
            emitSwitchState(powerOn)
        }
    """)

    # MUST-NOT-CATCH: raw ternary emit but NO lastSwitchSet mirror in scope (Core200S/Generic
    # shape — toggle uses currentValue directly, so there is nothing to keep in sync).
    GOOD_NON_TOGGLE = textwrap.dedent("""\
        def toggle(){
            device.currentValue("switch") == "on" ? off() : on()
        }
        def applyStatus(status){
            def powerOn = status.powerSwitch == 1
            device.sendEvent(name:"switch", value: powerOn ? "on" : "off")
        }
    """)

    # MUST-NOT-CATCH: the write-path literal emit (value:"on") is not the ternary poll shape.
    GOOD_LITERAL_WRITE = textwrap.dedent("""\
        def on(){
            state.lastSwitchSet = "on"
            device.sendEvent(name:"switch", value:"on")
        }
        def toggle(){
            String current = state.lastSwitchSet ?: device.currentValue("switch")
            current == "on" ? off() : on()
        }
    """)

    def test_own_toggle_raw_emit_fails(self):
        findings = run_rule(check_rule54_switch_toggle_sync, self.BAD_OWN, "LevoitEverestAir.groovy")
        assert any(f['rule_id'] == 'RULE54_switch_toggle_sync' for f in findings), (
            f"Expected RULE54 for raw ternary emit in a lastSwitchSet-toggle driver, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE54_switch_toggle_sync'), (
            f"RULE54 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_include_resolved_toggle_raw_emit_fails(self):
        findings = run_rule(check_rule54_switch_toggle_sync, self.BAD_VIA_INCLUDE, "LevoitClassic200S.groovy")
        assert any(f['rule_id'] == 'RULE54_switch_toggle_sync' for f in findings), (
            f"Expected RULE54 when the toggle-mirror read is in an #include'd lib, got: {findings}"
        )

    def test_emitswitchstate_passes(self):
        findings = run_rule(check_rule54_switch_toggle_sync, self.GOOD_HELPER, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE54_switch_toggle_sync' for f in findings), (
            f"emitSwitchState() poll-emit must not flag RULE54, got: {findings}"
        )

    def test_non_toggle_raw_emit_passes(self):
        findings = run_rule(check_rule54_switch_toggle_sync, self.GOOD_NON_TOGGLE, "LevoitGeneric.groovy")
        assert not any(f['rule_id'] == 'RULE54_switch_toggle_sync' for f in findings), (
            f"A raw ternary emit with no lastSwitchSet mirror must not flag RULE54, got: {findings}"
        )

    def test_literal_write_emit_passes(self):
        findings = run_rule(check_rule54_switch_toggle_sync, self.GOOD_LITERAL_WRITE, "LevoitEverestAir.groovy")
        assert not any(f['rule_id'] == 'RULE54_switch_toggle_sync' for f in findings), (
            f"The write-path literal switch emit must not flag RULE54, got: {findings}"
        )


# ---------------------------------------------------------------------------
# RULE55 — bare bool-flag == 0|1 coercion (BP7 divergence companion to RULE45)
# ---------------------------------------------------------------------------

class TestRule55BareBoolFlagEq:
    """
    RULE55: a bare `<recv>.<boolFlag> == 0|1` on a VeSync boolean flag returns the wrong
    answer for the Boolean/String shapes (true==1 is false) — route it through asBool().
    Distinct from RULE45's throw-prone `(x as Integer) == 1` cast form.
    """

    def test_bare_powerswitch_eq_fails(self):
        findings = run_rule(check_rule55_bare_bool_flag_eq, 'def x = r.powerSwitch == 1\n', "LevoitGeneric.groovy")
        assert any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == 'RULE55_bare_bool_flag_eq'), (
            f"RULE55 must be FAIL to gate lint --strict; got: {findings}"
        )

    def test_bare_childlock_eq0_fails(self):
        findings = run_rule(check_rule55_bare_bool_flag_eq,
                            'device.sendEvent(name:"childLock", value: r.childLockSwitch == 0 ? "off":"on")\n')
        assert any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings

    def test_gstring_interpolated_coercion_fails(self):
        # The primary finding shape: the coercion lives inside a GString ${...} interpolation.
        findings = run_rule(check_rule55_bare_bool_flag_eq,
                            'parts << "Power: ${r.powerSwitch == 1 ? \'on\' : \'off\'}"\n', "LevoitGeneric.groovy")
        assert any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), (
            f"A bool coercion inside a GString ${{...}} interpolation must be flagged, got: {findings}"
        )

    def test_asbool_passes(self):
        findings = run_rule(check_rule55_bare_bool_flag_eq,
                            'device.sendEvent(name:"switch", value: asBool(r.powerSwitch) ? "on":"off")\n')
        assert not any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings

    def test_as_integer_cast_form_not_flagged(self):
        # RULE45's throw-form has `as Integer)` between the field and `==`, so RULE55 must not match.
        findings = run_rule(check_rule55_bare_bool_flag_eq, 'def x = (r.powerSwitch as Integer) == 1\n')
        assert not any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings

    def test_enum_field_not_flagged(self):
        # dryingState is a 0/1/2 ENUM, not a boolean flag — `== 1` is a legitimate enum test.
        findings = run_rule(check_rule55_bare_bool_flag_eq, 'if (r.dryingState == 1) s = "active"\n')
        assert not any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings

    def test_local_var_not_flagged(self):
        # A local variable (not a <recv>.<field> access) is out of scope — those are as-Integer locals.
        findings = run_rule(check_rule55_bare_bool_flag_eq, 'device.sendEvent(name:"mute", value: muteState == 1 ? "on":"off")\n')
        assert not any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings

    def test_flag_in_log_string_not_flagged(self):
        # A flag token inside a plain (non-interpolated) log-string literal is not code.
        findings = run_rule(check_rule55_bare_bool_flag_eq, 'logDebug "the powerSwitch == 1 branch ran"\n')
        assert not any(f['rule_id'] == 'RULE55_bare_bool_flag_eq' for f in findings), findings


class TestRule56TemperatureScaleEmit:
    """
    RULE56: temperature must be rendered in the hub's scale through the shared
    LevoitChildBaseLib helpers (emitTemperature() attribute emit / tempTileString() tile
    string, both via hubScaleTemp()). ANY hardcoded temperature-unit literal (°F/°C,
    glyph or \\u00B0 escape) in a driver's runtime code is the C5 hardcoded-scale bug
    class — flagged. Two shapes: the sendEvent-unit form AND the info-tile string form
    (`"Temp: ${x}°F"`, the shape that originally slipped past). The helpers' own
    definition file is exempt (it carries the sanctioned literals); the sanctioned helper
    calls carry no literal; a bare degree sign (vent angle) and a metadata doc-string are
    not temperature-scale decisions and must NOT flag; a commented-out emit must NOT flag.

    Both-ways proof: orchestrator-owned.
    """

    _RULE_ID = 'RULE56_temperature_scale_emit'

    # MUST-CATCH: the inline hardcoded-scale block (the C5 shape) — BOTH the °C and the °F
    # branch hardcode a temperature-unit literal, so the broadened per-literal rule flags
    # each (2 findings). Each line IS an independent hardcoded-unit site.
    BAD_INLINE_F = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            if (r.temperature != null) {
                double tempF = (r.temperature as Integer) / 10.0
                if (location?.temperatureScale == "C") {
                    double tempC = (tempF - 32) * 5.0 / 9.0
                    device.sendEvent(name:"temperature", value: Math.round(tempC * 10) / 10.0, unit:"°C")
                } else {
                    device.sendEvent(name:"temperature", value: Math.round(tempF * 10) / 10.0, unit:"°F")
                }
            }
        }
    """)

    # MUST-CATCH: the same bug expressed with a `\\u00B0F` escape unit literal — still a
    # hardcoded-Fahrenheit emit bypassing the helper.
    BAD_INLINE_ESCAPE = textwrap.dedent("""\
        def applyStatus(status) {
            device.sendEvent(name:"temperature", value: 68.3, unit:"\\u00B0F")
        }
    """)

    # MUST-CATCH (the newly-covered shape): the info-tile string form. No sendEvent at
    # all — a bare interpolated display string hardcoding °F. This is the form that
    # slipped past the original name:"temperature"-keyed rule and caused the C5 bug on
    # the Tower/Pedestal fan tiles.
    BAD_TILE_F = textwrap.dedent("""\
        def applyStatus(status) {
            def parts = []
            if (r.temperature != null && (r.temperature as Integer) > 0) {
                Float tf = (r.temperature as Integer) / 10.0f
                parts << "Temp: ${tf}°F"
            }
        }
    """)

    # MUST-CATCH: a hardcoded °F unit on ANY attribute is the same bug class (an attribute
    # carrying a temperature unit must follow the hub scale). The original rule exempted
    # non-`temperature` sendEvents; the broadened predicate correctly treats a hardcoded
    # temperature-scale unit literal as the defect regardless of the attribute name.
    BAD_HARDCODED_UNIT_ANY_ATTR = textwrap.dedent("""\
        def applyStatus(status) {
            device.sendEvent(name:"heatingSetpoint", value: 70, unit:"°F")
        }
    """)

    # MUST-NOT-CATCH: the sanctioned emitTemperature() call — no degree-unit literal here.
    GOOD_HELPER_CALL = textwrap.dedent("""\
        def applyStatus(status) {
            def r = status.result
            if (r.temperature != null) emitTemperature(r.temperature as Integer)
        }
    """)

    # MUST-NOT-CATCH: the sanctioned tempTileString() tile — the fixed shape. The unit
    # comes from hubScaleTemp() inside the helper, so the call site carries no literal.
    GOOD_TILE_HELPER = textwrap.dedent("""\
        def applyStatus(status) {
            def parts = []
            if (r.temperature != null && (r.temperature as Integer) > 0) {
                parts << "Temp: ${tempTileString(r.temperature as Integer)}"
            }
        }
    """)

    # MUST-NOT-CATCH: a bare degree sign with no F/C — a real EverestAir vent-angle tile.
    # Not a temperature scale, so it is out of the bug class by construction.
    GOOD_BARE_DEGREE = textwrap.dedent("""\
        def applyStatus(status) {
            def parts = []
            if (r.fanRotateAngle != null) parts << "Vent: ${r.fanRotateAngle as Integer}°"
        }
    """)

    # MUST-NOT-CATCH: a metadata doc-string mentioning a scale in prose is documentation,
    # not a runtime scale decision (defensive — no current driver metadata has one).
    GOOD_METADATA_DOCSTRING = textwrap.dedent("""\
        metadata {
            definition(name: "Foo", namespace: "level99", author: "x",
                description: "reports ambient temperature in °F (raw / 10)") {
                capability "TemperatureMeasurement"
            }
        }
    """)

    # MUST-NOT-CATCH: the helper's OWN definition (lives in LevoitChildBaseLib.groovy, the
    # one file allowed to carry the temperature-unit literals).
    GOOD_HELPER_DEFINITION = textwrap.dedent("""\
        void emitTemperature(rawTempTimesTen) {
            double tempF = (rawTempTimesTen as Integer) / 10.0
            if (location?.temperatureScale == "C") {
                double tempC = (tempF - 32) * 5.0 / 9.0
                device.sendEvent(name:"temperature", value: Math.round(tempC * 10) / 10.0, unit:"°C")
            } else {
                device.sendEvent(name:"temperature", value: Math.round(tempF * 10) / 10.0, unit:"°F")
            }
        }
    """)

    # MUST-NOT-CATCH: a commented-out inline emit (comment-stripped before matching).
    GOOD_COMMENTED_OUT = textwrap.dedent("""\
        def applyStatus(status) {
            // legacy: device.sendEvent(name:"temperature", value: 68.3, unit:"°F")
            emitTemperature(683)
        }
    """)

    def test_inline_fahrenheit_emit_fails(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.BAD_INLINE_F)
        assert any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"Expected RULE56 for inline hardcoded-scale temperature emit, got: {findings}"
        )
        assert any(f.get('severity') == 'FAIL' for f in findings
                   if f.get('rule_id') == self._RULE_ID), (
            f"RULE56 finding must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )
        # Both the °C and °F branch lines hardcode a unit literal — the broadened
        # per-literal rule flags each.
        assert sum(1 for f in findings if f['rule_id'] == self._RULE_ID) == 2, (
            f"Expected 2 RULE56 findings (°C + °F branch lines), got: {findings}"
        )

    def test_inline_escape_unit_emit_fails(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.BAD_INLINE_ESCAPE)
        assert any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"Expected RULE56 for inline °F emit using a \\u00B0 escape unit, got: {findings}"
        )

    def test_tile_string_hardcoded_fahrenheit_fails(self):
        # The newly-covered shape: an info-tile string hardcoding °F (no sendEvent).
        findings = run_rule(check_rule56_temperature_scale_emit, self.BAD_TILE_F)
        assert any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"Expected RULE56 for a hardcoded-°F info-tile string, got: {findings}"
        )
        assert sum(1 for f in findings if f['rule_id'] == self._RULE_ID) == 1, (
            f"Expected exactly one RULE56 finding for the single tile-string line, got: {findings}"
        )

    def test_hardcoded_unit_any_attribute_fails(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.BAD_HARDCODED_UNIT_ANY_ATTR)
        assert any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"A hardcoded temperature-scale unit literal must flag regardless of attribute, got: {findings}"
        )

    def test_helper_call_passes(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_HELPER_CALL)
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"emitTemperature() call must not flag RULE56, got: {findings}"
        )

    def test_tile_helper_call_passes(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_TILE_HELPER)
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"tempTileString() tile (no literal) must not flag RULE56, got: {findings}"
        )

    def test_bare_degree_vent_angle_passes(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_BARE_DEGREE)
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"A bare degree sign (vent angle, no F/C) must not flag RULE56, got: {findings}"
        )

    def test_metadata_docstring_passes(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_METADATA_DOCSTRING)
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"A metadata doc-string mentioning a scale in prose must not flag RULE56, got: {findings}"
        )

    def test_helper_definition_file_exempt(self):
        findings = run_rule(
            check_rule56_temperature_scale_emit,
            self.GOOD_HELPER_DEFINITION,
            fname="LevoitChildBaseLib.groovy",
        )
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"The helpers' own definition file (LevoitChildBaseLib) must be exempt, got: {findings}"
        )

    def test_helper_definition_flags_elsewhere(self):
        # Non-vacuity of the file exemption: the SAME helper body in a NON-helper file
        # (a driver that hand-inlined the emit) DOES flag — proving the pass is the file
        # exemption, not that the body is inherently unmatched.
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_HELPER_DEFINITION)
        assert any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"The inline emit body in a driver file (not the helper) must flag RULE56, got: {findings}"
        )

    def test_commented_out_emit_passes(self):
        findings = run_rule(check_rule56_temperature_scale_emit, self.GOOD_COMMENTED_OUT)
        assert not any(f['rule_id'] == self._RULE_ID for f in findings), (
            f"A commented-out inline emit must not flag RULE56, got: {findings}"
        )


class TestRule57SandboxForbiddenCalls:
    """
    RULE57: Hubitat-Groovy-sandbox-forbidden method calls / constructs must not
    ship — they fail to COMPILE on the hub (and take down every driver that
    #includes an offending library), and the Spock harness does not catch them.

    MUST-CATCH: getClass() (the confirmed outage call, incl. the historical
    `resp.data?.getClass()?.simpleName` shape), .execute(), bare System./Runtime./
    Thread., GroovyShell, ClassLoader, .newInstance(, Eval.

    MUST-NOT-CATCH: e.metaClass.respondsTo(...) (compiles; its run-time rejection is
    RULE66's, not RULE57's), a bare .simpleName without getClass(), instanceof checks, ordinary
    method calls, and any forbidden token inside a comment or a string literal.

    Both-ways proof: orchestrator-owned.
    """

    _RULE_ID = 'RULE57_sandbox_forbidden_call'

    # MUST-CATCH: the exact historical shape that caused the outage.
    BAD_GETCLASS_HISTORICAL = textwrap.dedent("""\
        def httpOk(resp) {
            if (!(resp.data instanceof Map)) {
                logDebug "non-Map body ${resp.data?.getClass()?.simpleName}"
                return false
            }
            return true
        }
    """)

    BAD_EXECUTE = textwrap.dedent("""\
        def doThing() {
            "id".execute()
        }
    """)

    BAD_SYSTEM = textwrap.dedent("""\
        def doThing() {
            System.exit(0)
        }
    """)

    BAD_RUNTIME = textwrap.dedent("""\
        def doThing() {
            def r = Runtime.getRuntime()
        }
    """)

    BAD_THREAD = textwrap.dedent("""\
        def doThing() {
            Thread.sleep(100)
        }
    """)

    BAD_GROOVYSHELL = textwrap.dedent("""\
        def doThing() {
            def sh = new GroovyShell()
        }
    """)

    BAD_CLASSLOADER = textwrap.dedent("""\
        def doThing() {
            def cl = this.class.classLoader as ClassLoader
        }
    """)

    BAD_NEWINSTANCE = textwrap.dedent("""\
        def doThing() {
            def o = SomeType.newInstance()
        }
    """)

    BAD_EVAL = textwrap.dedent("""\
        def doThing() {
            Eval.me("1 + 1")
        }
    """)

    # MUST-NOT-CATCH for RULE57: metaClass.respondsTo compiles (RULE66 flags it instead).
    GOOD_METACLASS_RESPONDSTO = textwrap.dedent("""\
        def handle(e) {
            if (e.metaClass.respondsTo(e, 'getResponse')) {
                return e.getResponse()
            }
        }
    """)

    # MUST-NOT-CATCH: the actual fixed line — instanceof ternary, .simpleName absent.
    GOOD_INSTANCEOF_TERNARY = textwrap.dedent("""\
        def httpOk(resp) {
            if (!(resp.data instanceof Map)) {
                logDebug "non-Map body (${resp.data instanceof String ? 'String' : 'non-Map'})"
                return false
            }
            return true
        }
    """)

    # MUST-NOT-CATCH: a bare .simpleName on a non-getClass() expression.
    GOOD_BARE_SIMPLENAME = textwrap.dedent("""\
        def label(t) {
            return t.simpleName
        }
    """)

    # MUST-NOT-CATCH: forbidden tokens inside a comment and a string literal.
    GOOD_TOKENS_IN_COMMENT_AND_STRING = textwrap.dedent("""\
        def doThing() {
            // avoid getClass() and System.exit and Thread.sleep in real code
            logDebug "never call getClass() or Runtime.getRuntime() here"
        }
    """)

    def _fail_ids(self, findings):
        return [f for f in findings if f['rule_id'] == self._RULE_ID]

    def test_getclass_historical_shape_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_GETCLASS_HISTORICAL)
        hits = self._fail_ids(findings)
        assert hits, (
            f"Expected RULE57 on the historical resp.data?.getClass()?.simpleName shape, "
            f"got: {findings}"
        )
        assert all(f['severity'] == 'FAIL' for f in hits), (
            f"RULE57 must carry severity='FAIL' to gate lint --strict; got: {findings}"
        )

    def test_execute_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_EXECUTE)
        assert self._fail_ids(findings), f"Expected RULE57 for .execute(), got: {findings}"

    def test_system_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_SYSTEM)
        assert self._fail_ids(findings), f"Expected RULE57 for System., got: {findings}"

    def test_runtime_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_RUNTIME)
        assert self._fail_ids(findings), f"Expected RULE57 for Runtime., got: {findings}"

    def test_thread_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_THREAD)
        assert self._fail_ids(findings), f"Expected RULE57 for Thread., got: {findings}"

    def test_groovyshell_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_GROOVYSHELL)
        assert self._fail_ids(findings), f"Expected RULE57 for GroovyShell, got: {findings}"

    def test_classloader_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_CLASSLOADER)
        assert self._fail_ids(findings), f"Expected RULE57 for ClassLoader, got: {findings}"

    def test_newinstance_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_NEWINSTANCE)
        assert self._fail_ids(findings), f"Expected RULE57 for .newInstance(, got: {findings}"

    def test_eval_fails(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.BAD_EVAL)
        assert self._fail_ids(findings), f"Expected RULE57 for Eval., got: {findings}"

    def test_metaclass_respondsto_passes(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.GOOD_METACLASS_RESPONDSTO)
        assert not self._fail_ids(findings), (
            f"e.metaClass.respondsTo(...) compiles and must NOT flag RULE57 (RULE66 owns it), got: {findings}"
        )

    def test_instanceof_ternary_passes(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.GOOD_INSTANCEOF_TERNARY)
        assert not self._fail_ids(findings), (
            f"The fixed instanceof-ternary line must NOT flag RULE57, got: {findings}"
        )

    def test_bare_simplename_passes(self):
        findings = run_rule(check_rule57_sandbox_forbidden_calls, self.GOOD_BARE_SIMPLENAME)
        assert not self._fail_ids(findings), (
            f"A bare .simpleName (no getClass()) must NOT flag RULE57, got: {findings}"
        )

    def test_tokens_in_comment_and_string_pass(self):
        findings = run_rule(
            check_rule57_sandbox_forbidden_calls, self.GOOD_TOKENS_IN_COMMENT_AND_STRING
        )
        assert not self._fail_ids(findings), (
            f"Forbidden tokens inside a comment or string literal must NOT flag RULE57, got: {findings}"
        )

    def test_non_driver_file_excluded(self):
        # RULE57 scope is Drivers/Levoit/ .groovy only.
        findings = run_rule(
            check_rule57_sandbox_forbidden_calls,
            self.BAD_GETCLASS_HISTORICAL,
            fname="notes.md",
        )
        assert not self._fail_ids(findings), (
            f"RULE57 must not scan non-Drivers/Levoit files, got: {findings}"
        )

    def test_exemption_suppresses_finding(self):
        config = {
            'sandbox_forbidden_calls_exemptions': [{
                'file': 'Drivers/Levoit/TestDriver.groovy',
                'construct': 'getClass()',
                'rationale': 'test exemption',
            }]
        }
        findings = run_rule(
            check_rule57_sandbox_forbidden_calls, self.BAD_GETCLASS_HISTORICAL, config=config
        )
        assert not self._fail_ids(findings), (
            f"A matching exemption must suppress the RULE57 finding, got: {findings}"
        )


class TestRule66SandboxMetaclass:
    """
    RULE66 (BP31): hub code must not read `metaClass`. Newer Hubitat firmware throws
    `SecurityException: Subscript property 'metaClass' is not allowed` at run time, and the
    Spock harness does not enforce the sandbox.

    MUST-CATCH: the verbatim pre-fix parent catch-block lines (sendBypassRequest/getDevices and
    retryableHttp), `x?.metaClass`, bare `metaClass.`, `getMetaClass()`, `x['metaClass']`,
    `x."metaClass"`, `getProperty('metaClass')`, and a read inside a GString interpolation,
    both `${...}` and brace-less `$e.metaClass` / `$x.metaClass.methods` / `$metaClass`
    (double- and triple-double-quoted), and a read on the line after a `'https://...'` or
    `"https://..."` string or after a stray unterminated quote (reported on line 2), on the
    same line as a URL string (line 1), and after a backslash-continued string closes.

    MUST-NOT-CATCH: the word in `//` and `/* */` comments (also after a URL string), inside
    a longer string literal, a quoted `'metaClass'` nested inside a longer string, a longer
    identifier containing it, an escaped `"\\$metaClass"`, a single-quoted `'$e.metaClass'`,
    the fixed try/catch getResponse() shape, and files outside the repo-relative Drivers/
    (Spock specs, including under an ancestor folder named Drivers).

    Both-ways proof: orchestrator-owned.
    """

    _RULE_ID = 'RULE66_sandbox_metaclass'

    # MUST-CATCH: verbatim pre-fix line from sendBypassRequest (same shape as getDevices).
    BAD_PREFIX_SENDBYPASS = textwrap.dedent("""\
        def f(e) {
            try { } catch (Exception e) {
                if (!state.reAuthInProgress && e.metaClass.respondsTo(e, 'getResponse')) {
                    Integer thrownStatus = null
                }
            }
        }
    """)

    # MUST-CATCH: verbatim pre-fix line from retryableHttp.
    BAD_PREFIX_RETRYABLE = textwrap.dedent("""\
        def f(e) {
            if (e.metaClass.respondsTo(e, 'getResponse')) {
                checkHttpResponse(label, e.getResponse())
            }
        }
    """)

    BAD_SAFE_NAV = "def f(x) {\n    return x?.metaClass\n}\n"
    BAD_BARE_THIS = "def f() {\n    metaClass.foo = { -> 1 }\n}\n"
    BAD_GETTER = "def f(x) {\n    def mc = x.getMetaClass()\n}\n"
    BAD_SUBSCRIPT_SINGLE = "def f(x) {\n    def mc = x['metaClass']\n}\n"
    BAD_SUBSCRIPT_DOUBLE = 'def f(x) {\n    def mc = x["metaClass"]\n}\n'
    BAD_QUOTED_PROPERTY = 'def f(x) {\n    def mc = x."metaClass"\n}\n'
    BAD_GETPROPERTY = "def f(x) {\n    def mc = x.getProperty('metaClass')\n}\n"
    BAD_IN_INTERPOLATION = 'def f(x) {\n    logDebug "mc=${x.metaClass}"\n}\n'
    # Brace-less GString interpolation: Groovy evaluates `$e.metaClass` as a property path.
    BAD_SHORTHAND_INTERPOLATION = 'def f(e) {\n    logDebug "mc=$e.metaClass"\n}\n'
    BAD_SHORTHAND_PATH = 'def f(x) {\n    logDebug "ms=$x.metaClass.methods"\n}\n'
    BAD_SHORTHAND_THIS = 'def f() {\n    logDebug "mc=$metaClass"\n}\n'
    BAD_SHORTHAND_TRIPLE = 'def f(e) {\n    logDebug """mc=$e.metaClass"""\n}\n'
    # A `//` inside a URL string is string text: groovy_lite's double-quote-only comment
    # stripper cut the single-quoted line, and the read on line 2 went unreported.
    BAD_URL_SINGLE_THEN_READ = "def url = 'https://example.invalid'\ndef mc = e.metaClass\n"
    BAD_URL_DOUBLE_THEN_READ = 'def url = "https://example.invalid"\ndef mc = e.metaClass\n'
    # A non-triple string ends at its line's end: one stray quote must not swallow line 2.
    BAD_STRAY_QUOTE_THEN_READ = "def s = 'unterminated\ndef mc = e.metaClass\n"
    # Same line as the URL string: the line-break string end cannot rescue this one, so
    # only the quote-aware comment pass reports it.
    BAD_URL_SINGLE_SAME_LINE = "def url = 'https://x'; def mc = e.metaClass\n"
    BAD_URL_DOUBLE_SAME_LINE = 'def url = "https://x"; def mc = e.metaClass\n'
    # A backslash line continuation keeps the string open; the read after it closes runs.
    BAD_READ_AFTER_CONTINUED_STRING = 'def s = "first part \\\nsecond part"; def mc = e.metaClass\n'

    # MUST-NOT-CATCH: comments, longer string literals, a nested quoted word, a longer
    # identifier, and the fixed shape.
    GOOD_COMMENTS = textwrap.dedent("""\
        def f(e) {
            // never read e.metaClass here
            /* x['metaClass'] is forbidden too */
            return 1
        }
    """)
    GOOD_STRINGS = textwrap.dedent("""\
        def f(e) {
            logDebug "avoid metaClass in hub code"
            logDebug 'the sandbox blocks metaClass reads'
            logDebug "nested 'metaClass' word in a message"
        }
    """)
    GOOD_LONGER_IDENTIFIER = "def f() {\n    def myMetaClassFlag = true\n    def metaClassy = 2\n}\n"
    # Escaped `\$` is literal text, and single-quoted strings are never interpolated.
    GOOD_ESCAPED_DOLLAR = 'def f(e) {\n    logDebug "literal \\$metaClass and \\$e.metaClass"\n}\n'
    GOOD_SINGLE_QUOTED_DOLLAR = "def f(e) {\n    logDebug '$e.metaClass'\n}\n"
    # A backslash line continuation: line 2 is still string text.
    GOOD_CONTINUED_STRING = 'def s = "first part \\\navoid metaClass here"\n'
    # Comments after a URL string are still comments.
    GOOD_URL_THEN_LINE_COMMENT = textwrap.dedent("""\
        def url = 'https://example.invalid' // never read e.metaClass
        def url2 = "https://example.invalid" // nor x['metaClass']
    """)
    GOOD_URL_THEN_BLOCK_COMMENT = textwrap.dedent("""\
        def url = 'https://example.invalid' /* e.metaClass */
        /* x['metaClass'] after
           'https://example.invalid' and e.metaClass */
        return url
    """)
    GOOD_FIXED_SHAPE = textwrap.dedent("""\
        def f(e) {
            Integer thrownStatus = null
            if (!state.reAuthInProgress) {
                try { thrownStatus = e.getResponse()?.status as Integer } catch (ignored) { }
            }
        }
    """)

    def _hits(self, findings):
        return [f for f in findings if f['rule_id'] == self._RULE_ID]

    @pytest.mark.parametrize("attr", [
        "BAD_PREFIX_SENDBYPASS", "BAD_PREFIX_RETRYABLE", "BAD_SAFE_NAV", "BAD_BARE_THIS",
        "BAD_GETTER", "BAD_SUBSCRIPT_SINGLE", "BAD_SUBSCRIPT_DOUBLE", "BAD_QUOTED_PROPERTY",
        "BAD_GETPROPERTY", "BAD_IN_INTERPOLATION", "BAD_SHORTHAND_INTERPOLATION",
        "BAD_SHORTHAND_PATH", "BAD_SHORTHAND_THIS", "BAD_SHORTHAND_TRIPLE",
        "BAD_URL_SINGLE_THEN_READ", "BAD_URL_DOUBLE_THEN_READ", "BAD_STRAY_QUOTE_THEN_READ",
        "BAD_URL_SINGLE_SAME_LINE", "BAD_URL_DOUBLE_SAME_LINE", "BAD_READ_AFTER_CONTINUED_STRING",
    ])
    def test_must_catch(self, attr):
        findings = run_rule(check_rule66_sandbox_metaclass, getattr(self, attr))
        hits = self._hits(findings)
        assert hits, f"Expected RULE66 on {attr}, got: {findings}"
        assert all(f['severity'] == 'FAIL' for f in hits), f"RULE66 must be FAIL; got: {hits}"

    def test_prefix_line_number(self):
        hits = self._hits(run_rule(check_rule66_sandbox_metaclass, self.BAD_PREFIX_SENDBYPASS))
        assert [h['line'] for h in hits] == [3], hits

    @pytest.mark.parametrize("attr", [
        "BAD_URL_SINGLE_THEN_READ", "BAD_URL_DOUBLE_THEN_READ", "BAD_STRAY_QUOTE_THEN_READ",
    ])
    def test_read_after_url_or_stray_quote_reported_on_line_2(self, attr):
        hits = self._hits(run_rule(check_rule66_sandbox_metaclass, getattr(self, attr)))
        assert [h['line'] for h in hits] == [2], hits

    @pytest.mark.parametrize("attr", [
        "BAD_URL_SINGLE_SAME_LINE", "BAD_URL_DOUBLE_SAME_LINE",
    ])
    def test_read_on_url_line_reported_on_line_1(self, attr):
        hits = self._hits(run_rule(check_rule66_sandbox_metaclass, getattr(self, attr)))
        assert [h['line'] for h in hits] == [1], hits

    def test_read_after_continued_string_reported_on_line_2(self):
        hits = self._hits(run_rule(check_rule66_sandbox_metaclass,
                                   self.BAD_READ_AFTER_CONTINUED_STRING))
        assert [h['line'] for h in hits] == [2], hits

    @pytest.mark.parametrize("attr", [
        "GOOD_COMMENTS", "GOOD_STRINGS", "GOOD_LONGER_IDENTIFIER", "GOOD_FIXED_SHAPE",
        "GOOD_ESCAPED_DOLLAR", "GOOD_SINGLE_QUOTED_DOLLAR",
        "GOOD_URL_THEN_LINE_COMMENT", "GOOD_URL_THEN_BLOCK_COMMENT", "GOOD_CONTINUED_STRING",
    ])
    def test_must_not_catch(self, attr):
        findings = run_rule(check_rule66_sandbox_metaclass, getattr(self, attr))
        assert not self._hits(findings), f"RULE66 must not flag {attr}, got: {findings}"

    def test_files_outside_drivers_are_not_scanned(self):
        from lint_rules.groovy_lite import clean_source
        src = self.BAD_PREFIX_RETRYABLE
        _, cleaned = clean_source(src)
        path = REPO_ROOT / "src" / "test" / "groovy" / "drivers" / "SomeSpec.groovy"
        findings = check_rule66_sandbox_metaclass(
            path=path, raw_lines=src.splitlines(), cleaned_lines=cleaned,
            raw_text=src, config={}, rel_base=REPO_ROOT,
        )
        assert not self._hits(findings), f"RULE66 must scan Drivers/ only, got: {findings}"

    def test_ancestor_drivers_folder_does_not_pull_in_specs(self):
        # The scope is the repo-relative path: a checkout under an ancestor folder named
        # Drivers must not scan its specs, while <repo>/Drivers/... is still scanned.
        from lint_rules.groovy_lite import clean_source
        src = self.BAD_PREFIX_RETRYABLE
        _, cleaned = clean_source(src)
        root = REPO_ROOT / "Drivers" / "repo"

        def run_at(path):
            return self._hits(check_rule66_sandbox_metaclass(
                path=path, raw_lines=src.splitlines(), cleaned_lines=cleaned,
                raw_text=src, config={}, rel_base=root,
            ))

        spec = root / "src" / "test" / "groovy" / "drivers" / "SomeSpec.groovy"
        assert not run_at(spec), "a spec under an ancestor Drivers/ folder must not be scanned"
        driver = root / "Drivers" / "Levoit" / "SomeDriver.groovy"
        hits = run_at(driver)
        assert [h['line'] for h in hits] == [2], hits
        assert hits[0]['file'] == "Drivers/Levoit/SomeDriver.groovy", hits

    def test_resolved_path_under_differently_spelled_root_is_scanned(self, tmp_path):
        # lint.py resolves scanned paths (Z:\ resolves to \\server\share), so the root may
        # be spelled differently; the file must still be scanned, not silently skipped.
        from lint_rules.groovy_lite import clean_source
        real = tmp_path / "real"
        (real / "Drivers" / "Levoit").mkdir(parents=True)
        f = real / "Drivers" / "Levoit" / "X.groovy"
        src = self.BAD_PREFIX_RETRYABLE
        f.write_text(src, encoding="utf-8")
        link = tmp_path / "link"
        try:
            os.symlink(real, link, target_is_directory=True)
        except (OSError, NotImplementedError):
            if os.name != "nt" or subprocess.run(["cmd", "/c", "mklink", "/J", str(link), str(real)],
                                                 capture_output=True).returncode != 0:
                pytest.skip("cannot create a directory link here")
        with pytest.raises(ValueError):
            f.resolve().relative_to(link)
        _, cleaned = clean_source(src)
        hits = self._hits(check_rule66_sandbox_metaclass(
            path=f.resolve(), raw_lines=src.splitlines(), cleaned_lines=cleaned,
            raw_text=src, config={}, rel_base=link,
        ))
        assert [(h['file'], h['line']) for h in hits] == [("Drivers/Levoit/X.groovy", 2)], hits

    def test_non_groovy_file_not_scanned(self):
        findings = run_rule(check_rule66_sandbox_metaclass, self.BAD_PREFIX_RETRYABLE, fname="notes.md")
        assert not self._hits(findings), findings


class TestRule59Docverify:
    """
    RULE59 (docverify): index docs name only things that exist.
      check 1 — BP-catalog title range == highest BP entry
      check 2 — every cited RULE<N> is defined (RULE<N>_example placeholders excluded)
      check 3 — relative .md cross-refs resolve
    """

    @staticmethod
    def _build(td, bp_doc=None, claude_doc=None, rule_ids=(13, 58), extra_py=""):
        root = Path(td)
        (root / "tests" / "lint_rules").mkdir(parents=True)
        # Production declaration style: `def check_rule<N>_<suffix>(...)`.
        defs = "\n".join(f"def check_rule{n}_dummy_rule(repo_root, config):\n    return []"
                         for n in rule_ids)
        (root / "tests" / "lint_rules" / "dummy.py").write_text(defs + "\n" + extra_py, encoding="utf-8")
        (root / "docs").mkdir(parents=True, exist_ok=True)
        if bp_doc is not None:
            (root / "docs" / "BUG-PATTERNS.md").write_text(bp_doc, encoding="utf-8")
        if claude_doc is not None:
            (root / "CLAUDE.md").write_text(claude_doc, encoding="utf-8")
        return root

    @staticmethod
    def _fail(findings, prefix):
        return [f for f in findings if f["severity"] == "FAIL" and f["rule_id"].startswith(prefix)]

    def test_real_repo_passes(self):
        from lint_rules.docverify import check_rule59_docverify
        fails = [f for f in check_rule59_docverify(repo_root=REPO_ROOT, config={})
                 if f["severity"] == "FAIL"]
        assert fails == [], f"RULE59 must pass on the real repo; got: {fails}"

    def test_bp_catalog_extent_drift_fails(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, bp_doc="# Catalog (BP1-29)\n\n## BP1\n\n## BP30\n")
            findings = check_rule59_docverify(repo_root=root, config={})
        assert self._fail(findings, "RULE59_bp_catalog_extent"), (
            f"Title BP1-29 but catalog defines BP30 — expected extent FAIL; got: {findings}")

    def test_bp_subset_reference_not_flagged(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(
                td, bp_doc="# Catalog (BP1-30)\n\n## BP1\n\n## BP30\n\nExisting BP1-23 get backfilled.\n")
            findings = check_rule59_docverify(repo_root=root, config={})
        assert not self._fail(findings, "RULE59_bp_catalog_extent"), (
            f"Correct title + a BP1-23 subset reference must not FAIL; got: {findings}")

    def test_undefined_rule_citation_fails_and_example_excluded(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(
                td,
                bp_doc="# Catalog (BP1-58)\n\n## BP58\n",
                claude_doc="See RULE13 and RULE58. A bad ref RULE777. Template rule_id='RULE99_example'.\n",
            )
            findings = check_rule59_docverify(repo_root=root, config={})
        exist = self._fail(findings, "RULE59_rule_id_exists")
        assert any("RULE777" in f["title"] for f in exist), f"RULE777 must FAIL; got: {exist}"
        assert not any("RULE99" in f["title"] for f in exist), (
            f"RULE99_example placeholder must NOT be flagged; got: {exist}")
        assert not any(("RULE13" in f["title"] or "RULE58" in f["title"]) for f in exist), (
            f"Defined RULE13/RULE58 must NOT be flagged; got: {exist}")

    def test_real_inventory_discovers_production_style_rules(self):
        # The pre-fix pattern `\bdef\s+check_rule(\d+)\b` found 0 of the real declarations
        # (`_` after the number is a word char), which silently disabled the citation check.
        from lint_rules.docverify import defined_rule_numbers
        found = defined_rule_numbers(REPO_ROOT / "tests" / "lint_rules")
        assert {"13", "33", "33b", "33c", "58", "59", "60", "61", "62"} <= found, sorted(found)

    def test_empty_rule_inventory_fails_and_still_checks_citations(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, bp_doc="# Catalog (BP1-58)\n\n## BP58\n",
                               claude_doc="See RULE13.\n", rule_ids=())
            findings = check_rule59_docverify(repo_root=root, config={})
        assert self._fail(findings, "RULE59_rule_inventory_empty"), findings
        assert any("RULE13" in f["title"] for f in self._fail(findings, "RULE59_rule_id_exists")), findings

    def test_rule_name_in_string_or_comment_is_not_a_definition(self):
        from lint_rules.docverify import check_rule59_docverify
        extra = ('# def check_rule777_ghost(repo_root, config):\n'
                 'NOTE = "def check_rule777_ghost(repo_root, config):"\n'
                 'class Holder:\n    def check_rule777_method(self):\n        return []\n')
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, bp_doc="# Catalog (BP1-58)\n\n## BP58\n",
                               claude_doc="See RULE13 and RULE777.\n", extra_py=extra)
            findings = check_rule59_docverify(repo_root=root, config={})
        exist = self._fail(findings, "RULE59_rule_id_exists")
        assert any("RULE777" in f["title"] for f in exist), exist
        assert not any("RULE13" in f["title"] for f in exist), exist

    def test_catalog_without_title_range_fails(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, bp_doc="# Bug-Pattern Catalog\n\n## BP1\n\n## BP30\n")
            findings = check_rule59_docverify(repo_root=root, config={})
        assert self._fail(findings, "RULE59_bp_catalog_extent"), findings

    def test_letter_suffixed_rule_ids(self):
        # check_rule33_x and check_rule33c_x defined: RULE33c and RULE33a (the unsuffixed rule)
        # resolve; the typo RULE33d does not.
        from lint_rules.docverify import check_rule59_docverify
        extra = ("def check_rule33_case(path, raw_lines, cleaned_lines, raw_text, config, rel_base):\n    return []\n"
                 "def check_rule33b_raw(path, raw_lines, cleaned_lines, raw_text, config, rel_base):\n    return []\n"
                 "def check_rule33c_lowercased(path, raw_lines, cleaned_lines, raw_text, config, rel_base):\n    return []\n")
        with tempfile.TemporaryDirectory() as td:
            # RULE58 exists (from _build) but has no lettered series, so RULE58a is made up.
            root = self._build(td, bp_doc="# Catalog (BP1-58)\n\n## BP58\n",
                               claude_doc="See RULE33, RULE33a, RULE33c, RULE33d and RULE58a.\n", extra_py=extra)
            findings = check_rule59_docverify(repo_root=root, config={})
        titles = sorted(f["title"] for f in self._fail(findings, "RULE59_rule_id_exists"))
        assert len(titles) == 2 and "RULE33d" in titles[0] and "RULE58a" in titles[1], titles

    def test_broken_md_crossref_fails_and_good_link_passes(self):
        from lint_rules.docverify import check_rule59_docverify
        with tempfile.TemporaryDirectory() as td:
            root = self._build(
                td,
                bp_doc="# Catalog (BP1-58)\n\n## BP58\n",
                claude_doc="Good [x](docs/BUG-PATTERNS.md). Bad [y](docs/ghost.md).\n",
            )
            findings = check_rule59_docverify(repo_root=root, config={})
        xref = self._fail(findings, "RULE59_doc_crossref_exists")
        assert any("ghost.md" in f["title"] for f in xref), f"Broken link must FAIL; got: {xref}"
        assert not any("BUG-PATTERNS.md" in f["title"] for f in xref), (
            f"Existing link must NOT FAIL; got: {xref}")


class TestRule60SpecVacuity:
    """
    RULE60 (spec vacuity): a Spock assertion must be able to fail. Repo-level rule that
    globs src/test/groovy and flags identical-operand comparisons (X==X, "on"=="on",
    5==5). Does NOT catch semantic vacuity — that's the both-ways proof's job.
    """

    @staticmethod
    def _build(td, spec, fname="drivers/FooSpec.groovy"):
        root = Path(td)
        p = root / "src" / "test" / "groovy" / fname
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(spec, encoding="utf-8")
        return root

    @staticmethod
    def _fails(findings):
        return [f for f in findings if f["severity"] == "FAIL" and f["rule_id"] == "RULE60_spec_vacuity"]

    def test_identical_operand_variants_fail(self):
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        for line in ['x == x', '"on" == "on"', '5 == 5', 'true == true',
                     'a.b == a.b', 'x != x', 'assert x == x', '(x == x)',
                     'ok && b == b', 'def r = state.mode == state.mode']:
            with tempfile.TemporaryDirectory() as td:
                root = self._build(td, f"then:\n    {line}\n")
                findings = check_rule60_spec_vacuity(repo_root=root, config={})
            assert self._fails(findings), f"expected RULE60 FAIL for `{line}`"

    def test_legitimate_assertions_not_flagged(self):
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        # 'true' bare and 'foo(x) == foo(x)' (arg-bearing) are deliberately NOT flagged.
        # Distinct string/char literals (even equal-length) must NOT collapse into a false
        # self-comparison — the operands stay textually distinct, so the backreference won't match.
        for line in ['a == b', 'data.enabled == true', 'x != y', 'true',
                     'driver.currentValue("switch") == "on"', 'result.size() == 3',
                     'foo(x) == foo(x)', '"ab" == "cd"', "'a' != 'b'", '"on" == "of"']:
            with tempfile.TemporaryDirectory() as td:
                root = self._build(td, f"then:\n    {line}\n")
                findings = check_rule60_spec_vacuity(repo_root=root, config={})
            assert not self._fails(findings), f"false positive on legitimate `{line}`"

    def test_partial_operand_and_call_comparisons_not_flagged(self):
        # must-not-catch: an operand that is only PART of one side (`after == after + delta`
        # compares after to after+delta), and calls, which are two evaluations that can differ.
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        for line in ['after == after + expectedDelta', 'queue.poll() != queue.poll()',
                     'foo() == foo()', 'x + a == a', '!x == x', 'a == a?.b', 'a == a as Integer',
                     'a == a * 2', 'n == n++']:
            with tempfile.TemporaryDirectory() as td:
                root = self._build(td, f"then:\n    {line}\n")
                findings = check_rule60_spec_vacuity(repo_root=root, config={})
            assert not self._fails(findings), f"false positive on `{line}`"

    def test_suppression_comment_skips(self):
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, "then:\n    x == x  // nofail-ok deliberate reflexivity\n")
            findings = check_rule60_spec_vacuity(repo_root=root, config={})
        assert not self._fails(findings), "a `// nofail-ok` line must be skipped"

    def test_identical_operands_inside_string_not_flagged(self):
        # Identical operands that are string DATA (not a real assertion) must NOT be flagged.
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        for line in ['ex.message.contains("a == a")', 'log.any { it.contains("5 == 5") }',
                     'result.msg == "code x != x path"']:
            with tempfile.TemporaryDirectory() as td:
                root = self._build(td, f"then:\n    {line}\n")
                findings = check_rule60_spec_vacuity(repo_root=root, config={})
            assert not self._fails(findings), f"string-data operands must NOT be flagged: `{line}`"

    def test_real_specs_pass(self):
        # The real spec corpus must be clean today (measured: 0 structural-vacuity shapes).
        from lint_rules.spec_vacuity import check_rule60_spec_vacuity
        findings = self._fails(check_rule60_spec_vacuity(repo_root=REPO_ROOT, config={}))
        assert findings == [], f"real specs must be vacuity-clean; got: {findings}"


class TestRule61SpecEmpty:
    """
    RULE61 (spec empty): a concrete Spock spec class must contribute >=1 feature method.
    Catches the silent shape — a compiling but hollow / class-@Ignore'd spec that runs 0
    tests while the suite stays green. Per-class (files may hold several classes),
    abstract bases excluded, repo-level.
    """

    _FEATURE = '    def "does a thing"() {\n        expect: 1 + 1 == 2\n    }\n'

    @staticmethod
    def _build(td, body, fname="drivers/FooSpec.groovy"):
        root = Path(td)
        p = root / "src" / "test" / "groovy" / fname
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(body, encoding="utf-8")
        return root

    @staticmethod
    def _fails(findings):
        return [f for f in findings if f["severity"] == "FAIL" and f["rule_id"] == "RULE61_spec_empty"]

    def test_empty_concrete_spec_fails(self):
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = "package drivers\nclass FooSpec extends HubitatSpec {\n    def setup() { }\n}\n"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert self._fails(findings), "empty concrete spec (no feature methods) must FAIL"

    def test_class_level_ignore_fails(self):
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = f"package drivers\n@Ignore\nclass FooSpec extends HubitatSpec {{\n{self._FEATURE}}}\n"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert self._fails(findings), "class-level @Ignore'd spec must FAIL even with feature methods"

    def test_multi_class_file_one_empty_fails(self):
        # A file whose TOTAL feature count is >0 but one of its classes is hollow.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = (f"package drivers\nclass RealSpec extends HubitatSpec {{\n{self._FEATURE}}}\n"
                "class HollowSpec extends HubitatSpec {\n    def helper() { }\n}\n")
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert len(self._fails(findings)) == 1, "per-class: the hollow class in a multi-class file must FAIL"
        assert "HollowSpec" in self._fails(findings)[0]["title"]

    def test_concrete_spec_with_feature_passes(self):
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = f"package drivers\nclass FooSpec extends HubitatSpec {{\n{self._FEATURE}}}\n"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "a spec with a feature method must PASS"

    def test_abstract_base_not_flagged(self):
        # HubitatSpec-shaped base: abstract, extends Specification, 0 features → must NOT fire.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ("package support\nabstract class HubitatSpec extends Specification {\n"
                "    def helper() { }\n}\n")
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body, fname="support/HubitatSpec.groovy")
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "an abstract base class must NOT be flagged"

    def test_method_level_ignore_not_flagged(self):
        # @Ignore on a FEATURE method is legitimate (skip one test); only class-level is caught.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ("package drivers\nclass FooSpec extends HubitatSpec {\n"
                '    @Ignore\n    def "flaky one"() { expect: true }\n'
                '    def "real one"() { expect: 1 == 1 }\n}\n')
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "method-level @Ignore must NOT fire (class has features)"

    def test_suppression_comment_skips(self):
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ("package drivers\nclass MarkerSpec extends HubitatSpec {  // nofail-ok placeholder\n"
                "    def setup() { }\n}\n")
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "a `// nofail-ok` class line must be skipped"

    def test_inline_annotated_feature_counts(self):
        # A same-line-annotated feature (@Unroll def "...") is a real feature — must count,
        # including a fully-qualified annotation (@spock.lang.Unroll, with dots).
        from lint_rules.spec_empty import check_rule61_spec_empty
        for ann in ['@Unroll', '@spock.lang.Unroll', '@PendingFeature']:
            body = ("package drivers\nclass QuxSpec extends HubitatSpec {\n"
                    f'    {ann} def "inline annotated #x"() {{ expect: x }}\n}}\n')
            with tempfile.TemporaryDirectory() as td:
                root = self._build(td, body)
                findings = check_rule61_spec_empty(repo_root=root, config={})
            assert not self._fails(findings), f"inline-annotated feature must count: {ann}"

    def test_class_decl_inside_string_not_flagged(self):
        # A `class X extends Y` inside a triple-quoted string is data, not a real class decl —
        # it must not create a fake class span that leaves the real class looking empty.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ('package drivers\nclass BarSpec extends HubitatSpec {\n'
                '    def src = """\nclass Injected extends HubitatSpec { }\n"""\n'
                + self._FEATURE + '}\n')
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "a class decl inside a string must NOT trip RULE61"

    def test_single_quoted_feature_counts(self):
        # must-not-catch: Spock allows `def 'text'()` as a feature name.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ("package drivers\nclass FooSpec extends HubitatSpec {\n"
                "    def 'does a thing'() {\n        expect: 1 + 1 == 2\n    }\n}\n")
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), "a single-quoted feature must count"

    @pytest.mark.parametrize("decl", [
        "public class FooSpec extends HubitatSpec {",              # modifier
        "final class FooSpec extends HubitatSpec {",               # another modifier
        "class FooSpec\n        extends HubitatSpec {",            # extends on the next line
        "@Stepwise\nclass FooSpec extends HubitatSpec {",          # annotated (line above)
        "@Stepwise class FooSpec extends HubitatSpec {",           # annotated (same line)
        "class FooSpec<T> extends HubitatSpec {",                  # generics
    ])
    def test_empty_spec_declaration_variants_fail(self, decl):
        # must-catch: each declaration shape the old line-anchored pattern missed.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = f"package drivers\n{decl}\n    def setup() {{ }}\n}}\n"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert self._fails(findings), f"empty spec must FAIL for: {decl!r}"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, f"package drivers\n{decl}\n{self._FEATURE}}}\n")
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert not self._fails(findings), f"spec with a feature must PASS for: {decl!r}"

    def test_same_line_class_ignore_fails(self):
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = f"package drivers\n@Ignore class FooSpec extends HubitatSpec {{\n{self._FEATURE}}}\n"
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert self._fails(findings), "same-line class @Ignore must FAIL"

    def test_features_outside_the_class_body_do_not_count(self):
        # must-catch: the hollow spec's body is empty; the feature-named method belongs to a
        # later non-spec helper class, which the old "until the next spec decl" span counted.
        from lint_rules.spec_empty import check_rule61_spec_empty
        body = ("package drivers\nclass HollowSpec extends HubitatSpec {\n    def setup() { }\n}\n"
                "class Helper {\n" + self._FEATURE + "}\n")
        with tempfile.TemporaryDirectory() as td:
            root = self._build(td, body)
            findings = check_rule61_spec_empty(repo_root=root, config={})
        assert [f["title"].split("'")[1] for f in self._fails(findings)] == ["HollowSpec"]

    def test_real_specs_pass(self):
        # Every concrete spec class in the corpus must own >=1 feature method today.
        from lint_rules.spec_empty import check_rule61_spec_empty
        findings = self._fails(check_rule61_spec_empty(repo_root=REPO_ROOT, config={}))
        assert findings == [], f"real specs must all contribute tests; got: {findings}"


# ---------------------------------------------------------------------------
# RULE63 — BP29 family: emit only after a confirmed write
# ---------------------------------------------------------------------------

class TestRule63EmitAfterWrite:
    """RULE63: a speed/level/mode/fanSpeed... event emitted right after a write helper must be gated
    on the helper's result."""

    from lint_rules.bp29_emit_after_write import check_rule63_bp29_emit_after_write as _rule

    @staticmethod
    def _hits(src):
        return [(f['line'], f['title']) for f in run_rule(TestRule63EmitAfterWrite._rule, src, "LevoitTestLib")
                if f['rule_id'] == 'RULE63_bp29_emit_after_write']

    # The verbatim pre-fix Vital setSpeed("sleep") line (LevoitVitalPurifierLib before 7b5b256).
    PRE_FIX_VITAL = textwrap.dedent("""\
        def setSpeed(spd) {
            String s = (spd as String).trim().toLowerCase()
            if (s == "sleep") { if (!setMode("sleep")) clearDuplicateWrite("speed"); device.sendEvent(name:"speed", value:"on"); return }
        }
    """)

    @pytest.mark.parametrize("src", [
        PRE_FIX_VITAL,
        # the same shape on two lines
        textwrap.dedent("""\
            def setSpeed(spd) {
                if (!setMode("sleep")) clearDuplicateWrite("speed")
                device.sendEvent(name:"speed", value:"on")
            }
        """),
        # bare call, result discarded (the pre-extraction EverestAir/SproutAir switch)
        textwrap.dedent("""\
            def setSpeed(s) {
                switch (s) {
                    case "sleep":  setMode("sleep"); device.sendEvent(name:"speed", value:"sleep"); return
                }
            }
        """),
        # result captured, emit ignores it
        textwrap.dedent("""\
            def setSpeed(s) {
                boolean ok = setMode("auto")
                sendEvent(name:"mode", value:"auto")
            }
        """),
        # failure block without an exit, then state assignment + another emit before the flagged one
        textwrap.dedent("""\
            def setSpeed(s) {
                if (!setFanSpeed(2)) {
                    clearDuplicateWrite("speed")
                }
                state.speed = "medium"
                device.sendEvent(name:"level", value: 50)
                device.sendEvent(name:"speed", value:"medium")
            }
        """),
    ])
    def test_ungated_emit_fails(self, src):
        assert self._hits(src), src

    def test_pre_fix_vital_line_is_reported_on_its_line(self):
        hits = self._hits(self.PRE_FIX_VITAL)
        assert [(line, "'speed'" in t and "setMode" in t) for line, t in hits] == [(3, True)], hits

    @pytest.mark.parametrize("src", [
        # the fixed shape: emit gated on the helper
        'def setSpeed(s) {\n    if (setMode("sleep")) device.sendEvent(name:"speed", value:"on"); return\n}\n',
        # failure branch exits before the emit (block and single-statement forms)
        textwrap.dedent("""\
            def setSpeed(s) {
                if (!setMode("sleep")) { clearDuplicateWrite("speed"); return }
                device.sendEvent(name:"speed", value:"on")
            }
        """),
        'def setSpeed(s) {\n    if (!setMode("sleep")) return false\n    device.sendEvent(name:"speed", value:"on")\n}\n',
        # httpOk-gated write, no helper involved
        textwrap.dedent("""\
            def setMode(m) {
                def resp = hubBypass("setPurifierMode", [workMode: m], "setMode")
                if (httpOk(resp)) {
                    state.mode = m
                    device.sendEvent(name:"mode", value: m)
                }
            }
        """),
        # an attribute that does not report a write
        'def x() {\n    setDisplay("on")\n    device.sendEvent(name:"info", value:"x")\n}\n',
        # the helper name only appears in a string
        'def x() {\n    logDebug "setMode(sleep)"\n    device.sendEvent(name:"speed", value:"on")\n}\n',
    ])
    def test_gated_or_unrelated_emit_passes(self, src):
        assert self._hits(src) == [], src

    # The v2.9 Core setSpeed (LevoitCorePurifierLib at 2e09823), which emits through handleEvent.
    PRE_FIX_CORE = textwrap.dedent("""\
        def setSpeed(speed) {
            ensureSwitchOn()
            if (supportsAutoMode() && s == "auto") {
                setMode(s)
                state.speed = s
                handleEvent("speed", s)
            }
            else if (s == "sleep") {
                setMode(s)
                handleEvent("speed", "on")
            }
        }
    """)

    def test_pre_fix_core_handle_event_shape_fails(self):
        hits = self._hits(self.PRE_FIX_CORE)
        assert [line for line, _t in hits] == [6, 10], hits

    @pytest.mark.parametrize("src", [
        # a log statement between the write and the emit does not gate anything
        'def setSpeed(s) {\n    setMode("sleep")\n    logInfo "Speed: sleep"\n    device.sendEvent(name:"speed", value:"on")\n}\n',
        'def setSpeed(s) {\n    boolean ok = handleSpeed(s)\n    log.debug "x"\n    handleEvent("speed", s)\n}\n',
        # the fixed emit wrapper
        'def setNightLight(m) {\n    handleMode(m)\n    sendLevelEvent(m)\n}\n',
    ])
    def test_log_and_wrapper_shapes_fail(self, src):
        assert self._hits(src), src

    @pytest.mark.parametrize("src", [
        # setDefaults / setX utilities are not write methods (no hubBypass reachable)
        'def x() {\n    setDefaults()\n    device.sendEvent(name:"mode", value:"auto")\n}\n',
        'def setDefaults() { state.mode = "auto" }\ndef x() {\n    setDefaults()\n    handleEvent("mode", "auto")\n}\n',
    ])
    def test_non_write_setter_is_not_a_write_helper(self, src):
        assert self._hits(src) == [], src

    def test_else_if_failure_branch_falls_through(self):
        """must-catch: the failure branch is an `else if (!helper(...))` block that does not exit."""
        src = textwrap.dedent("""\
            def setSpeed(s) {
                if (s == "off") { off(); return }
                else if (!setMode("sleep")) { clearDuplicateWrite("speed") }
                device.sendEvent(name:"speed", value:"on")
            }
        """)
        assert [line for line, _t in self._hits(src)] == [4], self._hits(src)

    @pytest.mark.parametrize("exit_stmt", ["break", "continue"])
    def test_break_or_continue_failure_branch_is_an_exit(self, exit_stmt):
        """must-not-catch: inside a switch case / loop, `if (!helper(...)) break` leaves before the emit."""
        src = textwrap.dedent(f"""\
            def setSpeed(s) {{
                switch (s) {{
                    case "sleep":
                        if (!setMode("sleep")) {exit_stmt}
                        device.sendEvent(name:"speed", value:"on")
                        break
                }}
            }}
        """)
        assert self._hits(src) == [], src

    def test_emit_wrapper_table_is_complete(self):
        """Emit wrappers found by behaviour, not by name, in the driver corpus:
          - NAMED: a method that emits an event whose name is one of its own parameters;
          - FIXED: a method with parameters that is not a write method (no hubBypass reachable)
            and emits an EMIT_ATTR by a literal name, but never reads a field of a parameter
            (`p.x`, `p?.x`, `p[...]`) or of a local derived from one by a call (`r = f(p)`): it
            takes a value to report. A poll parser (applyStatus, applyFanCommonHead) reads fields
            of the reply map it is given, so it is not a wrapper.
        Both kinds must be in the tables, or RULE63 cannot see emits that go through them."""
        import re as _re
        from lint_rules.bp29_emit_after_write import (
            NAMED_EMIT_WRAPPERS, FIXED_EMIT_WRAPPERS, EMIT_ATTRS, write_methods)
        from lint_rules.groovy_lite import strip_block_comments, strip_line_comments
        levoit = REPO_ROOT / "Drivers" / "Levoit"
        writes = write_methods("", levoit)
        defre = _re.compile(r'^[ \t]*(?:(?:private|public|protected|static|final)\s+)*'
                            r'(?:def|void|boolean|Boolean|[A-Z]\w*)\s+(\w+)\s*\(([^)]*)\)\s*\{', _re.M)
        named, fixed = set(), {}
        for p in sorted(levoit.glob("*.groovy")):
            code = "\n".join(strip_line_comments(strip_block_comments(p.read_text(encoding="utf-8")).splitlines()))
            for m in defre.finditer(code):
                name = m.group(1)
                params = [_re.findall(r'\w+', x.split("=")[0])[-1] for x in m.group(2).split(",") if x.strip()]
                if not params:
                    continue
                depth, start = 0, m.end() - 1
                for end in range(start, len(code)):
                    depth += {"{": 1, "}": -1}.get(code[end], 0)
                    if depth == 0:
                        break
                body = code[start:end + 1]
                if any(_re.search(r'sendEvent\s*\(\s*name\s*:\s*' + q + r'\b', body) for q in params):
                    named.add(name)
                    continue
                attrs = set(_re.findall(r'sendEvent\s*\(\s*name\s*:\s*"(\w+)"', body)) & set(EMIT_ATTRS)
                # A parser reads fields of its argument, directly or of a local derived from it
                # (Vital: `def r = peelEnvelope(status)` then `r?.x`).
                aliases = set(params)
                for q in params:
                    aliases |= set(_re.findall(r'\b(\w+)\s*=\s*[\w.]+\s*\([^)\n]*\b' + q + r'\b', body))
                reads_fields = any(_re.search(r'\b' + q + r'\s*(?:\?\.|\.|\[)', body) for q in aliases)
                if attrs and name not in writes and not reads_fields:
                    fixed[name] = attrs
        assert named <= set(NAMED_EMIT_WRAPPERS), named
        assert set(fixed) <= set(FIXED_EMIT_WRAPPERS), fixed
        assert {"handleEvent"} <= named and "sendLevelEvent" in fixed   # the derivation is live

    def test_real_drivers_pass(self):
        from lint_rules.bp29_emit_after_write import find_ungated_emits, write_methods
        bad = []
        levoit = REPO_ROOT / "Drivers" / "Levoit"
        for p in sorted(levoit.glob("*.groovy")):
            src = p.read_text(encoding="utf-8")
            bad += [(p.name, h) for h in find_ungated_emits(src, write_methods(src, levoit))]
        assert bad == [], bad
        # The write-method set is live: the helpers the corpus emits after are in it.
        assert {"setMode", "handleSpeed", "handleMode", "setFanSpeed"} <= write_methods("", levoit)


# ---------------------------------------------------------------------------
# RULE33c — BP25: a lowercased on/off local compared without canonOnOff
# ---------------------------------------------------------------------------

class TestRule33cLowercasedOnOffCompare:
    from lint_rules.bp25_case_sensitivity import check_rule33c_lowercased_onoff_compare as _rule

    @staticmethod
    def _hits(src):
        return [f for f in run_rule(TestRule33cLowercasedOnOffCompare._rule, src, "LevoitTestDriver")
                if f['rule_id'] == 'RULE33c_lowercased_onoff_compare']

    # The pre-fix OasisMist 1000S setNightlight brightness path (before 1ae1d0b).
    PRE_FIX_OASIS = textwrap.dedent("""\
        def setNightlight(onOff, brightness = null){
            if (!requireNonEmptyEnum(onOff, "setNightlight")) return
            String nl = (onOff as String).trim().toLowerCase()
            Integer br = (brightness == null) ? null : parseLevelOrNull(brightness)
            if (br == null) {
                Integer nlSwitch = (canonOnOff(nl) == "on") ? 1 : 0
            } else {
                br = Math.max(0, Math.min(100, br))
                if (nl == "off") br = 0
                Integer nlSwitch = (br > 0) ? 1 : 0
            }
        }
    """)

    def test_pre_fix_oasis_shape_fails(self):
        hits = self._hits(self.PRE_FIX_OASIS)
        assert [(f['line'], '`nl`' in f['title']) for f in hits] == [(9, True)], hits

    @pytest.mark.parametrize("src", [
        # a typed first parameter (the method-header regex used to skip it, leaving it unchecked)
        ('def setDisplay(String onOff) {\n    String v = (onOff as String).trim().toLowerCase()\n'
         '    Integer sw = (v == "on") ? 1 : 0\n}\n'),
        # the lowercasing chain continues onto following lines
        ('def setChildLock(onOff) {\n    String v = (onOff as String)\n        .trim()\n        .toLowerCase()\n'
         '    Integer sw = (v == "on") ? 1 : 0\n}\n'),
    ])
    def test_typed_param_and_multiline_chain_fail(self, src):
        assert self._hits(src), src

    def test_property_assignment_is_not_a_local(self):
        """must-not-catch: `state.mode = ...toLowerCase()` assigns a property, not a local `mode`,
        so a later `mode == "off"` compares the method's own parameter (RULE33a's business)."""
        src = ('def setNightLight(mode) {\n    state.mode = (mode as String).toLowerCase()\n'
               '    if (mode == "off") off()\n}\n')
        assert self._hits(src) == [], src

    def test_typed_param_is_seen_by_rule33a_too(self):
        from lint_rules.bp25_case_sensitivity import check_rule33_case_sensitivity
        src = 'def setDisplay(String onOff) {\n    Integer sw = (onOff == "on") ? 1 : 0\n}\n'
        assert any(f["rule_id"] == "RULE33_case_sensitivity"
                   for f in run_rule(check_rule33_case_sensitivity, src, "LevoitTestDriver")), src

    @pytest.mark.parametrize("method", ["setDryingMode", "setPetMode"])
    def test_boolean_set_mode_setter_is_checked(self, method):
        # set*Mode(onOff) is a boolean setter, not a mode enum: the speed/mode exemption must not cover it.
        src = (f'def {method}(onOff) {{\n    String v = (onOff as String).trim().toLowerCase()\n'
               f'    Integer sw = (v == "on") ? 1 : 0\n}}\n')
        assert self._hits(src), method

    def test_reversed_and_not_equal_compares_fail(self):
        for cmp in ['"on" == v', 'v != "off"']:
            src = (f'def setChildLock(onOff) {{\n    String v = (onOff as String).toLowerCase()\n'
                   f'    Integer sw = ({cmp}) ? 1 : 0\n}}\n')
            assert self._hits(src), cmp

    @pytest.mark.parametrize("src", [
        # the fixed shape
        PRE_FIX_OASIS.replace('if (nl == "off") br = 0', 'if (canonOnOff(nl) != "on") br = 0'),
        # canonical truthy-canon ternary, then compare canon
        ('def setDisplay(onOff) {\n    String val = (onOff as String).trim().toLowerCase()\n'
         '    String canon = (val in ["on","true","1","yes"]) ? "on" : "off"\n'
         '    Integer v = (canon == "on") ? 1 : 0\n}\n'),
        # strict on/off gate before the compare
        ('def doSetMuteSwitch(onOff) {\n    String s = (onOff as String).toLowerCase()\n'
         '    if (!(s in ["on","off"])) return\n    Integer v = (s == "on") ? 1 : 0\n}\n'),
        # multi-state enum gate
        ('def setNightLight(level) {\n    String l = (level as String).toLowerCase()\n'
         '    if (!(l in ["off","dim","bright"])) return\n    if (l == "off") off()\n}\n'),
        # speed / mode setters take a multi-state enum ("off" is a speed)
        ('def setSpeed(spd) {\n    String s = (spd as String).trim().toLowerCase()\n'
         '    if (s == "off") return off()\n}\n'),
        ('def setMode(m) {\n    String s = (m as String).toLowerCase()\n    if (s == "off") return\n}\n'),
        # a comparison with a lowercased right side is not an assignment to `prev`
        ('def setDisplay(onOff) {\n    String prev = device.currentValue("displayOn")\n'
         '    if (prev == (onOff as String).toLowerCase()) return\n'
         '    Integer v = (prev == "on") ? 1 : 0\n}\n'),
        # the local is reassigned through canonOnOff before the compare
        ('def setChildLock(onOff) {\n    String v = (onOff as String).trim().toLowerCase()\n'
         '    v = canonOnOff(v)\n    Integer sw = (v == "on") ? 1 : 0\n}\n'),
    ])
    def test_canonical_or_bounded_compares_pass(self, src):
        assert self._hits(src) == [], src

    def test_real_drivers_pass(self):
        from lint_rules.groovy_lite import clean_source
        bad = []
        for p in sorted((REPO_ROOT / "Drivers" / "Levoit").glob("*.groovy")):
            src = p.read_text(encoding="utf-8")
            _, cl = clean_source(src)
            bad += TestRule33cLowercasedOnOffCompare._rule(
                path=p, raw_lines=src.splitlines(), cleaned_lines=cl, raw_text=src, config={},
                rel_base=REPO_ROOT)
        assert bad == [], [(f['file'], f['line'], f['title']) for f in bad]


# ---------------------------------------------------------------------------
# RULE64 — DTYPE_REGISTRY rows point at real drivers
# ---------------------------------------------------------------------------

class TestRule64DtypeRegistry:
    URL = "https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/Drivers/Levoit/"
    PARENT_TMPL = textwrap.dedent("""\
        @Field static final Map DTYPE_REGISTRY = [
        {rows}
        ]
        private String deviceMethodFor(child) {{
            if (x) return "getPurifierStatus"
            if (y) return "getHumidifierStatus"
            return "getPurifierStatus"
        }}
    """)
    DRIVER = ('metadata {\n    definition(\n        singleThreaded: true,  // a comment, then the name\n'
              '        name: "Levoit Test Purifier",\n        namespace: "NiklasGustafsson") { }\n}\n')

    def _run(self, tmp_path, rows, driver_files=None):
        from lint_rules.dtype_registry import check_rule64_dtype_registry
        d = tmp_path / "Drivers" / "Levoit"
        d.mkdir(parents=True)
        (d / "VeSyncIntegration.groovy").write_text(self.PARENT_TMPL.format(rows=rows), encoding="utf-8")
        for name, text in (driver_files or {"LevoitTest.groovy": self.DRIVER}).items():
            (d / name).write_text(text, encoding="utf-8")
        return check_rule64_dtype_registry(repo_root=tmp_path, config={})

    def row(self, name="Levoit Test Purifier", file="LevoitTest.groovy", method="getPurifierStatus"):
        return f'    "T1" : ["{name}", "{self.URL}{file}", "{method}"],'

    def test_good_row_passes(self, tmp_path):
        assert self._run(tmp_path, self.row()) == []

    def test_space_in_file_name_is_url_decoded(self, tmp_path):
        files = {"Levoit Test Light.groovy": self.DRIVER}
        assert self._run(tmp_path, self.row(file="Levoit%20Test%20Light.groovy"), files) == []

    @pytest.mark.parametrize("kwargs, rule_id", [
        ({"name": "Levoit Test Purifer"}, "RULE64_driver_name"),          # name typo
        ({"file": "LevoitGhost.groovy"}, "RULE64_url"),                     # file missing
        ({"method": "getHumidiferStatus"}, "RULE64_poll_method"),           # method typo
    ])
    def test_broken_row_fails(self, tmp_path, kwargs, rule_id):
        hits = self._run(tmp_path, self.row(**kwargs))
        assert [h["rule_id"] for h in hits] == [rule_id], hits

    def test_foreign_url_and_unparseable_row_fail(self, tmp_path):
        rows = ('    "T1" : ["Levoit Test Purifier", "https://example.invalid/LevoitTest.groovy", '
                '"getPurifierStatus"],\n    "T2" : ["Levoit Test Purifier", LevoitTest],')
        ids = sorted(h["rule_id"] for h in self._run(tmp_path, rows))
        assert ids == ["RULE64_row_unparseable", "RULE64_url"], ids

    def test_row_with_trailing_comment_parses(self, tmp_path):
        """must-not-catch: a valid row followed by `// note` is still a valid row."""
        assert self._run(tmp_path, self.row() + "   // added in v2.11") == []

    def test_commented_out_registry_does_not_anchor_the_parse(self, tmp_path):
        """must-catch: a `// DTYPE_REGISTRY = [` comment above the real map must not be parsed as
        the registry; the real (broken) row below is still checked."""
        from lint_rules.dtype_registry import check_rule64_dtype_registry
        d = tmp_path / "Drivers" / "Levoit"
        d.mkdir(parents=True)
        parent = ("// old: DTYPE_REGISTRY = [\n//   \"X\" : [\"a\", \"b\", \"c\"]\n// ]\n"
                  + self.PARENT_TMPL.format(rows=self.row(name="Levoit Test Purifer")))
        (d / "VeSyncIntegration.groovy").write_text(parent, encoding="utf-8")
        (d / "LevoitTest.groovy").write_text(self.DRIVER, encoding="utf-8")
        ids = [h["rule_id"] for h in check_rule64_dtype_registry(repo_root=tmp_path, config={})]
        assert ids == ["RULE64_driver_name"], ids

    def test_empty_registry_fails(self, tmp_path):
        assert [h["rule_id"] for h in self._run(tmp_path, "")] == ["RULE64_registry_missing"]

    def test_real_repo_passes(self):
        from lint_rules.dtype_registry import check_rule64_dtype_registry, parse_registry
        rows, bad, _ = parse_registry(
            (REPO_ROOT / "Drivers" / "Levoit" / "VeSyncIntegration.groovy").read_text(encoding="utf-8"))
        assert rows and not bad
        assert check_rule64_dtype_registry(repo_root=REPO_ROOT, config={}) == []


# ---------------------------------------------------------------------------
# RULE65 — README manual-install library table == Drivers/Levoit/*Lib.groovy
# ---------------------------------------------------------------------------

class TestRule65ReadmeLibParity:
    def _run(self, tmp_path, table_rows, libs=("LevoitChildBase", "LevoitV2Air")):
        from lint_rules.readme_lib_parity import check_rule65_readme_lib_parity
        d = tmp_path / "Drivers" / "Levoit"
        d.mkdir(parents=True)
        for name in libs:
            (d / f"{name}Lib.groovy").write_text(
                f'library(\n    name: "{name}",\n    namespace: "level99"\n)\n', encoding="utf-8")
        (d / "LevoitDriver.groovy").write_text("metadata { }\n", encoding="utf-8")
        readme = ("## Manual install\n\n| Library file | `#include` name |\n|---|---|\n"
                  + "".join(f"| `{f}` | `{i}` |\n" for f, i in table_rows) + "\nStep 2\n")
        (tmp_path / "README.md").write_text(readme, encoding="utf-8")
        return check_rule65_readme_lib_parity(repo_root=tmp_path, config={})

    FULL = [("LevoitChildBaseLib.groovy", "level99.LevoitChildBase"),
            ("LevoitV2AirLib.groovy", "level99.LevoitV2Air")]

    def test_exact_table_passes(self, tmp_path):
        assert self._run(tmp_path, self.FULL) == []

    def test_missing_library_row_fails(self, tmp_path):
        """must-catch: the shipped gap, LevoitV2AirLib.groovy absent from the table."""
        hits = self._run(tmp_path, self.FULL[:1])
        assert [("LevoitV2AirLib.groovy" in h["title"], h["severity"]) for h in hits] == [(True, "FAIL")]

    def test_extra_row_and_wrong_include_fail(self, tmp_path):
        rows = [("LevoitChildBaseLib.groovy", "level99.LevoitChildBas"),
                ("LevoitV2AirLib.groovy", "level99.LevoitV2Air"),
                ("LevoitGhostLib.groovy", "level99.LevoitGhost")]
        titles = sorted(h["title"] for h in self._run(tmp_path, rows))
        assert len(titles) == 2 and any("LevoitGhostLib" in t for t in titles) \
            and any("level99.LevoitChildBas" in t for t in titles), titles

    def test_library_selected_by_declaration_not_file_name(self, tmp_path):
        """must-catch: a library file without the Lib suffix is still a library; must-not-catch: a
        *Lib.groovy that is not a library (no library( declaration) is not one."""
        from lint_rules.readme_lib_parity import check_rule65_readme_lib_parity
        self._run(tmp_path, self.FULL)
        d = tmp_path / "Drivers" / "Levoit"
        (d / "LevoitExtra.groovy").write_text('library(\n    name: "LevoitExtra"\n)\n', encoding="utf-8")
        (d / "LevoitNotALib.groovy").write_text("metadata { }\n", encoding="utf-8")
        (d / "LevoitDriverLib.groovy").write_text("// library( in a comment\nmetadata { }\n", encoding="utf-8")
        titles = [h["title"] for h in check_rule65_readme_lib_parity(repo_root=tmp_path, config={})]
        assert len(titles) == 1 and "LevoitExtra.groovy" in titles[0], titles

    def test_unreadable_library_name_fails(self, tmp_path):
        from lint_rules.readme_lib_parity import check_rule65_readme_lib_parity
        self._run(tmp_path, self.FULL)
        (tmp_path / "Drivers" / "Levoit" / "LevoitChildBaseLib.groovy").write_text(
            "library(\n    name: LevoitChildBase\n)\n", encoding="utf-8")
        titles = [h["title"] for h in check_rule65_readme_lib_parity(repo_root=tmp_path, config={})]
        assert any("cannot be read" in t for t in titles), titles

    def test_missing_table_fails(self, tmp_path):
        from lint_rules.readme_lib_parity import check_rule65_readme_lib_parity
        self._run(tmp_path, self.FULL)
        (tmp_path / "README.md").write_text("# no table\n", encoding="utf-8")
        hits = check_rule65_readme_lib_parity(repo_root=tmp_path, config={})
        assert [h["rule_id"] for h in hits] == ["RULE65_readme_lib_parity"]

    def test_real_repo_passes(self):
        from lint_rules.readme_lib_parity import check_rule65_readme_lib_parity
        assert check_rule65_readme_lib_parity(repo_root=REPO_ROOT, config={}) == []


# ---------------------------------------------------------------------------
# lint.py — repo-relative paths survive a mapped-drive / UNC spelling mismatch
# ---------------------------------------------------------------------------

class TestRepoRelativePaths:
    def test_same_spelling(self, tmp_path):
        from lint_rules._helpers import repo_relative
        assert repo_relative(tmp_path / "a" / "b.groovy", tmp_path) == "a/b.groovy"

    def test_different_spelling_of_the_same_directory(self, tmp_path):
        """A root spelled through a link (as Z:\\ is to \\\\server\\share on Windows) and a
        resolved file path: plain relative_to raises ValueError; repo_relative must not."""
        from lint_rules._helpers import repo_relative
        real = tmp_path / "real"
        (real / "Drivers").mkdir(parents=True)
        f = real / "Drivers" / "x.groovy"
        f.write_text("x", encoding="utf-8")
        link = tmp_path / "link"
        try:
            os.symlink(real, link, target_is_directory=True)
        except (OSError, NotImplementedError):
            # Windows without the symlink privilege: a directory junction needs none.
            if os.name != "nt" or subprocess.run(["cmd", "/c", "mklink", "/J", str(link), str(real)],
                                                 capture_output=True).returncode != 0:
                pytest.skip("cannot create a directory link here")
        with pytest.raises(ValueError):
            f.resolve().relative_to(link)
        assert repo_relative(f.resolve(), link) == "Drivers/x.groovy"
        assert repo_relative(link / "Drivers" / "x.groovy", real.resolve()) == "Drivers/x.groovy"

    def test_outside_the_repo_does_not_crash(self, tmp_path):
        from lint_rules._helpers import repo_relative
        (tmp_path / "repo").mkdir()
        other = tmp_path / "elsewhere.groovy"
        assert repo_relative(other, tmp_path / "repo") == other.as_posix()

    def test_lint_runs_from_a_linked_spelling_of_the_repo(self, tmp_path):
        """End to end: lint.py started through a link to the repo (as from Z:\\, which resolves
        to \\\\server\\share) must not crash. collect_files() resolves every scanned path; an
        unresolved repo root made every rule's relative_to raise ValueError."""
        import shutil
        real = tmp_path / "real"
        shutil.copytree(TESTS_DIR, real / "tests",
                        ignore=shutil.ignore_patterns("__pycache__", "lint_config.local.yaml", "*.pyc"))
        (real / "Drivers" / "Levoit").mkdir(parents=True)
        shutil.copy(REPO_ROOT / "Drivers" / "Levoit" / "LevoitCore200S.groovy", real / "Drivers" / "Levoit")
        link = tmp_path / "link"
        try:
            os.symlink(real, link, target_is_directory=True)
        except (OSError, NotImplementedError):
            if os.name != "nt" or subprocess.run(["cmd", "/c", "mklink", "/J", str(link), str(real)],
                                                 capture_output=True).returncode != 0:
                pytest.skip("cannot create a directory link here")
        proc = subprocess.run(
            [sys.executable, str(link / "tests" / "lint.py"), "--json",
             "--paths", str(link / "Drivers" / "Levoit" / "LevoitCore200S.groovy")],
            capture_output=True, text=True, encoding="utf-8", errors="replace", cwd=str(link))
        assert "Traceback" not in proc.stderr, proc.stderr[-2000:]
        out = json.loads(proc.stdout)
        assert out["files_scanned"] == 1
        # The repo root itself must be resolved, not only rescued by repo_relative's fallback:
        # many rules call path.relative_to(rel_base) directly, and with an unresolved root each of
        # them raises ValueError, which lint_file reports as LINT_RULE_ERROR.
        # (Repo-level rules may crash here for unrelated reasons: the copy is not a git repo.)
        crashed = [f["title"] for f in out["findings"]
                   if f["rule_id"] == "LINT_RULE_ERROR" and f["file"] != "(repo-level)"]
        assert crashed == [], crashed
        files = {f["file"] for f in out["findings"]}
        assert not any(":" in f or f.startswith(("/", "\\")) for f in files - {"(repo-level)", "(lint-config)"}), files
