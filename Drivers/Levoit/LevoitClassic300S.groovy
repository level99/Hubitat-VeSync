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
 *  Levoit Classic 300S Humidifier (LUH-A601S) — Hubitat driver
 *
 *  Targets:    Classic300S (device name), LUH-A601S-WUSB, LUH-A601S-AUSW
 *  Marketing:  Levoit Classic 300S Smart Humidifier
 *  Reference:  pyvesync VeSyncHumid200300S + Classic300S.yaml fixture
 *              https://github.com/webdjoe/pyvesync
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-12-13: v2.11 applyStatus normalizes the firmware auto aliases "humidity"/"autoPro" to
 *                      "auto" (mode attribute, state.mode and info tile), matching the rest of the
 *                      VeSyncHumid200300S family.
 *    2026-04-29: v2.4  Added captureDiagnostics command + diagnostics attribute via
 *                      LevoitDiagnostics library. Added recordError() ring-buffer calls at
 *                      all logError sites.
 *    2026-04-26: v2.0  Community fork initial release (Dan Cox). Built from canonical pyvesync
 *                      payloads (Classic300S.yaml fixture + call_json_humidifiers.py + HA PR
 *                      #137544 production-reality findings). Capabilities: Switch,
 *                      RelativeHumidityMeasurement, Sensor, Actuator, Refresh. Setters: setMode
 *                      (auto/sleep/manual), setMistLevel (1-9), setHumidity (30-80%), setDisplay,
 *                      setAutoStop, setNightLight (off/dim/bright — discrete 3-step per HA #137544),
 *                      toggle. Reads humidity, targetHumidity, mistLevel, waterLacks, displayOn,
 *                      autoStopEnabled, autoStopReached, humidityHigh, nightLight,
 *                      nightLightBrightness. Switch payload uses humidifier shape {enabled, id:0},
 *                      NOT purifier shape {powerSwitch, switchIdx}. setVirtualLevel uses
 *                      {id:0, level:N, type:'mist'}. display field aliased from indicator_light_switch
 *                      on legacy firmware variants. Foundation driver for OasisMist 450S US extension.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitHumidifier

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit Classic 300S Humidifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.1] Levoit Classic 300S (LUH-A601S) humidifier — mist 1-9, target humidity, auto/sleep/manual modes, night-light (off/dim/bright), auto-stop, display; canonical pyvesync payloads",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "RelativeHumidityMeasurement"    // current ambient humidity
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"

        attribute "mode",                "string"   // auto | sleep | manual
        attribute "mistLevel",           "number"   // 0-9 (0 = inactive)
        attribute "targetHumidity",      "number"   // 30-80 %
        attribute "waterLacks",          "string"   // yes | no
        attribute "nightLight",          "string"   // off | dim | bright  (HA finding #9)
        attribute "nightLightBrightness","number"   // 0 | 50 | 100  (raw API value)
        attribute "displayOn",           "string"   // on | off
        attribute "autoStopEnabled",     "string"   // on | off
        attribute "autoStopReached",     "string"   // yes | no
        attribute "humidityHigh",        "string"   // yes | no
        attribute "info",                "string"   // HTML summary for dashboard tiles
        attribute "diagnostics",         "string"
        // "true" | "false" — parent marks "false" after 3 self-heal attempts fail; flips back to "true" on first successful poll (BP21)
        attribute "online",              "string"

        command "setMode",         [[name:"Mode*",        type:"ENUM",   constraints:["auto","sleep","manual"]]]
        command "setMistLevel",    [[name:"Level*",        type:"NUMBER", description:"1-9"]]
        command "setHumidity",     [[name:"Percent*",      type:"NUMBER", description:"30-80"]]
        command "setNightLight",   [[name:"Level*",        type:"ENUM",   constraints:["off","dim","bright"]]]
        command "setDisplay",      [[name:"On/Off*",       type:"ENUM",   constraints:["on","off"]]]
        command "setAutoStop",     [[name:"On/Off*",       type:"ENUM",   constraints:["on","off"]]]
        command "toggle"
        command "captureDiagnostics"
    }

    preferences {
        input "descriptionTextEnable", "bool", title: "Enable descriptive (info-level) logging?", defaultValue: true
        input "debugOutput",           "bool", title: "Enable debug logging?",                    defaultValue: false
    }
}

// ---------- Lifecycle, refresh, toggle, update (0/1/2-arg), hubBypass, httpOk ----------
// Provided by #include level99.LevoitHumidifier (LevoitHumidifierLib.groovy).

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
// BP24: SHOULD-ON — asking an off device to change mode auto-turns it on (ensureSwitchOn below,
//   after validation). Matches speed/level setters; pyvesync set_mode has no power gate.
def setMode(mode){
    logDebug "setMode(${mode})"
    if (!requireNonEmptyEnum(mode, "setMode")) return
    String m = (mode as String).trim().toLowerCase()
    // Validate BEFORE ensureSwitchOn() so invalid input does not auto-turn on an off device.
    if (!(m in ["auto","sleep","manual"])) { logError "Invalid mode: ${m}"; recordError("Invalid mode: ${m}", [method:"setHumidityMode"]); return }
    ensureSwitchOn()
    // BP30 Layer 3: drop an identical mode write issued within the storm dedup window. An
    // out-of-window re-request always fires, so a drifted cloud state stays correctable from
    // Hubitat (see isDuplicateWrite). The turningOn/powerOnPending guard keeps an in-flight
    // power-on's establishment write from being suppressed. Layers 1+2 are the primary storm fix.
    if (stormDuplicate("mode", m, "setMode")) return false
    // Classic 300S uses {mode: <value>}, NOT {workMode: <value>} (Superior 6000S difference)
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

// ---------- Mist level ----------
// CROSS-CHECK [pyvesync device_map.py LUH-A601S entry / ST+HB homebridge-levoit-humidifiers]:
//   Decision: expose mist range 1-9 (NOT 1-3, even though the physical button has only 3 steps).
//   Rationale: pyvesync device_map.py confirms LUH-A601S mist_levels=9; the VeSync app also
//     exposes 9 levels via the cloud UI. homebridge-levoit-humidifiers independently sets
//     mistLevels:9 for Classic300S. The physical button is a 3-step subset; the API is 1-9.
//   Source: https://github.com/webdjoe/pyvesync/blob/master/src/pyvesync/device_map.py
//     (LUH-A601S HumidifierMap entry, mist_levels=9);
//     https://github.com/RaresAil/homebridge-levoit-humidifiers (Classic300S config).
//   Refutation: community user confirms the device rejects levels 4-9 with an API error -->
//     reduce range to 1-3.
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
    def resp = hubBypass("setVirtualLevel", [id: 0, level: clamped, type: "mist"], "setVirtualLevel(${clamped})")
    if (httpOk(resp)) {
        state.mistLevel = clamped
        device.sendEvent(name:"mistLevel", value: clamped)
        logInfo "Mist level: ${clamped}"
    } else {
        reportWriteError("Mist level write failed: ${clamped}", [method:"setVirtualLevel"])
    }
}

// ---------- Target humidity ----------
// setTargetHumidity payload: {target_humidity: N} — note underscore, not camelCase.
// Shared body via lib; delegator preserves method-presence semantics.
def setHumidity(percent) { doSetTargetHumidity(percent) }

// ---------- Display ----------
// setDisplay payload: {state: bool} — NOT {screenSwitch: int} (Superior 6000S difference).
// Shared body via lib; delegator preserves method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setDisplay(onOff) { doSetDisplayStateSwitch(onOff) }

// ---------- Auto-stop ----------
// setAutomaticStop payload: {enabled: bool} — NOT {autoStopSwitch: int} (Superior 6000S difference).
// Shared body via lib; delegator preserves method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setAutoStop(onOff) { doSetAutoStopEnabled(onOff) }

// ---------- Night-light (HA finding #9 — discrete 3-step only) ----------
// CROSS-CHECK [HA PR #137544 / ST+HB homebridge-levoit-humidifiers]:
//   Decision: expose night-light as 3-step discrete enum: off/dim/bright = 0/50/100.
//     Values outside {0, 50, 100} are rejected with logError.
//   Rationale: HA PR #137544 author physically tested the Classic 300S and confirmed only
//     0, 50, and 100 are accepted; arbitrary values (e.g. 25, 75) are rejected by the device.
//     homebridge-levoit-humidifiers uses a continuous 0-100 slider, which CONTRADICTS the HA
//     author's physical test. We take the more conservative approach matching empirical evidence.
//   Source: https://github.com/home-assistant/core/pull/137544 (HA Classic300S humidifier PR,
//     HA cross-check finding #9, 2026-04-26).
//   Refutation: community user reports values like 25 or 75 actually take effect on their
//     device --> broaden to continuous range or add the intermediate values to the enum.
// Accepts enum "off" | "dim" | "bright". Rejects anything outside the 3-step table.
// Request payload: {night_light_brightness: 0|50|100}
//
// No C3 idempotency gate: this is a three-state enum setter ("off"/"dim"/"bright"), not
// a boolean on/off toggle. It is not classified as an on/off setter in the C3 gate scope.
def setNightLight(level){
    logDebug "setNightLight(${level})"
    if (!requireNonEmptyEnum(level, "setNightLight")) return
    String lvlStr = (level as String).trim().toLowerCase()
    // Night-light is discrete 3-step only (HA finding #9 -- physical device constraint)
    Map nlNameToInt = [off: 0, dim: 50, bright: 100]
    if (!nlNameToInt.containsKey(lvlStr)) {
        logError "Invalid nightLight value '${lvlStr}' -- must be one of: off, dim, bright"
        recordError("Invalid nightLight value '${lvlStr}'", [method:"setNightLightBrightness"])
        return
    }
    Integer brightness = nlNameToInt[lvlStr]
    def resp = hubBypass("setNightLightBrightness", [night_light_brightness: brightness], "setNightLightBrightness(${brightness})")
    if (httpOk(resp)) {
        state.nightLight = lvlStr
        device.sendEvent(name:"nightLight", value: lvlStr)
        device.sendEvent(name:"nightLightBrightness", value: brightness)
        logInfo "Night light: ${lvlStr}"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Night light write failed: ${lvlStr}", resp, [method:"setNightLightBrightness"])
    }
}

// ---------- applyStatus ----------
def applyStatus(status){
    logDebug "applyStatus()"

    // BP16 watchdog: auto-disable debugOutput after 30 min even across hub reboots.
    // Placed here so all three update() entry points (0-arg, 1-arg, 2-arg) trigger it.
    ensureDebugWatchdog()

    seedPrefs()
    def r = peelEnvelope(status)
    // Diagnostic raw dump — gated by debugOutput. Keep for ongoing field diagnostics.
    logDebug "applyStatus raw r keys=${r?.keySet()}, values=${r}"

    // ---- Power ----
    // Classic 300S response uses `enabled` (boolean), NOT `powerSwitch` (int)
    def enabledRaw = r.enabled
    boolean powerOn = asBool(enabledRaw)
    emitSwitchState(powerOn)

    // ---- Humidity ----
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // ---- Target humidity — from configuration.auto_target_humidity (BP note) ----
    // The top-level response may not include targetHumidity directly; it lives under
    // configuration.auto_target_humidity per the pyvesync ClassicConfig model.
    Integer targetH = null
    if (r.configuration instanceof Map && r.configuration.auto_target_humidity != null) {
        targetH = r.configuration.auto_target_humidity as Integer
    }
    if (targetH != null) device.sendEvent(name:"targetHumidity", value: targetH)

    // ---- Mode ----
    // Read path: normalize the firmware auto aliases "humidity"/"autoPro" to "auto", matching
    // every sibling in the VeSyncHumid200300S family (Classic 200S, Dual 200S, LV600S,
    // OasisMist 450S), so rules that check mode == "auto" keep working whichever alias the
    // firmware reports. sleep and manual pass through as-received.
    // This normalization is read-only and defensive: setMode has no auto -> "humidity" write
    // fallback (unlike LV600S / Dual 200S / OasisMist 450S), because the Classic 300S, like the
    // Classic 200S, is sold only as US SKUs, with no known firmware that refuses {mode:"auto"}.
    String rawMode = (r.mode ?: "manual") as String
    String userMode = (rawMode in ["humidity", "autoPro"]) ? "auto" : rawMode
    state.mode = userMode
    device.sendEvent(name:"mode", value: userMode)

    // ---- Mist level — use mist_virtual_level (active running level) ----
    // mist_level = last-set manual level; mist_virtual_level = currently active
    // Prefer mist_virtual_level for the attribute, which reflects what's actually running
    Integer mistVirtual = null
    if (r.mist_virtual_level != null) {
        mistVirtual = r.mist_virtual_level as Integer
    } else if (r.mist_level != null) {
        mistVirtual = r.mist_level as Integer
    }
    // BP#6: clamp the active mist level to 0 when off (retains last-set value while off).
    mistVirtual = clampOffLevel(mistVirtual, powerOn)
    if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)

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

    // ---- Auto-stop enabled — from configuration.automatic_stop ----
    Boolean autoStopEnabled = null
    if (r.configuration instanceof Map && r.configuration.automatic_stop != null) {
        def asRaw = r.configuration.automatic_stop
        autoStopEnabled = asBool(asRaw)
    }
    if (autoStopEnabled != null) device.sendEvent(name:"autoStopEnabled", value: autoStopEnabled ? "on" : "off")

    // ---- Display (HA finding #8 -- field aliasing) ----
    // CROSS-CHECK [HA cross-check finding #8 / HA Classic300S fixture humidifier-detail.json]:
    //   Decision: read `display` first, then fall back to `indicator_light_switch`, then
    //     fall back to configuration.display.
    //   Rationale: `display` is the canonical response key per real-device HA captures.
    //     `indicator_light_switch` is an older alias present on Classic 200S and some Classic
    //     300S firmware variants; retained as a defensive fallback. configuration.display is a
    //     tertiary fallback if both top-level keys are absent.
    //   Source: HA vesync integration cross-check finding #8 (2026-04-26); real-device
    //     humidifier-detail.json fixture in HA tests/components/vesync/fixtures/.
    //   Refutation: community user reports response includes neither `display` nor
    //     `indicator_light_switch` --> add a debug-level log about the missing field and
    //     investigate whether a new firmware key is in play.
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

    // ---- Night-light (HA finding #9 -- discrete 3-step: 0=off, 50=dim, 100=bright) ----
    // CROSS-CHECK [HA PR #137544 / ST+HB homebridge-levoit-humidifiers]:
    //   Decision: map {0->off, 50->dim, 100->bright}; snap unexpected values to "off".
    //   Rationale: see setNightLight() citation above. Same empirical basis -- HA author's
    //     physical test confirmed only these 3 values are valid. Snapping to "off" on
    //     unexpected parse (rather than crashing or emitting raw) matches the conservative
    //     approach and keeps the attribute consistent with the setter enum.
    //   Refutation: community user reports night_light_brightness=25 in a real API response
    //     --> broaden the mapping or log the intermediate value as-received.
    if (r.night_light_brightness != null) {
        Integer nlRaw = r.night_light_brightness as Integer
        Map nlIntToName = [0: "off", 50: "dim", 100: "bright"]
        String nlName = nlIntToName[nlRaw]
        if (nlName == null) {
            // Unexpected value -- snap to "off" with a debug note (per HA production findings)
            logDebug "applyStatus: unexpected night_light_brightness=${nlRaw}, snapping to 'off'"
            nlName = "off"
            nlRaw = 0
        }
        device.sendEvent(name:"nightLight", value: nlName)
        device.sendEvent(name:"nightLightBrightness", value: nlRaw)
    }

    // ---- Info HTML (use local variables — avoids device.currentValue race; BP#7) ----
    def parts = []
    if (r.humidity != null) parts << "Humidity: ${r.humidity as Integer}%"
    if (targetH != null)    parts << "Target: ${targetH}%"
    if (mistVirtual != null) parts << "Mist: ${mistVirtual > 0 ? 'L'+mistVirtual+' (1-9)' : 'off'}"
    parts << "Mode: ${userMode}"
    parts << "Water: ${waterLacksStr == 'yes' ? 'empty' : 'ok'}"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).
// installed, updated, uninstalled, initialize, refresh, toggle,
// update (0/1/2-arg), hubBypass, httpOk
// provided by #include level99.LevoitHumidifier (LevoitHumidifierLib.groovy).

// ------------- END -------------
