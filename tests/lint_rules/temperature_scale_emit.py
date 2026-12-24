"""
temperature_scale_emit.py — RULE56: temperature must always be rendered in the hub's
configured scale via the shared LevoitChildBaseLib helpers (emitTemperature() for the
attribute, tempTileString() for the info-tile display string), never as an inline
hardcoded-unit literal.

THE BUG CLASS (C5) — a driver renders a temperature with a HARDCODED degree unit
(`°F`/`°C`) instead of deriving the unit from the hub's `location.temperatureScale`. Two
shapes have appeared, both under this one class:
  (1) the attribute-emit form —  ``device.sendEvent(name:"temperature", ..., unit:"°F")``
  (2) the info-tile string form — ``parts << "Temp: ${tf}°F"``
On a °C hub BOTH show a Fahrenheit number labelled °F (or a Fahrenheit number in a tile
whose sibling `temperature` attribute is correctly °C — they disagree). Form (2) is the
one that slipped past the original RULE56, which only matched the sendEvent form; this
rule is broadened to catch ANY hardcoded temperature-unit literal.

THE FIX — one sanctioned conversion, ``hubScaleTemp()`` in LevoitChildBaseLib, feeds both
``emitTemperature(raw)`` (attribute) and ``tempTileString(raw)`` (tile string). Every
TemperatureMeasurement driver calls those; no driver hardcodes a `°F`/`°C` unit. This
rule is the closed mechanism keeping the class from re-appearing: any hardcoded
temperature-unit literal in a driver's runtime code under Drivers/Levoit/ fails
``lint --strict``.

Scope:
  - Only ``.groovy`` files under ``Drivers/Levoit/``.
  - LevoitChildBaseLib.groovy is exempt by construction — it DEFINES hubScaleTemp() /
    emitTemperature() / tempTileString(), the single sanctioned home for the degree-unit
    literals. It is the one file allowed to carry them.

Detection — a single (comment-stripped) line that contains a hardcoded temperature-scale
unit literal: a degree sign (literal ``°`` glyph OR a ``\\u00B0`` escape) immediately
followed (optional whitespace) by ``F`` or ``C`` at a word boundary. Examples caught:
``unit:"°F"``, ``"Temp: ${tf}°F"``, ``unit:"\\u00B0C"``.

Deliberately NOT caught:
  - Comment lines (already comment-stripped before matching).
  - A bare degree sign with no F/C — e.g. ``"Vent: ${angle}°"`` (a real EverestAir vent-
    angle tile) — because the unit is not a temperature scale.
  - The sanctioned helper calls (``emitTemperature(raw)`` / ``"${tempTileString(raw)}"``)
    carry no degree-unit literal at all.
  - Metadata doc-string lines (``description:`` / ``documentationLink:`` / ``importUrl:``)
    that merely MENTION a scale in prose — those are documentation, not a runtime scale
    decision. (No current driver metadata contains one; the exclusion is defensive so a
    future "reports temperature in °F" description does not false-positive.)
"""

import re
from lint_rules._helpers import make_finding

DRIVER_DIR_FRAGMENT = "Drivers/Levoit/"

# The file that DEFINES the sanctioned hubScaleTemp/emitTemperature/tempTileString
# helpers — the only place a temperature degree-unit literal may live. Exempt by
# construction (not a stale config exemption).
SANCTIONED_EMITTER_FILE = "LevoitChildBaseLib.groovy"

# A hardcoded temperature-scale unit literal: a degree sign (literal ° glyph OR a
# ° escape) followed by F or C at a word boundary. The \b after [FC] means a bare
# degree sign (`°"` in a vent-angle tile) never matches, and `°Fahrenheit`-style prose
# is excluded too. Optional whitespace covers `° F` / `° C` spacing.
DEGREE_TEMP_UNIT_RE = re.compile(r'(?:°|\\u00[bB]0)\s*[FC]\b')

# Metadata doc-string lines whose degree literal (if any) is documentation prose, not a
# runtime scale decision — a `°F`/`°C` here is never the C5 bug. Precise: the metadata
# key immediately followed by a quoted string.
METADATA_DOCSTRING_RE = re.compile(
    r'\b(?:description|documentationLink|importUrl)\s*:\s*["\']'
)


def check_rule56_temperature_scale_emit(
    path, raw_lines, cleaned_lines, raw_text, config, rel_base
):
    """
    RULE56: flag any hardcoded temperature-scale unit literal (°F/°C) in a driver's
    runtime code under Drivers/Levoit/*.groovy — direct the author to the shared
    emitTemperature() / tempTileString() helpers (hub-scale via hubScaleTemp()).
    """
    findings = []

    if path.suffix != '.groovy':
        return findings

    path_str = str(path).replace('\\', '/')
    if DRIVER_DIR_FRAGMENT not in path_str:
        return findings

    # The helpers' home file is the one sanctioned temperature-unit carrier — exempt.
    if path.name == SANCTIONED_EMITTER_FILE:
        return findings

    file_rel = str(path.relative_to(rel_base)).replace('\\', '/')

    for idx, line_clean in enumerate(cleaned_lines):
        if not DEGREE_TEMP_UNIT_RE.search(line_clean):
            continue
        # A degree unit inside a metadata doc-string is documentation prose, not a
        # runtime scale decision — never the C5 bug.
        if METADATA_DOCSTRING_RE.search(line_clean):
            continue
        findings.append(make_finding(
            severity='FAIL',
            rule_id='RULE56_temperature_scale_emit',
            title=(
                'Hardcoded temperature unit (°F/°C) — render temperature through the '
                'shared emitTemperature() / tempTileString() helpers instead'
            ),
            file_rel=file_rel,
            lineno=idx + 1,
            raw_lines=raw_lines,
            why=(
                'The VeSync API reports temperature as "F × 10"; both the temperature '
                'attribute AND any info-tile temperature string must be rendered in the '
                'hub\'s configured scale (location.temperatureScale) with the matching '
                'unit. A hardcoded unit:"°F" attribute emit OR a hardcoded "Temp: '
                '${x}°F" tile string is the C5 hardcoded-scale bug class — on a °C hub it '
                'shows a Fahrenheit number, disagreeing with the (correctly hub-scaled) '
                'temperature attribute. hubScaleTemp() is the single sanctioned '
                'conversion; emitTemperature()/tempTileString() its only callers.'
            ),
            fix=(
                'For an attribute emit: replace the inline conversion + hardcoded-unit '
                'sendEvent with `emitTemperature(<raw F×10>)`. For an info-tile string: '
                'replace `"Temp: ${raw/10.0f}°F"` with `"Temp: '
                '${tempTileString(<raw F×10>)}"`. Both live in LevoitChildBaseLib and '
                'keep your existing null/zero presence guard around the call.'
            ),
        ))

    return findings


ALL_RULES = [check_rule56_temperature_scale_emit]
