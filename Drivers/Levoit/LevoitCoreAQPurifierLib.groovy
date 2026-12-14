/*
 * MIT License
 *
 * Copyright (c) Niklas Gustafsson
 * Portions copyright (c) 2026 Dan Cox (level99/Hubitat-VeSync community fork)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND.
 */

library(
    name: "LevoitCoreAQPurifier",
    namespace: "level99",
    author: "Dan Cox (level99) — extracted from NiklasGustafsson upstream",
    description: "AQ-only update() + update(status, nightLight) methods for Levoit Core 300S/400S/600S air purifiers. Core 200S is excluded (Bucket C1 — own inline versions per Phase 1 audit of Task #142).",
    documentationLink: "https://github.com/level99/Hubitat-VeSync",
    importUrl: "https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/Drivers/Levoit/LevoitCoreAQPurifierLib.groovy"
)

// Library contract:
//   REQUIRES: #include level99.LevoitDiagnostics  (provides recordError)
//   REQUIRES: #include level99.LevoitChildBase    (provides logDebug/logError/ensureDebugWatchdog/seedPrefs/requireNonEmptyEnum/safeIntArg)
//   REQUIRES: #include level99.LevoitCorePurifier (provides checkHttpResponse/handleEvent/handleMode)
//   REQUIRES: host driver provides `def mapIntegerToSpeed(level)` returning a String speed name
//   REQUIRES: host driver provides `def getAutoModes()` returning a List of valid auto-preference
//             mode names. The list MUST match the host's `setAutoMode` command-constraint enum
//             (e.g. ["default","quiet","efficient"] for 300S/400S; add "eco" for 600S). setAutoMode
//             consumes it to reject invalid input BEFORE waking an off device (BP24 invariant).
//   PROVIDES: update() (0-arg self-fetch), update(status, nightLight) (2-arg poll dispatcher),
//             setAutoMode(mode), setAutoMode(mode, roomSize), handleAutoMode(mode),
//             handleAutoMode(mode, size), updateAQIandFilter(String, filter)

// Bucket A5 (#142 Phase 2b-amended): byte-identical 0-arg self-fetch across 300S/400S/600S.
// Issues getPurifierStatus bypassV2 request, validates the response envelope, and
// dispatches to the 2-arg update(status, nightLight) below. Core 200S has its own
// inline version (Bucket C — fetches the night-light child and threads it through).
def update() {

    logDebug "update()"

    def result = null

    parent.sendBypassRequest(device,  [
                "method": "getPurifierStatus",
                "source": "APP",
                "data": [:]
            ]) { resp ->
			if (checkHttpResponse("update", resp))
			{
                // Type-guard: a non-JSON error body makes resp.data a String, and the bare
                // resp.data.result read would throw MissingPropertyException. Non-Map -> null
                // -> the status == null branch reports a clean failure (no stack-trace crash).
                def status = (resp?.data instanceof Map) ? resp.data.result : null
                if (status == null) {
                    logError "No status returned from getPurifierStatus: ${resp?.hasProperty('msg') ? resp.msg : ''}"
                    recordError("No status returned from getPurifierStatus", [method:"update"])
                } else
                    result = update(status, null)
			}
		}
    return result
}

// Bucket A6 (#142 Phase 2b-amended): byte-identical poll-data dispatcher across 300S/400S/600S.
// The nightLight parameter is unused on the AQ-trio (all three callers pass null from
// the 0-arg update() above); kept for BP1 3-signature uniformity. Core 200S has its
// own inline version (Bucket C1 — uses device.sendEvent directly, has inline filter-life
// logic, propagates state to its sibling night-light child).
//
// Calls into host driver for: mapIntegerToSpeed (per-driver — Bucket B1, Phase 2c).
// Calls into LevoitChildBase lib for: ensureDebugWatchdog (BP16), seedPrefs (BP12).
// Calls into LevoitCorePurifier lib for: checkHttpResponse, handleEvent, updateAQIandFilter.
def update(status, nightLight)
{
    ensureDebugWatchdog()
    logDebug "update(status, nightLight)"
    seedPrefs()

    logDebug status

    // A middle-wrapped/degenerate envelope ({code:0, result:{code:<err>, result:null}}) leaves
    // status non-null but status.result null; the bare status.result.level read below would NPE
    // once per poll. Guard at entry and report the clean "No status" path instead of crashing.
    if (status?.result == null) {
        logError "No status returned from getPurifierStatus"
        recordError("No status returned from getPurifierStatus", [method:"update"])
        return
    }

    def speed = mapIntegerToSpeed(status.result.level)
    def mode = status.result.mode
    def auto_mode = status?.result?.configuration?.auto_preference?.type
    def room_size = status?.result?.configuration?.auto_preference?.room_size

    // Normalize enabled defensively without ever throwing via the shared asBool() helper:
    // Boolean -> as-is; Number 1 -> true (2 -> false); String "true"/"1"/"on"/"yes" -> true;
    // anything else -> false. Avoids `as Integer` (which throws NumberFormatException on a
    // String like "false" and would abort the whole status parse).
    def enabledRaw = status.result.enabled
    boolean enabled = asBool(enabledRaw)

    // emitSwitchState also syncs state.lastSwitchSet, which toggle() reads (RULE54).
    emitSwitchState(enabled)
    if (state.mode == null || mode != state.mode)
        handleEvent("mode",   status.result.mode)
    // auto_preference.type is absent (null) on devices/modes without an auto preference, so a
    // `state.auto_mode == null` first-emit clause (as the mode gate above uses, where mode is
    // always non-null) would never latch off here — it would re-emit a null auto_mode every
    // poll. Gate on an actual change only: both-null is equal, so the null steady state stays
    // silent while the first real value and genuine changes still emit.
    if (auto_mode != state.auto_mode)
        handleEvent("auto_mode", auto_mode)

    // state.mode must be set BEFORE switch evaluates — see Core 200S line 336/355 for canonical ordering
    state.speed = speed
    state.mode = status.result.mode
    state.auto_mode = auto_mode
    state.room_size = room_size

    // BP#6: when the device is off, speed reports "off" regardless of last-set mode/level.
    // The API keeps mode=manual/auto/sleep even when enabled:false, so without this gate the
    // speed tile would show a non-off value (e.g. "medium") on a powered-off device.
    if (!enabled) {
        handleEvent("speed", "off")
    } else {
        switch(state.mode)
        {
            case "manual":
                handleEvent("speed",  speed)
                break;
            case "auto":
                handleEvent("speed",  "auto")
                break;
            case "sleep":
                handleEvent("speed",  "on")
                break;
        }
    }

    // New v2.3 fields: child_lock, display, timer, pm25, airQualityIndex
    if (status.result?.child_lock != null)
        handleEvent("childLock", asBool(status.result.child_lock) ? "on" : "off")   // A2: robust 0/1/bool/"false" coercion
    if (status.result?.display != null)
        handleEvent("display", asBool(status.result.display) ? "on" : "off")         // A2: robust coercion
    if (status.result?.extension?.timer_remain != null)
        handleEvent("timerRemain", status.result.extension.timer_remain as Integer)
    if (status.result?.air_quality_value != null)
        handleEvent("pm25", status.result.air_quality_value as Integer)
    if (status.result?.air_quality != null)
        handleEvent("airQualityIndex", status.result.air_quality as Integer)

    if (status.result?.air_quality_value != null)
        updateAQIandFilter(status.result.air_quality_value.toString(), status.result.filter_life)
}

// ---- AQ-group 7 — auto-mode commands + AQI/filter parsing, called by 300S/400S/600S only ----
// (Relocated from LevoitCorePurifier in Phase 2b-cleanup: Core 200S has no AQ sensor and never
// references any of these methods. Living here — a lib 200S does NOT #include — removes them from
// 200S's method surface, so the prior typeName-based 200S runtime guard in setAutoMode is no longer
// needed and has been dropped.)

def setAutoMode(mode) {
    // Re-use last-set value so the device keeps its prior room-size calibration.
    // Fall back to 800 (pyvesync VeSyncAirBypass canonical default) when no prior
    // value exists, so the device doesn't receive an unrealistic sentinel.
    setAutoMode(mode, state.room_size ?: 800);
}

// BP24: SHOULD-ON — asking an off device to switch to auto mode auto-turns it on (matches
//   setMode / speed setters; pyvesync set_mode has no power gate). ensureSwitchOn() runs AFTER
//   validation so invalid input cannot wake an off device.
def setAutoMode(mode, roomSize) {
    if (!requireNonEmptyEnum(mode, "setAutoMode")) return
    // Reject invalid auto-mode BEFORE ensureSwitchOn so garbage input cannot wake an off device
    // (BP24 invariant — invalid input must not turn a device on). getAutoModes() is the host's
    // authoritative per-model enum, identical to the setAutoMode command-constraint list.
    String m = (mode as String).trim().toLowerCase()
    List allowed = getAutoModes()
    if (!(m in allowed)) {
        logWarn "setAutoMode: invalid mode '${m}' -- must be one of: ${allowed.join(', ')}; ignoring"
        return
    }
    // BP26: safe integer coercion — Rule Machine passes "" or null for blank numeric slots.
    // Nested safeIntArg: the inner call guards the fallback expression itself.
    // An unguarded `(state.room_size ?: 800) as Integer` cast can throw NumberFormatException
    // if state.room_size holds a non-numeric String written raw from the VeSync API response.
    // safeIntArg's try/catch cannot protect the fallback expression if it throws before the call
    // — nesting avoids the unguarded cast entirely.
    // Fallback chain: roomSize → state.room_size (safeIntArg-guarded) → 800 (literal, always safe).
    Integer sz = safeIntArg(roomSize, safeIntArg(state.room_size, 800))
    // Floor: room_size must be ≥1 (negative values from e.g. safeIntArg("-50"→-50 on valid-but-
    // negative RM input would self-poison state and send an invalid API value on every blank call).
    // Max clamp deferred: no authoritative upper bound confirmed from pyvesync or VeSync API docs.
    sz = Math.max(1, sz)

    logDebug "setAutoMode(${m}, ${sz})"

    // SHOULD-ON: turn the device on if off BEFORE issuing the mode change, so an auto request
    // from an off device powers it on (matches setMode / speed setters). Validation above already
    // ran, so invalid input never reaches here.
    ensureSwitchOn()

    // Two independent cloud writes: the auto-preference (type/room_size) and the mode switch to
    // "auto". Commit each piece of state only when its corresponding write succeeded, so a partial
    // failure (e.g. the preference write goes through but the mode write fails, or vice-versa) does
    // not leave state-vs-reality mismatched. The next poll owns reconciliation of any uncommitted leg.
    // The preference write always carries room_size, as pyvesync set_auto_preference does
    // ({type, room_size} for every type); the cloud uses it for the efficient type.
    boolean prefOk = handleAutoMode(m, sz)
    // Each leg's helper decides success with httpOk (VeSync's result codes, not just the HTTP status)
    // and reports its own failure via reportWriteError (ERROR + recordError): setAutoMode is SHOULD-ON
    // (ensureSwitchOn above), so a device-off refusal on either leg is a genuine failure (BP29).
    if (prefOk) {
        state.auto_mode = m;
        state.room_size = sz;
        handleEvent("auto_mode", m)
    }

    boolean modeOk = handleMode("auto", "Auto mode write failed: ${m}", [method:"setAutoMode"]);
    if (modeOk) {
        state.mode = "auto";
        handleEvent("mode", "auto")
        handleEvent("speed",  "auto")
        // The device is now in auto (this write bypasses setMode's dedup): a manual mode or speed
        // write recorded before it is no longer in place, so the next identical one must be sent.
        clearDuplicateWriteUnless("mode", "auto")
        clearDuplicateWriteUnless("speed", "auto")
    }
}

// setAutoPreference writes: success needs httpOk() (HTTP status AND VeSync's result codes), same as
// the CorePurifier write helpers. Only setAutoMode (SHOULD-ON) calls these, so a failure — device-off
// included — is reported via reportWriteError.
// Both forms send room_size (pyvesync set_auto_preference always does); the 1-arg form uses the
// last known room size, else 800 (pyvesync's default).
def handleAutoMode(mode) {
    return handleAutoMode(mode, safeIntArg(state.room_size, 800))
}

def handleAutoMode(mode, size) {
    return writeAutoPreference([ "type": mode, "room_size": size ], mode)
}

private boolean writeAutoPreference(Map data, mode) {
    def resp = hubBypass("setAutoPreference", data, "handleAutoMode(${mode})")
    if (httpOk(resp)) {
        logDebug "Set auto preference"
        return true
    }
    reportWriteError("Auto preference write failed: ${mode}", [method:"setAutoMode"])
    return false
}

private void updateAQIandFilter(String val, filter) {

    logDebug "updateAQI(${val})"

    //
    // Conversions based on https://en.wikipedia.org/wiki/Air_quality_index
    //
    BigDecimal pm = val.toBigDecimal();

    BigDecimal aqi;

    if (state.prevPM == null || state.prevPM != pm || state.prevFilter == null || state.prevFilter != filter) {

        state.prevPM = pm;
        state.prevFilter = filter;

        // US-AQI from PM2.5 via the shared EPA breakpoint ladder (LevoitChildBase.usAqiFromPm25).
        // Extracted from the former inline ladder here so EverestAir + Sprout Air emit the SAME
        // airQuality US-AQI semantics; output is byte-identical to the prior convertRange ladder.
        aqi = usAqiFromPm25(pm);

        handleEvent("aqi", aqi);
        // `airQuality` is the conventional US-AQI (0-500) NUMBER for Rule Machine / dashboard /
        // voice. The AirQuality capability's `airQualityIndex` (Levoit 1-4 categorical level) is
        // emitted by the per-driver applyStatus before this method runs; aqi == airQuality here.
        handleEvent("airQuality", aqi);

        String danger;
        String color;

        if      (aqi <  51) { danger = "Good";                           color = "00e400"; }
        else if (aqi < 101) { danger = "Moderate";                       color = "fff300"; }
        else if (aqi < 151) { danger = "Unhealthy for Sensitive Groups"; color = "f18b00"; }
        else if (aqi < 201) { danger = "Unhealthy";                      color = "e53210"; }
        else if (aqi < 301) { danger = "Very Unhealthy";                 color = "b567a4"; }
        else if (aqi < 401) { danger = "Hazardous";                      color = "7e0023"; }
        else {                danger = "Hazardous";                      color = "7e0023"; }

        if (state.lastAqiDanger != danger) logInfo "Air quality: ${danger}"
        state.lastAqiDanger = danger

        handleEvent("aqiColor", color)
        handleEvent("aqiDanger", danger)

        // Filter life threshold alerts
        if (filter != null) {
            Integer flInt = filter as Integer
            Integer lastFl = state.lastFilterLife as Integer
            if (lastFl == null || lastFl >= 20) {
                if (flInt < 10) logInfo "Filter life critically low at ${flInt}%"
                else if (flInt < 20) logInfo "Filter life at ${flInt}% — consider replacement"
            } else if (lastFl >= 10 && flInt < 10) {
                logInfo "Filter life critically low at ${flInt}%"
            }
            state.lastFilterLife = flInt
        }

        def html = "AQI: ${aqi}<br>PM2.5: ${pm} &micro;g/m&sup3;<br>Filter: ${filter}%"

        handleEvent("info", html)
        handleEvent("filter", filter)
    }
}
