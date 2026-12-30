/*
 * MIT License
 *
 * Copyright (c) 2026 Dan Cox (level99/Hubitat-VeSync community fork)
 * Built atop the VeSyncIntegration parent framework by Niklas Gustafsson.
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

/*
 *  Levoit OasisMist 450S Humidifier (LUH-O451S-WUS / LUH-O601S-WUS) — Hubitat driver
 *
 *  Targets:    OasisMist 450S US, LUH-O451S-WUS, LUH-O451S-WUSR,
 *              LUH-O451S-WEU (EU 4.5L, RGB nightlight -- see CROSS-CHECK below),
 *              LUH-O601S-WUS, LUH-O601S-KUS (all map to VeSyncHumid200300S class)
 *  Marketing:  Levoit OasisMist 450S Smart Humidifier (US/EU), OasisMist 4.5L Series
 *  Reference:  pyvesync VeSyncHumid200300S + LUH-O451S-WUS.yaml fixture
 *              device_map.py line ~700 -- HumidifierMap entry confirms dev_types
 *              https://github.com/webdjoe/pyvesync
 *              pyvesync RGBNightlightColor (PR #502, merged upstream 2026-07-11; color math verified 2026-09-19)
 *
 *  CROSS-CHECK [pyvesync device_map.py line ~700 / ST+HB cross-check finding #11]:
 *    Decision: all 5 model codes (LUH-O451S-WUS, LUH-O451S-WUSR, LUH-O451S-WEU,
 *      LUH-O601S-WUS, LUH-O601S-KUS) route to this single driver.
 *    Rationale: pyvesync groups all five under the same HumidifierMap entry (class
 *      VeSyncHumid200300S); the HA core has no LUH-O601S-specific code paths; ST+HB
 *      cross-check finding #11 noted no behavioral divergence between 450 and 600 series
 *      in community reports. LUH-O451S-WEU adds RGB nightlight hardware; all others
 *      share the same API behavior. Single-driver, runtime-gated RGB code (Task 7).
 *    Source: https://github.com/webdjoe/pyvesync/blob/master/src/pyvesync/device_map.py
 *      (HumidifierMap LUH-O451S-WUS/WUSR + LUH-O601S-WUS/KUS entry, line ~700);
 *      ST+HB cross-check finding #11 (2026-04-26);
 *      pyvesync PR #502 (LUH-O451S-WEU RGB nightlight, 2026-01).
 *    Refutation: community user with LUH-O601S reports field-name divergence or a
 *      capability the 450S driver doesn't support --> split into a separate driver file
 *      (remember: driver name change = Bug Pattern #9, so use a new driver name).
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-12-13: v2.11 RGB nightlight (WEU): applyStatus now stores the reported color, brightness
 *                      and colorMode (outside the 180 s stale window), so setNightlightSwitch/setHue/
 *                      setSaturation send the light's current color instead of the last one the
 *                      driver set. setNightlightSwitch resends the reported colorMode (white/color/
 *                      flow/marquee); color picks send "color". Default brightness 40 (was 100).
 *                      Hue is stored at full precision, so setSaturation no longer drifts it.
 *    2026-04-29: v2.4  Phase 5 — captureDiagnostics + error ring-buffer via LevoitDiagnosticsLib.
 *    2026-04-27: v2.2  RGB nightlight support for LUH-O451S-WEU (EU variant only).
 *                      Ships as [PREVIEW] pending live-hardware validation. Based on
 *                      pyvesync PR #502 (OPEN/CHANGES_REQUESTED when v2.2 shipped; since merged upstream 2026-07-11).
 *                      Implementation: capability "ColorControl" declared in metadata
 *                      (visible to all variants -- Hubitat limitation); all RGB code
 *                      gated at runtime on state.deviceType == "LUH-O451S-WEU".
 *                      Non-WEU users: RGB commands no-op with INFO log. New custom
 *                      command setNightlightSwitch(on/off) + standard setColor/setHue/
 *                      setSaturation for color control. See CROSS-CHECK block below.
 *    2026-04-26: v2.0  Community fork initial release (Dan Cox). Built from canonical
 *                      pyvesync payloads (LUH-O451S-WUS.yaml + call_json_humidifiers.py
 *                      + device_map.py + HA issue #138004 warm-mist/mode findings).
 *                      Extends Classic 300S (same VeSyncHumid200300S class) with:
 *                      warm-mist control (setWarmMistLevel 0-3, 0=off), 3-mode enum
 *                      (auto/sleep/manual). NO nightlight (hardware does not have it).
 *                      Features: WARM_MIST, AUTO_STOP. Target humidity range 40-80%
 *                      (device firmware limit; pyvesync issue #296). 'humidity' mode
 *                      intentionally excluded: device universally rejects it with API
 *                      error 11000000 (pyvesync issue #295; HA bonus finding #a refuted).
 *                      Warm-mist level=0 sets warmMistEnabled=off (corrects pyvesync bug
 *                      in VeSyncHumid200300S.set_warm_level -- LV600S class has the
 *                      correct logic; we mirror that). All 4 LUH-O451S/O601S model
 *                      codes route to this driver per device_map.py grouping.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitHumidifier

// CROSS-CHECK [pyvesync PR #502 / RGB nightlight for LUH-O451S-WEU]:
//   Status: the RGB nightlight color math (pyvesync RGBNightlightColor, PR #502) is now
//     MERGED upstream; the color math here was reconciled against the merged
//     colors.py and verified matching on 2026-09-19. Still ships as "preview" pending
//     live-hardware validation of the WEU setLightStatus payload on a real device.
//   Model scope: Only LUH-O451S-WEU has RGB nightlight hardware. All other model codes
//     (WUS, WUSR, O601S-WUS, O601S-KUS) have no RGB hardware. All RGB code gated at
//     runtime on state.deviceType == "LUH-O451S-WEU" (set by parent routing in Task 6).
//   Capability declaration: capability "ColorControl" is declared in metadata (visible to
//     ALL variants). This is a Hubitat limitation -- capabilities are static at compile
//     time, not per-device-instance. Non-WEU users see ColorControl commands on their
//     device page; those commands no-op with an INFO log ("RGB nightlight not supported
//     on this hardware variant; ignoring command"). This is the least-bad tradeoff
//     (alternative: a separate LevoitOasisMist450S_WEU.groovy, which the user explicitly
//     declined due to Bug Pattern #9 risk and driver-name proliferation).
//   Payload: setLightStatus {action, brightness, red, green, blue, colorMode, speed:0,
//     colorSliderLocation}. RGB is HSV-brightness-adjusted (V = brightness/100, H+S from
//     raw color). colorSliderLocation is nearest-point on 8-color gradient (0-100).
//   180-second stale-data gate: after each RGB write, state.rgbNightlightSetTime is set
//     to now(). applyStatus suppresses RGB attribute and stored-color updates within 180s
//     of last write to prevent stale poll data overwriting a just-sent command. Outside
//     that window it stores the reported color, brightness and colorMode in state, which
//     every later write reads back (pyvesync does the same).
//   colorSliderLocation gradient source: pyvesync RGBNightlightColor.GRADIENT (PR #502,
//     merged upstream; verified 2026-09-19). 8 anchor colors, in order; positions are
//     DERIVED as i*(100/7) (~0,14,29,43,57,71,86,100), not stored per-anchor. The slider
//     value is the nearest point projected along the polyline (interpolates between anchors):
//       (252,50,0) Red        (255,171,2) Orange    (181,255,0) YellowGreen  (2,255,120) Green
//       (3,200,254) Cyan      (0,40,255) Blue        (220,0,255) Purple       (254,0,60) Pink
//   Source: https://github.com/webdjoe/pyvesync/pull/502
//   Refutation: EU community user reports incorrect color rendering, wrong brightness,
//     or device rejecting setLightStatus payload --> update per their captured response.

// CROSS-CHECK [pyvesync issue #295 / HA bonus finding #a (refuted)]:
//   Decision: 'humidity' mode is intentionally NOT exposed in setMode for the OasisMist 450S.
//   Rationale: pyvesync issue #295 documents that the OasisMist 450S US firmware returns API
//     error code 11000000 ("Mode value invalid!") when sent setHumidityMode{mode:'humidity'}.
//     The HA bonus finding #a claimed firmware-variant-dependent acceptance, but this was
//     refuted by user-reported API captures showing universal rejection across US model codes.
//     Only auto/sleep/manual are accepted.
//   Source: https://github.com/webdjoe/pyvesync/issues/295 (pyvesync issue #295);
//     HA vesync integration cross-check bonus finding #a (2026-04-26).
//   Refutation: community user with LUH-O451S-WUS confirms 'humidity' mode works on their
//     firmware --> re-add as optional mode with a note about firmware version dependency.

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit OasisMist 450S Humidifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.2] Levoit OasisMist 450S/600S US+EU (LUH-O451S-WUS/-WUSR/-WEU, LUH-O601S-WUS/-KUS) — mist 1-9, warm mist 0-3, target humidity 40-80%, auto/sleep/manual modes, auto-stop, display; LUH-O451S-WEU (EU) adds RGB nightlight (ColorControl); canonical pyvesync payloads; RGB based on pyvesync's merged RGBNightlightColor logic",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "RelativeHumidityMeasurement"    // current ambient humidity
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"
        // ColorControl: declared for ALL variants (Hubitat limitation -- capabilities are
        // static). Commands gate at runtime on state.deviceType == "LUH-O451S-WEU".
        // Non-WEU users see these commands but they no-op with an INFO log.
        capability "ColorControl"                   // setColor, setHue, setSaturation; hue, saturation, color, colorMode attributes

        attribute "mode",                "string"   // auto | sleep | manual
        attribute "mistLevel",           "number"   // 0-9 (0 = inactive)
        // CROSS-CHECK: 40-80% range (NOT 30-80%) -- firmware limit per pyvesync issue #296 +
        //   homebridge-levoit-humidifiers minHumidityLevel:40 confirmation. See setHumidity().
        attribute "targetHumidity",      "number"   // 40-80 % (firmware limit; pyvesync issue #296)
        attribute "waterLacks",          "string"   // yes | no
        attribute "warmMistLevel",       "number"   // 0-3 (0 = warm mist off)
        attribute "warmMistEnabled",     "string"   // on | off  (NOTE: level=0 -> off, 1-3 -> on)
        attribute "displayOn",           "string"   // on | off
        attribute "autoStopEnabled",     "string"   // on | off
        attribute "autoStopReached",     "string"   // yes | no
        attribute "humidityHigh",        "string"   // yes | no
        attribute "info",                "string"   // HTML summary for dashboard tiles
        // RGB nightlight (LUH-O451S-WEU only -- runtime-gated; see CROSS-CHECK above)
        attribute "nightlightSwitch",     "string"  // on | off
        attribute "nightlightBrightness", "number"  // 40-100

        // setMode: 3 valid modes. 'humidity' is excluded -- device firmware universally
        // rejects it with API error 11000000 (pyvesync issue #295; HA finding #a refuted).
        command "setMode",               [[name:"Mode*",    type:"ENUM",   constraints:["auto","sleep","manual"]]]
        command "setMistLevel",          [[name:"Level*",   type:"NUMBER", description:"1-9"]]
        command "setHumidity",           [[name:"Percent*", type:"NUMBER", description:"40-80"]]
        command "setWarmMistLevel",      [[name:"Level*",   type:"NUMBER", description:"0-3 (0=off)"]]
        command "setDisplay",            [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        command "setAutoStop",           [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        command "toggle"
        // RGB nightlight (LUH-O451S-WEU only -- runtime-gated). Standard ColorControl
        // setColor/setHue/setSaturation come from capability declaration above.
        command "setNightlightSwitch",   [[name:"value*",   type:"ENUM",   constraints:["on","off"]]]

        // CROSS-CHECK [pyvesync issue #500 / counter-evidence from second WUSR owner]:
        //   Decision (v2.1): OasisMist 450S WUSR has NO nightlight hardware (no attribute declared,
        //     no setNightLight command). This matches the majority of community reports.
        //   Disputed claim: pyvesync issue #500 (single reporter, LUH-O451S-WUSR) alleges the
        //     device accepts setNightLightBrightness. Counter-evidence: a second WUSR owner reports
        //     no nightlight hardware whatsoever; probe results on that device are expected to
        //     produce inner code != 0 (device rejection). The pyvesync issue is "awaiting info"
        //     since 2026-01-18 with no API capture from the original reporter.
        //   Action: probeNightLight() gathers actionable data from the community. One call,
        //     always-INFO output (not gated by debugOutput), designed to be posted to the
        //     pyvesync #500 thread as evidence. If enough WUSR owners report inner code 0,
        //     a nightlight attribute + setNightLight command will be added in v2.3.
        //   Source: https://github.com/webdjoe/pyvesync/issues/500
        //   Refutation path: paste probe output in issue #500 or the Hubitat community thread.
        command "probeNightLight"

        attribute "diagnostics", "string"
        // "true" | "false" — parent marks "false" after 3 self-heal attempts fail; flips back to "true" on first successful poll (BP21)
        attribute "online", "string"
        command "captureDiagnostics"
    }

    preferences {
        input "descriptionTextEnable", "bool", title: "Enable descriptive (info-level) logging?", defaultValue: true
        input "debugOutput",           "bool", title: "Enable debug logging?",                    defaultValue: false
    }
}

// Lifecycle, refresh, toggle, update (0/1/2-arg), hubBypass, httpOk
// are provided by #include level99.LevoitHumidifier (LevoitHumidifierLib.groovy).
// NOTE: lib updated() clears state except the keys preservedStateKeys() lists (the stored RGB
//   nightlight). state.firmwareVariant and state.rgbNightlightSetTime are cleared, so firmware
//   re-detection and the 180s stale-data gate reset both happen automatically on updated().

// ---------- Power ----------
// Power on/off provided by #include level99.LevoitHumidifier; payload supplied via this hook.
// Humidifier switch payload: {enabled: bool, id: 0}
// NOT purifier shape {powerSwitch: int, switchIdx: 0}
Map powerPayload(boolean on){ [enabled: on, id: 0] }
// LevoitHumidifier hook: state keys kept across Save Preferences (updated() clears the rest).
// The stored RGB nightlight (WEU) color, level, mode, animation speed and slider position, which
// every nightlight write resends; losing them would make the next toggle change the light.
List preservedStateKeys(){ NIGHTLIGHT_STATE_KEYS }
// LevoitHumidifier hook after a successful power write: nothing else changes with power here.
void afterPowerWrite(boolean on){ }
@groovy.transform.Field static final List NIGHTLIGHT_STATE_KEYS = [
    "nightlightHue", "nightlightSaturation", "nightlightBrightness", "nightlightColorMode",
    "nightlightSpeed", "nightlightSliderLocation"]


// ---------- Mode ----------
// CROSS-CHECK [pyvesync issue #295 / HA bonus finding #a (refuted) / pyvesync issue #500 context]:
//   v2.1 decision: three valid modes only (auto, sleep, manual). 'humidity' excluded as a
//     user-settable mode because pyvesync issue #295 documents device firmware returning API
//     error 11000000 ("Mode value invalid!") when sent {mode:"humidity"} on US models.
//   v2.2 revision: the pyvesync #500 report creates uncertainty about WUSR firmware variation.
//     Some WEU/WEUR firmware variants may accept "humidity" as the auto-mode payload (same
//     pattern as LV600S PR #505). To handle this transparently, the write path uses the
//     try-canonical-then-fallback pattern with fingerprint cache:
//       - Default: try "auto" (canonical US fixture). Cache as "std" on success.
//       - If rejected: try "humidity" ONCE. Cache as "alt" on success.
//       - Both rejected: logError (no silent failure).
//     state.firmwareVariant caches the result so subsequent calls go direct without retry.
//     state.firmwareVariant is cleared in updated() so firmware updates are re-detected.
//   Read-path: normalize "auto", "autoPro", "humidity" -> "auto" user-facing attribute.
//   Note: we still do NOT expose "humidity" as a user-settable mode via the command definition
//     because all three firmware values mean "auto" from the user's perspective.
//   Source: https://github.com/webdjoe/pyvesync/issues/295 (issue #295, universal US rejection);
//     https://github.com/webdjoe/pyvesync/issues/500 (issue #500, WUSR nightlight/behavior query).
// payload: {mode: <value>} -- NOT {workMode: <value>} (Superior 6000S style)
// BP24: SHOULD-ON — asking an off device to change mode auto-turns it on (ensureSwitchOn below,
//   after validation). Matches speed/level setters; pyvesync set_mode has no power gate.
def setMode(mode){
    logDebug "setMode(${mode})"
    if (!requireNonEmptyEnum(mode, "setMode")) return
    String m = (mode as String).trim().toLowerCase()
    // Validate BEFORE ensureSwitchOn() so invalid input does not auto-turn on an off device.
    if (!(m in ["auto","sleep","manual"])) { logError "Invalid mode: ${m} -- must be one of: auto, sleep, manual"; recordError("Invalid mode: ${m}", [method:"setHumidityMode"]); return }
    ensureSwitchOn()
    // BP30 Layer 3: drop an identical mode write issued within the storm dedup window. An
    // out-of-window re-request always fires, so a drifted cloud state stays correctable from
    // Hubitat (see isDuplicateWrite). The turningOn/powerOnPending guard keeps an in-flight
    // power-on's establishment write from being suppressed. Layers 1+2 are the primary storm fix.
    if (stormDuplicate("mode", m, "setMode")) return false
    if (m == "auto") {
        // Multi-firmware try-canonical-then-fallback with cache
        String preferred = (state.firmwareVariant == "alt") ? "humidity" : "auto"
        // B1 fail-safe: the delegated setter's false can mean a genuine failure OR its own dedup-suppress; clearing the outer slot on either is harmless (inner write stays deduped -> no extra cloud write).
        if (!sendModeRequest(preferred, "auto", false)) clearDuplicateWrite("mode")   // A1-delegation: failed mode-delegate must not block retry
    } else {
        // sleep and manual: no known firmware variant issue -- send directly
        def resp = hubBypass("setHumidityMode", [mode: m], "setHumidityMode(${m})")
        if (httpOk(resp)) {
            state.mode = m
            device.sendEvent(name:"mode", value: m)
            logInfo "Mode: ${m}"
        } else {
            clearDuplicateWrite("mode")   // B1: failed write must not suppress an immediate retry
            reportWriteError("Mode write failed: ${m}", [method:"setHumidityMode"])
        }
    }
}

// sendModeRequest: internal helper for multi-firmware auto-mode try-fallback logic.
// Shared pattern with LevoitLV600S -- see that driver for full rationale (PR #505 / issue #500).
// payloadValue -- 'mode' field value sent to device API ("auto" or "humidity").
// userMode     -- canonical user-facing mode string to emit if successful ("auto").
// isRetry      -- true when this is the alternate-payload retry (prevents infinite recursion).
private boolean sendModeRequest(String payloadValue, String userMode, boolean isRetry){
    def resp = hubBypass("setHumidityMode", [mode: payloadValue], "setHumidityMode(${payloadValue})")
    // httpOk is the shared success check (it also rejects a non-zero top-level code).
    if (httpOk(resp)) {
        String detectedVariant = (payloadValue == "auto") ? "std" : "alt"
        if (state.firmwareVariant != detectedVariant) {
            state.firmwareVariant = detectedVariant
            logInfo "Firmware variant auto-detected: ${detectedVariant} (payload '${payloadValue}' accepted). Cached for future setMode calls."
        }
        state.mode = userMode
        device.sendEvent(name:"mode", value: userMode)
        logInfo "Mode: ${userMode}"
        return true
    }
    // Only a device-level refusal of the mode value (inner code, e.g. 11000000 "Mode value
    // invalid") says which firmware variant this is. A refused request (non-zero top-level code),
    // an HTTP failure, a non-JSON body or a device-off refusal (11005000, BYPASS_DEVICE_IS_OFF)
    // says nothing about it: report it, with no retry of the alternate value and no variant cached.
    Map verdict = bypassVerdict(resp)
    def innerCode = verdict.inner
    if (verdict.kind != "inner" || isDeviceOffResp(resp)) {
        reportWriteError("Mode write failed: ${userMode}", [method:"setHumidityMode"])
        return false
    }
    if (!isRetry) {
        // Canonical payload rejected -- try alternate once
        String alternate = (payloadValue == "auto") ? "humidity" : "auto"
        logDebug "setMode(${userMode}): payload '${payloadValue}' rejected (inner code: ${innerCode}); trying alternate firmware variant '${alternate}'"
        return sendModeRequest(alternate, userMode, true)
    } else {
        // Both variants rejected
        reportWriteError("Mode '${userMode}' rejected by both payload variants ('auto' and 'humidity', inner code: ${innerCode}). Check device connectivity or report via GitHub issue.", [method:"setHumidityMode"])
        return false
    }
}

// ---------- Mist level ----------
// setVirtualLevel payload: {id: 0, level: N, type: 'mist'}
// NOTE: field names id/level/type -- NOT levelIdx/virtualLevel/levelType (Superior 6000S)
// BP30: setMistLevel is a SwitchLevel setpoint, intentionally NOT dedup-gated (see Superior6000S waiver).
def setMistLevel(level){
    logDebug "setMistLevel(${level})"
    if (!requireNotNull(level, "setMistLevel")) return
    // BP24: SHOULD-ON — mist-level command; calls ensureSwitchOn() below (SwitchLevel convention).
    // BP28: distinguish explicit 0 (-> off) from non-numeric garbage (-> ignore, device unchanged).
    Integer lvl = parseLevelOrNull(level)
    if (lvl == null) { logWarn "setMistLevel: ignoring non-numeric value '${level}'"; return }
    if (lvl <= 0) { off(); return }
    Integer clamped = Math.max(1, Math.min(9, lvl))
    ensureSwitchOn()
    def resp = hubBypass("setVirtualLevel", [id: 0, level: clamped, type: "mist"], "setVirtualLevel(mist,${clamped})")
    if (httpOk(resp)) {
        state.mistLevel = clamped
        device.sendEvent(name:"mistLevel", value: clamped)
        logInfo "Mist level: ${clamped}"
    } else {
        reportWriteError("Mist level write failed: ${clamped}", [method:"setVirtualLevel"])
    }
}

// ---------- Warm-mist level ----------
// CROSS-CHECK [pyvesync vesynchumidifier.py:328 (known bug) / pyvesync VeSyncLV600S class]:
//   Decision: level=0 sets warmMistEnabled="off"; level 1-3 sets warmMistEnabled="on".
//     This is the CORRECT semantic -- mirrors VeSyncLV600S class logic, not the buggy
//     VeSyncHumid200300S class logic.
//   Rationale: pyvesync VeSyncHumid200300S.set_warm_level() sets warm_mist_enabled=True
//     unconditionally even when level=0, which is a bug. The VeSyncLV600S class has the
//     correct version: warm_mist_enabled = (warm_level > 0). The real device almost certainly
//     behaves correctly (level=0 = warm mist off, matching the "Heat Off" physical button
//     position). We trust the corrected LV600S logic over the bugged 200300S logic.
//   Source: https://github.com/webdjoe/pyvesync/blob/master/src/pyvesync/devices/
//     vesynchumidifier.py line ~328 (VeSyncHumid200300S.set_warm_level, the bug);
//     same file VeSyncLV600S class (correct logic: warm_mist_enabled = warm_level > 0).
//   Refutation: community user reports level=0 still produces warm mist (device truly
//     ignores level=0 and stays on) --> reverse the logic; always set warmMistEnabled
//     from warm_enabled field instead.
// setVirtualLevel payload: {id: 0, level: N, type: 'warm'} -- same method, different type
// Valid range: 0-3 (0 = warm mist off; 1-3 = warm intensity levels)
def setWarmMistLevel(level){
    logDebug "setWarmMistLevel(${level})"
    if (!requireNotNull(level, "setWarmMistLevel")) return
    // BP28: distinguish explicit "0" (warm-off) from non-numeric garbage. safeIntArg would coerce
    // garbage to 0, silently turning warm mist OFF (0 is in-range, indistinguishable from intent).
    Integer lvl = parseLevelOrNull(level)
    if (lvl == null) { logWarn "setWarmMistLevel: ignoring non-numeric value '${level}'"; return }
    if (lvl < 0 || lvl > 3) {
        logError "Invalid warm mist level ${lvl} -- must be 0-3 (0=off, 1-3=warm intensity)"
        recordError("Invalid warm mist level ${lvl}", [method:"setVirtualLevel"])
        return
    }
    // If user wants warm-mist OFF (lvl=0) and device is already off, no-op — don't auto-on.
    if (lvl == 0 && device.currentValue("switch") != "on") return
    ensureSwitchOn()
    def resp = hubBypass("setVirtualLevel", [id: 0, level: lvl, type: "warm"], "setVirtualLevel(warm,${lvl})")
    if (httpOk(resp)) {
        // level=0 means warm mist OFF; level 1-3 means warm mist ON at that intensity
        // This is the CORRECT semantic (mirrors LV600S class, not the buggy 200300S class)
        boolean warmOn = (lvl > 0)
        String warmOnStr = warmOn ? "on" : "off"
        state.warmMistLevel = lvl
        state.warmMistEnabled = warmOnStr
        device.sendEvent(name:"warmMistLevel", value: lvl)
        device.sendEvent(name:"warmMistEnabled", value: warmOnStr)
        logInfo "Warm mist: level=${lvl}, enabled=${warmOnStr}"
    } else {
        reportWriteError("Warm mist level write failed: ${lvl}", [method:"setVirtualLevel"])
    }
}

// ---------- Target humidity ----------
// CROSS-CHECK [pyvesync issue #296 / homebridge-levoit-humidifiers]:
//   Decision: clamp target humidity to 40-80%, NOT 30-80%.
//   Rationale: pyvesync's VeSyncHumid200300S base class inherits humidity_min=30, which is
//     incorrect for OasisMist 450S. pyvesync issue #296 documents that the device firmware
//     rejects values below 40 with API error code 11003000. homebridge-levoit-humidifiers
//     independently sets minHumidityLevel:40 for this model family, confirming the 40-floor.
//   Source: https://github.com/webdjoe/pyvesync/issues/296 (pyvesync issue #296);
//     https://github.com/RaresAil/homebridge-levoit-humidifiers (OasisMist 450S config,
//     minHumidityLevel:40).
//   Refutation: community user confirms values 30-39 are accepted by their device -->
//     restore the 30 floor (or make it model-code conditional).
// Shared body via lib; delegator preserves method-presence semantics.
// Floor=40 override per the firmware floor documented above.
def setHumidity(percent) { doSetTargetHumidity(percent, 40, 80) }

// ---------- Display ----------
// setDisplay payload: {state: bool} -- NOT {screenSwitch: int} (Superior 6000S).
// Shared body via lib; delegator preserves method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setDisplay(onOff) { doSetDisplayStateSwitch(onOff) }

// ---------- RGB nightlight (LUH-O451S-WEU only -- runtime-gated) ----------
// All commands in this section check state.deviceType == "LUH-O451S-WEU" at runtime.
// Non-WEU users see these commands on their device page (ColorControl capability is
// static in metadata -- Hubitat limitation), but all calls no-op with an INFO log.
// See CROSS-CHECK block at the top of the file for full rationale.

// Internal gate helper -- avoids duplicating the check + log in every command.
private boolean isRgbVariant(){
    if (state.deviceType == "LUH-O451S-WEU") return true
    logInfo "RGB nightlight not supported on this hardware variant (${state.deviceType ?: 'unknown'}); ignoring command"
    return false
}

// Stored nightlight color, read back by every write so a write that changes one thing
// keeps the rest. The state keys are written by the commands below on success AND by
// applyStatus from the device's reported rgbNightLight (outside the 180 s stale window),
// so a color picked in the VeSync app is what the next driver write sends:
//   state.nightlightHue          degrees 0-360, full precision (not rounded)
//   state.nightlightSaturation   0-100, full precision
//   state.nightlightBrightness   40-100
//   state.nightlightColorMode    the device's mode: white | color | flow | marquee
//   state.nightlightSpeed        the animation speed the device reported (flow / marquee)
//   state.nightlightSliderLocation  the colorSliderLocation the device reported or a color
//                                pick sent; switch-only writes resend it as-is
// Explicit null checks, not elvis: a stored saturation of 0 (white) is a real value.
private BigDecimal storedNightlightNumber(raw, BigDecimal fallback, BigDecimal lo, BigDecimal hi){
    BigDecimal v = fallback
    if (raw instanceof Number) {
        v = raw as BigDecimal
    } else if (raw != null && (raw as String).trim().isBigDecimal()) {
        v = (raw as String).trim().toBigDecimal()
    }
    return [lo, [hi, v].min()].max()
}
private BigDecimal storedNightlightHueDeg(){ storedNightlightNumber(state.nightlightHue, 0.0, 0.0, 360.0) }
private BigDecimal storedNightlightSat(){ storedNightlightNumber(state.nightlightSaturation, 100.0, 0.0, 100.0) }
// Default 40 with no history: the VeSync app and pyvesync both start the nightlight at 40.
private Integer storedNightlightBrightness(){ safeIntArg(state.nightlightBrightness, 40, 40, 100) }
// A stored whole number (speed, slider position), or null when none is stored or it isn't one.
private Integer storedNightlightInt(raw){ parseLevelOrNull(raw) }

// Build the 8-key setLightStatus payload from a hue (degrees), saturation (0-100), brightness
// and colorMode. RGB is computed at full value for colorSliderLocation, then dimmed for the
// payload (the app and pyvesync send brightness-adjusted RGB).
private Map buildNightlightPayload(String action, BigDecimal hueDeg, BigDecimal sat, Integer brightness, String colorMode){
    def (Integer rawR, Integer rawG, Integer rawB) = hsvToRgb((hueDeg as double) / 360.0d, (sat as double) / 100.0d, 1.0d)
    def (Integer adjR, Integer adjG, Integer adjB) = applyBrightnessToRgb(rawR, rawG, rawB, brightness)
    return [
        action: action, brightness: brightness,
        red: adjR, green: adjG, blue: adjB,
        colorMode: colorMode, speed: 0,
        colorSliderLocation: colorSliderLocation(rawR, rawG, rawB)
    ]
}

// True when the reported (dimmed) RGB is what a write of the stored color at the reported
// brightness would send -- same helpers as buildNightlightPayload -- within 1 per channel,
// so a firmware that rounds the dimmed RGB slightly differently still matches.
private boolean reportedMatchesStoredColor(Integer r, Integer g, Integer b, Integer brightness){
    def (Integer rawR, Integer rawG, Integer rawB) = hsvToRgb((storedNightlightHueDeg() as double) / 360.0d,
                                                             (storedNightlightSat() as double) / 100.0d, 1.0d)
    def (Integer expR, Integer expG, Integer expB) = applyBrightnessToRgb(rawR, rawG, rawB, brightness)
    return Math.abs(expR - r) <= 1 && Math.abs(expG - g) <= 1 && Math.abs(expB - b) <= 1
}

// setNightlightSwitch: turn RGB nightlight on or off, keeping last-known color, brightness
// and colorMode (white/color/flow/marquee), so toggling never changes what the light shows.
// Sends setLightStatus with action="on"|"off"; brightness from state (default 40).
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setNightlightSwitch(value){
    logDebug "setNightlightSwitch(${value})"
    if (!requireNonEmptyEnum(value, "setNightlightSwitch")) return
    if (!isRgbVariant()) return
    // BP25: normalize + canonicalize truthy variants ("true"/"1"/"yes") so Rule
    // Machine bindings route correctly. No C3 idempotency gate: setNightlightSwitch
    // preserves the last-known color and brightness from state. Two calls with the
    // same on/off value may differ in the color/brightness payload actually sent
    // (e.g. state changed between calls), so comparing only the on/off attribute
    // would incorrectly suppress legitimate writes.
    String v = (value as String).trim().toLowerCase()
    String action = canonOnOff(v)
    // Keep last color, brightness and colorMode when toggling (matches pyvesync set_rgb_nightlight).
    String mode = (state.nightlightColorMode as String) ?: "color"
    def payload = buildNightlightPayload(action, storedNightlightHueDeg(), storedNightlightSat(),
                                         storedNightlightBrightness(), mode)
    // Resend the animation speed and slider position the light has, rather than speed 0 and a
    // slider recomputed from the stored color (which would restart a flow/marquee animation at
    // another speed). With none stored, the built values stand.
    Integer storedSpeed = storedNightlightInt(state.nightlightSpeed)
    Integer storedSlider = storedNightlightInt(state.nightlightSliderLocation)
    if (storedSpeed != null) payload.speed = storedSpeed
    if (storedSlider != null) payload.colorSliderLocation = storedSlider
    def resp = hubBypass("setLightStatus", payload, "setNightlightSwitch(${action})")
    if (httpOk(resp)) {
        state.rgbNightlightSetTime = now()
        state.nightlightAction = action
        device.sendEvent(name:"nightlightSwitch", value: action)
        logInfo "Nightlight switch: ${action}"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Nightlight switch write failed: ${action}", resp, [method:"setLightStatus"])
    }
}

// setColor: set RGB nightlight color and turn it on.
// colorMap is the standard Hubitat map: {hue: 0-100, saturation: 0-100, level: 0-100}.
// Hubitat ColorControl hue is 0-100 (percentage of full circle), NOT 0-360 degrees.
// Convert hue 0-100 -> 0-360 for internal HSV calculations.
// BP26: colorMap field coercions use safeIntArg to avoid NumberFormatException/GroovyCastException
// when RM or dashboard tiles pass decimal strings ("55.5"), blank (""), or non-numeric values.
// BP24: NO-ON — configures the nightlight preference; powering on the humidifier is not implied.
def setColor(Map colorMap){
    logDebug "setColor(${colorMap})"
    if (colorMap == null) { logWarn "setColor called with null colorMap (likely blank Rule Machine slot); ignoring"; return }
    if (!isRgbVariant()) return
    Integer hue100  = Math.max(0, Math.min(100, safeIntArg(colorMap?.hue,  0)))
    Integer sat100  = Math.max(0, Math.min(100, safeIntArg(colorMap?.saturation, 100)))
    // colorMap.level is Hubitat's SwitchLevel (0-100) -- use as brightness if provided.
    // brightness must be in range 40-100 (firmware floor at 40 per pyvesync PR #502).
    Integer brightness = (colorMap?.level != null)
        ? Math.max(40, Math.min(100, safeIntArg(colorMap.level, 40)))
        : storedNightlightBrightness()
    // Hubitat hue 0-100 -> degrees; exact (BigDecimal), so nothing is rounded away.
    sendNightlightColor((hue100 as BigDecimal) * 3.6, sat100 as BigDecimal, brightness,
                        "setColor(h=${hue100},s=${sat100},b=${brightness})")
}

// Shared color write for setColor/setHue/setSaturation: turns the nightlight on with the given
// color. Picking a color sends colorMode "color", as the VeSync app does for its color slider
// and presets (pyvesync instead resends the stored mode; a color pick in "marquee" or "white"
// mode would then not show the color). On success stores the color at full precision.
private void sendNightlightColor(BigDecimal hueDeg, BigDecimal sat, Integer brightness, String ctx){
    def payload = buildNightlightPayload("on", hueDeg, sat, brightness, "color")
    def resp = hubBypass("setLightStatus", payload, ctx)
    if (httpOk(resp)) {
        Integer hue100 = Math.round((hueDeg / 3.6) as double) as Integer
        Integer sat100 = Math.round(sat as double) as Integer
        state.rgbNightlightSetTime = now()
        state.nightlightHue        = hueDeg      // degrees 0-360, full precision
        state.nightlightSaturation = sat
        state.nightlightBrightness = brightness
        state.nightlightColorMode  = "color"
        state.nightlightSpeed      = payload.speed
        state.nightlightSliderLocation = payload.colorSliderLocation
        state.nightlightAction     = "on"
        device.sendEvent(name:"hue",         value: hue100)
        device.sendEvent(name:"saturation",  value: sat100)
        device.sendEvent(name:"nightlightBrightness", value: brightness)
        device.sendEvent(name:"nightlightSwitch",     value: "on")
        device.sendEvent(name:"colorMode",   value: "RGB")
        logInfo "Nightlight color: hue=${hue100} sat=${sat100} brightness=${brightness}"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Nightlight setColor failed", resp, [method:"setLightStatus"])
    }
}

// setHue: adjust hue only, keeping current saturation and brightness, turning nightlight on.
// hue is 0-100 (Hubitat convention).
def setHue(hue){
    logDebug "setHue(${hue})"
    if (!requireNotNull(hue, "setHue")) return
    if (!isRgbVariant()) return
    Integer hue100 = safeIntArg(hue, 0, 0, 100)   // BP26 + I1
    Integer brightness = storedNightlightBrightness()
    // Picking a hue means picking a color: a stored saturation of 0 (white/grey) would make
    // the hue invisible, so use full saturation then.
    BigDecimal sat = storedNightlightSat()
    if (sat <= 0) sat = 100.0
    sendNightlightColor((hue100 as BigDecimal) * 3.6, sat, brightness,
                        "setHue(h=${hue100},b=${brightness})")
}

// setSaturation: adjust saturation only, keeping current hue and brightness, turning nightlight on.
// saturation is 0-100 (Hubitat convention). The stored hue is used at full precision, so a
// saturation-only change never shifts the hue.
def setSaturation(saturation){
    logDebug "setSaturation(${saturation})"
    if (!requireNotNull(saturation, "setSaturation")) return
    if (!isRgbVariant()) return
    Integer sat100      = safeIntArg(saturation, 100, 0, 100)   // BP26 + I1
    Integer brightness  = storedNightlightBrightness()
    sendNightlightColor(storedNightlightHueDeg(), sat100 as BigDecimal, brightness,
                        "setSaturation(s=${sat100},b=${brightness})")
}

// ---------- RGB pure-function helpers (testable, no driver state dependencies) ----------

// rgbToHsv: convert (r, g, b) [0-255] to (h, s, v) [0.0-1.0].
// Pure function -- no side effects.
// Mirrors Python colorsys.rgb_to_hsv semantics used in pyvesync RGBNightlightColor
// (PR #502, merged upstream; verified 2026-09-19).
static List<Double> rgbToHsv(int r, int g, int b){
    double rd = r / 255.0; double gd = g / 255.0; double bd = b / 255.0
    double maxC = [rd, gd, bd].max()
    double minC = [rd, gd, bd].min()
    double delta = maxC - minC
    double v = maxC
    double s = (maxC == 0.0) ? 0.0 : delta / maxC
    double h = 0.0
    if (delta != 0.0) {
        if (maxC == rd)      h = ((gd - bd) / delta) % 6.0
        else if (maxC == gd) h = ((bd - rd) / delta) + 2.0
        else                 h = ((rd - gd) / delta) + 4.0
        h /= 6.0
        if (h < 0) h += 1.0
    }
    return [h, s, v]
}

// hsvToRgb: convert (h, s, v) [0.0-1.0] to (r, g, b) [0-255].
// Pure function -- no side effects.
// Mirrors Python colorsys.hsv_to_rgb semantics used in pyvesync RGBNightlightColor
// (PR #502, merged upstream; verified 2026-09-19). Channels are ROUNDED (round(x*255)),
// matching the merged reference -- not truncated.
static List<Integer> hsvToRgb(double h, double s, double v){
    if (s == 0.0) {
        int c = (int) Math.round(v * 255)
        return [c, c, c]
    }
    double i  = Math.floor(h * 6)
    double f  = (h * 6) - i
    double p  = v * (1.0 - s)
    double q  = v * (1.0 - s * f)
    double t  = v * (1.0 - s * (1.0 - f))
    int iMod  = ((int)i) % 6
    double rd, gd, bd
    switch (iMod) {
        case 0: rd=v; gd=t; bd=p; break
        case 1: rd=q; gd=v; bd=p; break
        case 2: rd=p; gd=v; bd=t; break
        case 3: rd=p; gd=q; bd=v; break
        case 4: rd=t; gd=p; bd=v; break
        default: rd=v; gd=p; bd=q; break
    }
    return [(int) Math.round(rd*255), (int) Math.round(gd*255), (int) Math.round(bd*255)]
}

// applyBrightnessToRgb: apply brightness [40-100] to (r,g,b) via HSV V-channel adjustment.
// Returns brightness-adjusted (r, g, b) [0-255].
// Pure function. Algorithm: rgb -> HSV, set V=brightness/100, HSV -> rgb.
// Mirrors pyvesync RGBNightlightColor.apply_brightness_to_rgb (PR #502, merged upstream;
// verified 2026-09-19), including the guard-first max()==0 short-circuit.
// Divergence (intentional): brightness is clamped to [40,100] (device firmware floor of 40);
// the generic merged reference has no floor. Do NOT remove the clamp.
static List<Integer> applyBrightnessToRgb(int r, int g, int b, int brightness){
    if (Math.max(r, Math.max(g, b)) == 0) return [0, 0, 0]
    brightness = Math.max(40, Math.min(100, brightness))
    def (double h, double s, double v) = rgbToHsv(r, g, b)
    return hsvToRgb(h, s, brightness / 100.0)
}

// colorSliderLocation: derive colorSliderLocation (0-100) from RAW (pre-brightness) RGB.
// Projects the color onto the piecewise-linear 8-anchor gradient and returns the position
// of the nearest point along that polyline -- i.e. it interpolates BETWEEN anchors rather
// than snapping to the nearest anchor. Mirrors pyvesync RGBNightlightColor
// (PR #502, merged upstream; verified 2026-09-19). Pure function -- no driver state deps.
//
// 8 gradient anchors (colors only; positions are DERIVED as i*(100/7), not stored):
//   i=0 (252,  50,   0) Red        i=1 (255, 171,   2) Orange
//   i=2 (181, 255,   0) Yellow-Grn i=3 (  2, 255, 120) Green
//   i=4 (  3, 200, 254) Cyan       i=5 (  0,  40, 255) Blue
//   i=6 (220,   0, 255) Purple     i=7 (254,   0,  60) Pink
// The 7 segments span positions 0..100 evenly (segmentSize = 100/7 ~= 14.29); an exact
// anchor i maps to round(i*100/7) => 0,14,29,43,57,71,86,100.
static int colorSliderLocation(int r, int g, int b){
    final List<List<Integer>> gradient = [
        [252,  50,   0],
        [255, 171,   2],
        [181, 255,   0],
        [  2, 255, 120],
        [  3, 200, 254],
        [  0,  40, 255],
        [220,   0, 255],
        [254,   0,  60]
    ]
    int numColors = gradient.size()                  // 8
    double segmentSize = 100.0 / (numColors - 1)     // 100/7
    double bestPosition = 0.0
    // Seed above the max possible squared distance for 0-255 channels (3*255^2 ~= 195075).
    // Plain double literal -- avoids a sandbox class lookup for Double.MAX_VALUE/POSITIVE_INFINITY.
    double bestDistSq = 1.0e30
    for (int i = 0; i < numColors - 1; i++) {        // 7 segments
        List<Integer> a = gradient[i]
        List<Integer> c = gradient[i + 1]
        double dx = c[0] - a[0]
        double dy = c[1] - a[1]
        double dz = c[2] - a[2]
        double segLenSq = dx*dx + dy*dy + dz*dz
        double fraction
        if (segLenSq == 0.0) {
            fraction = 0.0
        } else {
            fraction = ((r - a[0])*dx + (g - a[1])*dy + (b - a[2])*dz) / segLenSq
            fraction = Math.max(0.0, Math.min(1.0, fraction))
        }
        double cx = a[0] + dx*fraction
        double cy = a[1] + dy*fraction
        double cz = a[2] + dz*fraction
        double distSq = (r - cx)*(r - cx) + (g - cy)*(g - cy) + (b - cz)*(b - cz)
        if (distSq < bestDistSq) {
            bestDistSq = distSq
            bestPosition = i*segmentSize + fraction*segmentSize
        }
    }
    return (int) Math.round(bestPosition)
}

// ---------- Nightlight probe (diagnostic, community data-gathering) ----------
// CROSS-CHECK [pyvesync issue #500]: see metadata command declaration above for full context.
// This is a diagnostic command only -- not part of regular device operation.
// The probe intentionally logs at INFO (descriptionTextEnable-gated) so the output
// is visible without enabling debugOutput. Users are asked to paste the log line on
// the community thread as evidence for/against nightlight support on their WUSR hardware.
def probeNightLight(){
    logInfo "Nightlight probe starting -- sending setNightLightBrightness(brightness=50) to device..."
    // brightness=50 is a safe mid-range value; no flash, minimal effect even if accepted.
    // night_light_brightness is the canonical pyvesync field name for this model class.
    def resp = hubBypass("setNightLightBrightness", [night_light_brightness: 50], "probeNightLight")
    // Probe response handler: always log at INFO regardless of settings (diagnostic intent).
    // Uses logAlways (no descriptionTextEnable gate) so the result is visible to the user
    // without needing to enable logging prefs. logAlways routes through the lib helper
    // (log.info directly) — no credential exposure risk since child drivers don't carry auth.
    // The inner code is the key signal -- 0 = device accepted, non-zero = device rejected.
    // bypassVerdict reads it without throwing on a non-JSON body (null -> INCONCLUSIVE branch).
    // Only a reply VeSync accepted at the request level carries the device's answer: a top-level
    // refusal, an HTTP error status or a non-JSON reply is inconclusive whatever inner code it
    // carries (an HTTP 5xx with a result code 0 is not a SUCCESS).
    Map verdict = bypassVerdict(resp)
    def innerCode = (verdict.kind in ["ok", "inner"]) ? verdict.inner : null
    if (innerCode == null) {
        // Null inner code: response was malformed or device is offline.
        logAlways "[OasisMist 450S] Nightlight probe INCONCLUSIVE -- no inner code in response " +
            "(device may be offline or API returned malformed response). " +
            "If device is online, try again. Otherwise report: resp=${resp} on pyvesync issue #500."
        return
    }
    Integer code = innerCode as Integer
    if (code == 0) {
        logAlways "[OasisMist 450S] Nightlight probe SUCCESS -- your device accepts " +
            "setNightLightBrightness (inner code 0). " +
            "Please paste this log line on the Hubitat community thread or pyvesync issue #500 " +
            "(https://github.com/webdjoe/pyvesync/issues/500) as evidence. " +
            "Model: LUH-O451S-WUSR nightlight CONFIRMED. This data supports adding nightlight " +
            "support in a future driver version."
    } else {
        logAlways "[OasisMist 450S] Nightlight probe REJECTED (inner code: ${code}) -- " +
            "your device does not support setNightLightBrightness, matching the v2.1 driver " +
            "assumption (no nightlight hardware). No action needed. " +
            "If you want to share this result: post on pyvesync issue #500 " +
            "(https://github.com/webdjoe/pyvesync/issues/500). " +
            "Model: LUH-O451S-WUSR nightlight REJECTED (inner code: ${code})."
    }
}

// ---------- Auto-stop ----------
// setAutomaticStop payload: {enabled: bool} -- NOT {autoStopSwitch: int} (Superior 6000S).
// Shared body via lib; delegator preserves method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setAutoStop(onOff) { doSetAutoStopEnabled(onOff) }


// ---------- applyStatus ----------
def applyStatus(status){
    logDebug "applyStatus()"

    // BP16 watchdog: auto-disable debugOutput after 30 min even across hub reboots.
    // Placed here so all three update() entry points (0-arg, 1-arg, 2-arg) trigger it.
    ensureDebugWatchdog()

    seedPrefs()

    // Self-seed state.deviceType from parent's stored data value (Fix 2 / Task 11).
    // Covers existing-deployed installs where parent created the child before v2.2
    // added updateDataValue("deviceType", ...) to every addChildDevice branch.
    // The `if (!state.deviceType)` guard is idempotent -- only reads getDataValue once.
    if (!state.deviceType) {
        state.deviceType = device.getDataValue("deviceType") ?: ""
    }

    def r = peelEnvelope(status)
    // Diagnostic raw dump -- gated by debugOutput. Keep for ongoing field diagnostics.
    logDebug "applyStatus raw r keys=${r?.keySet()}, values=${r}"

    // ---- Power ----
    // OasisMist 450S response uses `enabled` (boolean), NOT `powerSwitch` (int)
    def enabledRaw = r.enabled
    boolean powerOn = asBool(enabledRaw)
    emitSwitchState(powerOn)

    // ---- Humidity ----
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // ---- Target humidity -- from configuration.auto_target_humidity ----
    // Matches Classic 300S model: targetHumidity lives under configuration, not top-level
    Integer targetH = null
    if (r.configuration instanceof Map && r.configuration.auto_target_humidity != null) {
        targetH = r.configuration.auto_target_humidity as Integer
    }
    if (targetH != null) device.sendEvent(name:"targetHumidity", value: targetH)

    // ---- Mode ----
    // v2.2: normalize all firmware-reported auto aliases to user-facing "auto".
    // Firmware may report "auto" (canonical US), "autoPro" (some devices), or "humidity"
    // (WEU/WEUR variants per pyvesync PR #505 pattern). All three mean "auto" to the user.
    // sleep and manual pass through as-received.
    // This pairs with the write-path try-fallback logic in sendModeRequest() which similarly
    // normalizes the outcome to userMode="auto" regardless of payload variant used.
    String rawMode = (r.mode ?: "manual") as String
    String userMode = (rawMode in ["humidity", "autoPro"]) ? "auto" : rawMode
    state.mode = userMode
    device.sendEvent(name:"mode", value: userMode)

    // ---- Mist level -- use mist_virtual_level (active running level) ----
    // mist_level = last-set manual level; mist_virtual_level = currently active
    Integer mistVirtual = null
    if (r.mist_virtual_level != null) {
        mistVirtual = r.mist_virtual_level as Integer
    } else if (r.mist_level != null) {
        mistVirtual = r.mist_level as Integer
    }
    // BP#6: clamp the active mist level to 0 when off (retains last-set value while off).
    mistVirtual = clampOffLevel(mistVirtual, powerOn)
    if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)

    // ---- Warm-mist ----
    // CROSS-CHECK [pyvesync vesynchumidifier.py:328 (known bug) / VeSyncLV600S class]:
    //   Decision: derive warmMistEnabled from warm_level value (level > 0 = on), NOT from
    //     warm_enabled boolean field. This mirrors the correct VeSyncLV600S logic and
    //     guards against the pyvesync VeSyncHumid200300S bug where warm_enabled=True is
    //     emitted even when warm_level=0.
    //   See setWarmMistLevel() CROSS-CHECK block above for full rationale.
    // warm_enabled and warm_level are top-level response fields (ClassicLVHumidResult)
    // OasisMist 450S populates these (unlike Classic 300S which always has warm_enabled=false)
    // Hoist one clamped warm local (BP#6) reused by both the event emit and the info tile.
    Integer warmLvl = null
    if (r.warm_level != null) {
        // Persist the RAW last-set level (state.warmMistLevel resumes the user's choice);
        // only the EMITTED attribute + info tile are clamped to 0 while off (BP#6).
        Integer warmRaw = r.warm_level as Integer
        warmLvl = clampOffLevel(warmRaw, powerOn)
        // Derive enabled state from the CLAMPED level value (off => not active).
        boolean warmOn = (warmLvl > 0)
        String warmOnStr = warmOn ? "on" : "off"
        device.sendEvent(name:"warmMistLevel", value: warmLvl)
        device.sendEvent(name:"warmMistEnabled", value: warmOnStr)
        state.warmMistLevel = warmRaw
        state.warmMistEnabled = warmOnStr
    } else if (r.warm_enabled != null) {
        // warm_level absent but warm_enabled present -- use it as fallback.
        // BP#6: when off, warm mist is never active regardless of the warm_enabled flag.
        def warmEnabledRaw = r.warm_enabled
        boolean warmOn = powerOn && (asBool(warmEnabledRaw))
        device.sendEvent(name:"warmMistEnabled", value: warmOn ? "on" : "off")
    }

    // ---- Water lacks ----
    def waterLacksRaw = r.water_lacks
    boolean waterLacks = asBool(waterLacksRaw)
    String waterLacksStr = waterLacks ? "yes" : "no"
    if (state.lastWaterLacks != waterLacksStr) {
        if (waterLacks) logInfo "Water reservoir empty"
    }
    state.lastWaterLacks = waterLacksStr
    device.sendEvent(name:"waterLacks", value: waterLacksStr)

    // ---- Humidity high indicator ----
    def humHigh = r.humidity_high
    boolean humHighBool = asBool(humHigh)
    device.sendEvent(name:"humidityHigh", value: humHighBool ? "yes" : "no")

    // ---- Auto-stop reached ----
    def autoStopReach = r.automatic_stop_reach_target
    boolean autoStopBool = asBool(autoStopReach)
    device.sendEvent(name:"autoStopReached", value: autoStopBool ? "yes" : "no")

    // ---- Auto-stop enabled -- from configuration.automatic_stop ----
    Boolean autoStopEnabled = null
    if (r.configuration instanceof Map && r.configuration.automatic_stop != null) {
        def asRaw = r.configuration.automatic_stop
        autoStopEnabled = asBool(asRaw)
    }
    if (autoStopEnabled != null) device.sendEvent(name:"autoStopEnabled", value: autoStopEnabled ? "on" : "off")

    // ---- Display ----
    // Canonical key: `display` (boolean) at top level.
    // Fallback: `indicator_light_switch` (legacy firmware alias, same as Classic 300S).
    def displayRaw = null
    if (r.display != null) {
        displayRaw = r.display
    } else if (r.indicator_light_switch != null) {
        logDebug "applyStatus: 'display' missing, falling back to 'indicator_light_switch'"
        displayRaw = r.indicator_light_switch
    } else if (r.configuration instanceof Map && r.configuration.display != null) {
        displayRaw = r.configuration.display
    }
    if (displayRaw != null) {
        boolean displayOn = asBool(displayRaw)
        device.sendEvent(name:"displayOn", value: displayOn ? "on" : "off")
    }

    // ---- RGB nightlight (LUH-O451S-WEU only) ----
    // Only emit RGB attributes when state.deviceType is the WEU variant.
    // US/KUS variants: neither night_light_brightness nor rgbNightLight will be present in
    // the response; the gate also guards against noise if a future firmware revision sends
    // unexpected fields on non-WEU hardware.
    // 180-second stale-data gate: after a write (setColor/setHue/setSaturation/setNightlightSwitch),
    // we set state.rgbNightlightSetTime. If the poll arrives within 180s of that write, the
    // device-reported RGB state may lag (hardware processes write then returns to idle state).
    // Suppress the read-path update during that window to avoid overwriting a just-sent command.
    if (state.deviceType == "LUH-O451S-WEU") {
        Long lastSet = state.rgbNightlightSetTime as Long
        boolean withinStaleWindow = (lastSet != null) && ((now() - lastSet) < 180_000L)
        if (withinStaleWindow) {
            logDebug "applyStatus: suppressing RGB read-path (within 180s of last write, lastSet=${lastSet})"
        } else {
            // rgbNightLight is a nested map in the getHumidifierStatus response for WEU.
            // Fields: action (on/off), brightness (40-100), red/green/blue (0-255), colorMode.
            // Null-guard: if the field is absent (firmware variant without RGB), skip silently.
            def nl = r?.rgbNightLight
            if (nl instanceof Map) {
                String nlAction = nl?.action as String
                Integer nlBrightness = nl?.brightness as Integer
                Integer nlR = nl?.red   as Integer
                Integer nlG = nl?.green as Integer
                Integer nlB = nl?.blue  as Integer
                String nlColorMode = nl?.colorMode as String
                // Store what the device reports (as pyvesync _set_rgb_nightlight_state does), so the
                // next setNightlightSwitch/setHue/setSaturation sends the color, brightness and mode
                // the light actually has -- e.g. after a change made in the VeSync app.
                if (nlAction != null) {
                    state.nightlightAction = nlAction
                    device.sendEvent(name:"nightlightSwitch",     value: nlAction)
                }
                if (nlBrightness != null) {
                    // A light that is off can report brightness 0; storing it would lose the
                    // user's level (the write clamp would turn it into 40). Store only a real level.
                    // nightlightBrightness is the level the light comes back at (as on the Sprout):
                    // a 0 report shows the remembered level (40 if none is known), not 0.
                    if (nlBrightness > 0) state.nightlightBrightness = nlBrightness
                    Integer shownBr = (nlBrightness > 0) ? nlBrightness : storedNightlightBrightness()
                    device.sendEvent(name:"nightlightBrightness", value: shownBr)
                }
                if (nlColorMode?.trim()) state.nightlightColorMode = nlColorMode.trim()
                // Animation speed and slider position: kept so a switch-only write resends them.
                Integer nlSpeed = storedNightlightInt(nl?.speed)
                Integer nlSlider = storedNightlightInt(nl?.colorSliderLocation)
                if (nlSpeed != null) state.nightlightSpeed = nlSpeed
                if (nlSlider != null) state.nightlightSliderLocation = nlSlider
                // Convert RGB -> HSV for standard ColorControl hue/saturation attributes.
                // Hue: 0-360 internally, Hubitat ColorControl expects 0-100 (percent of circle).
                // Saturation: 0.0-1.0 -> 0-100.
                if (nlR != null && nlG != null && nlB != null) {
                    def (double h, double s, double v) = rgbToHsv(nlR, nlG, nlB)
                    BigDecimal hueDeg = h * 360.0d
                    BigDecimal sat    = s * 100.0d
                    // HSV hue/saturation are independent of brightness (V), so the reported dimmed
                    // RGB gives the full-brightness color.
                    boolean emitColor = true
                    if (Math.max(nlR, Math.max(nlG, nlB)) == 0) {
                        // All-zero RGB carries no color: keep the stored one. With nothing stored,
                        // there is no color to show: leave the hue/saturation attributes as they are
                        // rather than invent one.
                        hueDeg = storedNightlightHueDeg()
                        sat    = storedNightlightSat()
                        emitColor = (state.nightlightHue != null || state.nightlightSaturation != null)
                    } else if (state.nightlightHue != null && state.nightlightSaturation != null
                               && nlBrightness != null
                               && reportedMatchesStoredColor(nlR, nlG, nlB,
                                      nlBrightness > 0 ? nlBrightness : storedNightlightBrightness())) {
                        // The report is the stored color re-dimmed exactly as a write would send it.
                        // Keep the stored full-precision color: re-deriving from the rounded, dimmed
                        // RGB re-quantizes it, and repeated poll -> toggle cycles would drift.
                        // A light that is off reports brightness 0 with the RGB it last showed, so
                        // compare at the stored level (the dimming clamps 0 up to 40, which would
                        // never match a color stored at another level).
                        hueDeg = storedNightlightHueDeg()
                        sat    = storedNightlightSat()
                    } else {
                        // Grey/white (saturation 0) carries no hue: keep the stored hue, store sat 0.
                        if (s > 0.0d) {
                            state.nightlightHue = hueDeg      // degrees, full precision
                        } else {
                            hueDeg = storedNightlightHueDeg()
                        }
                        state.nightlightSaturation = sat
                    }
                    // Round, as the write path does, so the attribute matches what a write would emit.
                    Integer hue100 = Math.round((hueDeg / 3.6) as double) as Integer
                    Integer sat100 = Math.round(sat as double) as Integer
                    if (emitColor) {
                        device.sendEvent(name:"hue",        value: hue100)
                        device.sendEvent(name:"saturation", value: sat100)
                    }
                    device.sendEvent(name:"colorMode",  value: "RGB")
                    logDebug "applyStatus: rgbNightLight action=${nlAction} brightness=${nlBrightness} colorMode=${nlColorMode} RGB=(${nlR},${nlG},${nlB}) hue=${hue100} sat=${sat100}"
                }
            } else if (settings?.debugOutput && nl != null) {
                logDebug "applyStatus: rgbNightLight field present but unexpected type: ${nl?.class}"
            }
        }
    }
    // NOTE: non-WEU variants have NO night-light hardware. night_light_brightness and
    // rgbNightLight are not parsed and no nightlight events are emitted for those variants.

    // ---- Info HTML (use local variables -- avoids device.currentValue race; BP#7) ----
    def parts = []
    if (r.humidity != null) parts << "Humidity: ${r.humidity as Integer}%"
    if (targetH != null)    parts << "Target: ${targetH}%"
    if (mistVirtual != null) parts << "Mist: ${mistVirtual > 0 ? 'L'+mistVirtual+' (1-9)' : 'off'}"
    parts << "Mode: ${userMode}"
    // BP#6: reuse the already-clamped warmLvl local (no second parse of r.warm_level).
    if (warmLvl != null) parts << "Warm: ${warmLvl > 0 ? 'L'+warmLvl : 'off'}"
    parts << "Water: ${waterLacksStr == 'yes' ? 'empty' : 'ok'}"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).
// hubBypass, httpOk provided by #include level99.LevoitHumidifier.

// ------------- END -------------
