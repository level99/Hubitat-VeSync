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
 *  Levoit LV600S Humidifier (LUH-A602S-* family) -- Hubitat driver
 *
 *  Targets:    LUH-A602S-WUSR, LUH-A602S-WUS, LUH-A602S-WEUR, LUH-A602S-WEU,
 *              LUH-A602S-WJP, LUH-A602S-WUSC
 *  Marketing:  Levoit LV600S Smart Humidifier (6L evaporative + warm mist)
 *  Reference:  pyvesync VeSyncHumid200300S + LUH-A602S-WUS.yaml fixture
 *              https://github.com/webdjoe/pyvesync
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  IMPORTANT: pyvesync PR #505 ("fix: set correct auto mode for LV600S")
 *    reports that LUH-A602S-WEU requires mode:"humidity" (not mode:"auto") to
 *    switch into auto mode. The PR was closed without merging (2026-07-11).
 *    The canonical pyvesync fixture (LUH-A602S-WUS.yaml, commit c98729c) uses
 *    mode:"auto". setMode("auto") sends "auto" first and, when the humidifier
 *    refuses that mode value, retries once with "humidity" and remembers which
 *    one it accepts (see sendModeRequest).
 *    See: https://github.com/webdjoe/pyvesync/pull/505
 *
 *  CLASS NOTE (naming trap): LUH-A602S uses VeSyncHumid200300S (same class as Classic
 *    300S and OasisMist 450S). LUH-A603S uses the DIFFERENT class VeSyncLV600S.
 *    Both are branded "LV600S" by Levoit but have different API behaviors. This driver
 *    covers ONLY LUH-A602S-* codes. Do NOT add LUH-A603S-* here.
 *
 *  History:
 *    2026-04-29: v2.4  Phase 5 — captureDiagnostics + error ring-buffer via LevoitDiagnosticsLib.
 *    2026-04-27: v2.2  Community fork [PREVIEW]. Built from canonical pyvesync payloads
 *                      (LUH-A602S-WUS.yaml fixture + device_map.py LUH-A602S entry +
 *                      OasisMist 450S warm-mist cross-check + pyvesync PR #505 audit).
 *                      Capabilities: Switch, RelativeHumidityMeasurement, Sensor,
 *                      Actuator, Refresh. Setters: setMode (auto/sleep/manual), setMistLevel
 *                      (1-9), setHumidity (30-80%), setWarmMistLevel (0-3, 0=off), setDisplay,
 *                      setAutoStop, toggle. Reads humidity, targetHumidity, mistLevel,
 *                      warmMistLevel, warmMistEnabled, waterLacks, displayOn, autoStopEnabled,
 *                      autoStopReached. NO night-light (hardware absent; confirmed by device_map.py
 *                      LUH-A602S features=[WARM_MIST, AUTO_STOP] -- nightlight not in list).
 *                      Switch payload uses humidifier shape {enabled, id:0}. setVirtualLevel
 *                      uses {id:0, level:N, type:'mist'|'warm'}. Target humidity range 30-80
 *                      (device_map.py LUH-A602S inherits humidity_min=30 from base class).
 *                      Warm-mist level=0 semantics mirror VeSyncLV600S class correct logic
 *                      (NOT the buggy VeSyncHumid200300S base -- pyvesync vesynchumidifier.py ~328).
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitHumidifier

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit LV600S Humidifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.2] Levoit LV600S (LUH-A602S-WUSR/-WUS/-WEUR/-WEU/-WJP/-WUSC) — mist 1-9, warm mist 0-3, target humidity 30-80%, auto/sleep/manual modes, auto-stop, display; no night-light; canonical pyvesync payloads. NOTE: auto-mode may use 'humidity' payload on some firmware -- see pyvesync PR #505 and driver source CROSS-CHECK.",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "RelativeHumidityMeasurement"    // current ambient humidity
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"

        // CROSS-CHECK [pyvesync device_map.py LUH-A602S entry / pyvesync PR #505]:
        //   'mode' attribute reflects what the device reports. Possible values from the API
        //   include "auto", "sleep", "manual" (and possibly "humidity" on some EU firmware
        //   variants per PR #505 -- the attribute passes through as-received for read path).
        attribute "mode",             "string"   // auto | sleep | manual (possibly 'humidity' on WEU)
        attribute "mistLevel",        "number"   // 0-9 (0 = inactive)
        // CROSS-CHECK [pyvesync device_map.py LUH-A602S entry]:
        //   Target humidity range 30-80. The LUH-A602S entry in device_map.py does NOT
        //   override humidity_min from the VeSyncHumid200300S base class (which is 30).
        //   This differs from OasisMist 450S which has a firmware floor of 40 per pyvesync
        //   issue #296. If community users report firmware rejection below 40, raise the floor.
        attribute "targetHumidity",   "number"   // 30-80 % (pyvesync base class humidity_min=30)
        attribute "waterLacks",       "string"   // yes | no
        attribute "warmMistLevel",    "number"   // 0-3 (0 = warm mist off)
        attribute "warmMistEnabled",  "string"   // on | off  (level=0 -> off, 1-3 -> on)
        attribute "displayOn",        "string"   // on | off
        attribute "autoStopEnabled",  "string"   // on | off
        attribute "autoStopReached",  "string"   // yes | no
        attribute "info",             "string"   // HTML summary for dashboard tiles

        // setMode: 3 valid modes. Sleep is added since device_map.py LUH-A602S lists
        // mist_modes as including sleep per VeSyncHumid200300S base class.
        // 'humidity' is NOT exposed as a setter -- see PR #505 CROSS-CHECK in setMode().
        command "setMode",          [[name:"Mode*",    type:"ENUM",   constraints:["auto","sleep","manual"]]]
        command "setMistLevel",     [[name:"Level*",   type:"NUMBER", description:"1-9"]]
        command "setHumidity",      [[name:"Percent*", type:"NUMBER", description:"30-80"]]
        command "setWarmMistLevel", [[name:"Level*",   type:"NUMBER", description:"0-3 (0=off)"]]
        command "setDisplay",       [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        command "setAutoStop",      [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        command "toggle"
        // NOTE: setNightLight is intentionally absent -- LV600S has no night-light hardware.
        // pyvesync device_map.py LUH-A602S features list: [WARM_MIST, AUTO_STOP] -- no NIGHTLIGHT.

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
// NOTE: updated() in the lib calls state.clear(); firmware variant re-detection
//   on next setMode("auto") call happens automatically (state.firmwareVariant cleared).

// ---------- Power ----------
// Power on/off provided by #include level99.LevoitHumidifier; payload supplied via this hook.
// Humidifier switch payload: {enabled: bool, id: 0}
// NOT purifier shape {powerSwitch: int, switchIdx: 0}
Map powerPayload(boolean on){ [enabled: on, id: 0] }
// LevoitHumidifier hook: state keys kept across Save Preferences (updated() clears the rest).
List preservedStateKeys(){ [] }
// LevoitHumidifier hook after a successful power write: nothing else changes with power here.
void afterPowerWrite(boolean on){ }


// ---------- Mode ----------
// CROSS-CHECK [pyvesync LUH-A602S-WUS.yaml (commit c98729c) / pyvesync PR #505]:
//   Decision: expose three user-facing modes (auto, sleep, manual).
//     Write-path: try-canonical-then-fallback-with-fingerprint-cache (multi-firmware support).
//       - Canonical payload: {mode: "auto"} (per LUH-A602S-WUS.yaml fixture).
//       - Alternate payload: {mode: "humidity"} (per PR #505, LUH-A602S-WEU/-WEUR firmware).
//     On first setMode("auto") call:
//       1. Try canonical "auto" payload. Inner code 0 => cache state.firmwareVariant = "std".
//       2. If rejected (inner code != 0), try alternate "humidity" payload once. Inner code 0 =>
//          cache state.firmwareVariant = "alt". Both rejected => logError.
//     On subsequent setMode("auto") calls:
//       - "std" cached => go directly to "auto" payload (no retry overhead).
//       - "alt" cached => go directly to "humidity" payload (no retry overhead).
//     state.firmwareVariant is cleared in updated() so firmware updates get re-detected.
//   Read-path: normalize "auto", "autoPro", "humidity" -> "auto" in user-facing attribute.
//     This ensures the mode attribute is consistent across firmware variants.
//   Source: https://github.com/webdjoe/pyvesync/pull/505 (pyvesync PR #505, closed without merging 2026-07-11);
//     https://raw.githubusercontent.com/webdjoe/pyvesync/master/src/tests/api/
//       vesynchumidifier/LUH-A602S-WUS.yaml (commit c98729c, set_auto_mode payload).
//   Refutation: community user reports auto mode broken even after fallback to "humidity"
//     --> both canonical and alternate have been tried; log the error with both inner codes;
//     user likely has a third firmware variant not yet mapped.
// Classic 300S / OasisMist 450S payload: {mode: <value>} -- NOT {workMode: <value>}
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
        // sleep and manual have no known firmware variant issue -- send directly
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
// payloadValue -- the 'mode' field value being sent to the device API ("auto" or "humidity").
// userMode     -- the canonical user-facing mode string to emit if successful ("auto").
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
// CROSS-CHECK [pyvesync device_map.py LUH-A602S entry]:
//   mist_levels = list(range(1, 10)) -> 1-9.
//   Payload: {id:0, level:N, type:'mist'} -- same as Classic 300S and OasisMist 450S.
//   NOT levelIdx/virtualLevel/levelType (Superior 6000S style).
// setVirtualLevel payload: {id: 0, level: N, type: 'mist'}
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
// CROSS-CHECK [pyvesync vesynchumidifier.py ~line 328 (known bug) / VeSyncLV600S class]:
//   Decision: level=0 sets warmMistEnabled="off"; level 1-3 sets warmMistEnabled="on".
//     This is the CORRECT semantic -- mirrors VeSyncLV600S class logic, not the buggy
//     VeSyncHumid200300S class logic.
//   Rationale: pyvesync VeSyncHumid200300S.set_warm_level() sets warm_mist_enabled=True
//     unconditionally even when level=0, which is a bug. The VeSyncLV600S class has the
//     correct version: warm_mist_enabled = (warm_level > 0). The real device almost certainly
//     behaves correctly (level=0 = warm mist off, matching the "Heat Off" physical button
//     position). We trust the corrected LV600S logic over the bugged 200300S logic.
//     NOTE: this driver targets LUH-A602S (VeSyncHumid200300S class), not LUH-A603S
//     (VeSyncLV600S class). Despite the class difference, the warm-mist level=0 behavior
//     is expected to be identical hardware-side. We apply the LV600S class's correct
//     level=0 semantics regardless of which pyvesync class we're under.
//   Source: pyvesync vesynchumidifier.py VeSyncHumid200300S.set_warm_level() (~line 328,
//     bug: always sets warm_mist_enabled=True); same file VeSyncLV600S class (correct:
//     warm_mist_enabled = warm_level > 0). Cross-confirmed by OasisMist 450S CROSS-CHECK.
//   Refutation: community user with LUH-A602S reports level=0 still produces warm mist
//     (device ignores level=0 and stays on) --> reverse the logic; always set warmMistEnabled
//     from warm_enabled field.
// setVirtualLevel payload: {id: 0, level: N, type: 'warm'}
// Valid range: 0-3 (0 = warm mist off; 1-3 = warm intensity levels)
def setWarmMistLevel(level){
    if (!requireNotNull(level, "setWarmMistLevel")) return
    logDebug "setWarmMistLevel(${level})"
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
// CROSS-CHECK [pyvesync device_map.py LUH-A602S entry]:
//   Decision: clamp target humidity to 30-80%. The LUH-A602S entry in device_map.py
//     does not override humidity_min from the VeSyncHumid200300S base class (which is 30).
//   OasisMist 450S has firmware floor of 40 (pyvesync issue #296); that issue is specific
//     to OasisMist 450S hardware. LV600S device_map.py shows no humidity_min override,
//     so we use the base class 30 floor.
//   Source: https://github.com/webdjoe/pyvesync/blob/master/src/pyvesync/device_map.py
//     (LUH-A602S HumidifierMap entry -- no humidity_min override).
//   Refutation: community user with LUH-A602S reports values below 40 are rejected
//     with API error 11003000 --> raise floor to 40 (matches OasisMist 450S behavior).
//   Resolution: floor kept at 30 (pre-v2.7 behavior preserved) pending a second community
//     confirmation. To act on the refutation, change to doSetTargetHumidity(percent, 40, 80).
// Shared body via lib; delegator preserves method-presence semantics.
def setHumidity(percent) { doSetTargetHumidity(percent) }

// ---------- Display ----------
// setDisplay payload: {state: bool} -- NOT {screenSwitch: int} (Superior 6000S).
// Same as Classic 300S and OasisMist 450S (all VeSyncHumid200300S class).
// Shared body via lib; delegator preserves method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setDisplay(onOff) { doSetDisplayStateSwitch(onOff) }

// ---------- Auto-stop ----------
// setAutomaticStop payload: {enabled: bool} -- NOT {autoStopSwitch: int} (Superior 6000S).
// Same as Classic 300S and OasisMist 450S (all VeSyncHumid200300S class).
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
    def r = peelEnvelope(status)
    // Diagnostic raw dump -- gated by debugOutput. Keep for ongoing field diagnostics.
    logDebug "applyStatus raw r keys=${r?.keySet()}, values=${r}"

    // ---- Power ----
    // LV600S response uses `enabled` (boolean), NOT `powerSwitch` (int)
    // Same humidifier shape as Classic 300S / OasisMist 450S (all VeSyncHumid200300S class)
    def enabledRaw = r.enabled
    boolean powerOn = asBool(enabledRaw)
    emitSwitchState(powerOn)

    // ---- Humidity ----
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // ---- Target humidity -- from configuration.auto_target_humidity ----
    // Same nested location as Classic 300S and OasisMist 450S (VeSyncHumid200300S class)
    Integer targetH = null
    if (r.configuration instanceof Map && r.configuration.auto_target_humidity != null) {
        targetH = r.configuration.auto_target_humidity as Integer
    }
    if (targetH != null) device.sendEvent(name:"targetHumidity", value: targetH)

    // ---- Mode ----
    // CROSS-CHECK [pyvesync PR #505 / LUH-A602S-WUS.yaml]:
    //   Read path: normalize all firmware-reported auto variants to user-facing "auto".
    //     Firmware may report "auto" (US std), "autoPro" (some devices), or "humidity"
    //     (EU firmware per PR #505) when the device is in auto mode. All three are
    //     normalized to "auto" for user-facing consistency. sleep and manual pass through.
    //   Rationale: the user chose "auto" from the driver's command; seeing "humidity" or
    //     "autoPro" as the attribute value is confusing and breaks rule-based automations
    //     that check mode == "auto". Normalizing on the read path provides a stable contract.
    //   Refutation: community user reports a legitimate firmware mode value besides auto/sleep/
    //     manual that we're incorrectly normalizing --> add it to the normalization exclusion
    //     list and emit as-received; file a pyvesync issue.
    String rawMode = (r.mode ?: "manual") as String
    // Normalize all known auto-mode firmware aliases to "auto"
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
    // CROSS-CHECK [pyvesync vesynchumidifier.py ~328 (known bug) / VeSyncLV600S class]:
    //   Decision: derive warmMistEnabled from warm_level value (level > 0 = on), NOT from
    //     warm_enabled boolean field. This mirrors the correct VeSyncLV600S logic and
    //     guards against the pyvesync VeSyncHumid200300S bug where warm_enabled=True is
    //     emitted even when warm_level=0.
    //   See setWarmMistLevel() CROSS-CHECK block above for full rationale.
    // warm_enabled and warm_level are top-level response fields (ClassicLVHumidResult)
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
    // CROSS-CHECK [HA cross-check finding #8 / Classic 300S precedent]:
    //   Decision: read 'display' first, then fall back to 'indicator_light_switch', then
    //     configuration.display.
    //   Rationale: same defensive chain as Classic 300S (same VeSyncHumid200300S class).
    //     'display' is the canonical response key. 'indicator_light_switch' is a legacy
    //     alias present on some Classic 200S and older 300S firmware variants; retained as
    //     defensive fallback. LV600S is expected to use 'display', but as a preview driver
    //     without live hardware we retain the full fallback chain.
    //   Source: Classic 300S CROSS-CHECK HA finding #8 (same class, same field expectation).
    //   Refutation: community user reports 'display' absent and neither fallback works -->
    //     investigate firmware variant and add a new key to the chain.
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

    // NOTE: LV600S has NO night-light hardware.
    // night_light_brightness is not parsed and no nightlight events are emitted.
    // pyvesync device_map.py LUH-A602S features=[WARM_MIST, AUTO_STOP] -- no NIGHTLIGHT entry.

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
