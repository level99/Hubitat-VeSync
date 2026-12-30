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
 *  Levoit OasisMist 1000S Humidifier (LUH-M101S-WUS / LUH-M101S-WUSR / LUH-M101S-WEUR)
 *
 *  Targets:    OasisMist 1000S US: LUH-M101S-WUS, LUH-M101S-WUSR
 *              OasisMist 1000S EU: LUH-M101S-WEUR (adds NIGHTLIGHT + NIGHTLIGHT_BRIGHTNESS)
 *              All three model codes route to this single driver.
 *  Marketing:  Levoit OasisMist 1000S Humidifier / Oasismist Series
 *  pyvesync:   VeSyncHumid1000S class (inherits VeSyncHumid200300S; overrides key methods)
 *  Reference:  pyvesync device_map.py + devices/vesynchumidifier.py VeSyncHumid1000S class
 *              LUH-M101S-WUS.yaml + LUH-M101S-WEUR.yaml pyvesync test fixtures
 *              https://github.com/webdjoe/pyvesync
 *
 *  CROSS-CHECK [pyvesync device_map.py / VeSyncHumid1000S class]:
 *    How the 1000S differs from ALL sibling classes:
 *
 *    vs VeSyncHumid200300S (Classic 300S LUH-A601S-*, OasisMist 450S LUH-O451S-*,
 *       LV600S A602S LUH-A602S-*, Dual 200S LUH-D301S-*):
 *      - Switch: {powerSwitch: int, switchIdx: 0} NOT {enabled: bool, id: 0}
 *      - Mode: {workMode: value} NOT {mode: value}
 *      - Mist level: API method 'setVirtualLevel', payload
 *        {levelIdx: 0, virtualLevel: N, levelType: 'mist'} NOT {id, level, type}.
 *        pyvesync <=3.4.2 sent method 'virtualLevel', which the cloud rejects
 *        (fixed upstream in pyvesync 3.5.1, PR #566).
 *      - Target humidity: {targetHumidity: N} top-level camelCase NOT nested
 *        {configuration: {auto_target_humidity: N}} snake_case
 *      - Display: {screenSwitch: int} NOT {state: bool}
 *      - Auto-stop: {autoStopSwitch: int} NOT {enabled: bool} + NOT method setAutomaticStop
 *      - Response: camelCase top-level fields (powerSwitch, workMode, virtualLevel,
 *        targetHumidity, waterLacksState, screenSwitch) NOT snake_case
 *      - NO warm mist hardware (no warm_level / warm_enabled fields)
 *
 *    vs VeSyncHumid200S (Classic 200S 'Classic200S'):
 *      - Same V2-style payload divergences from VeSyncHumid200300S base (see above)
 *      - Classic 200S still uses {enabled, id} for switch; 1000S uses {powerSwitch, switchIdx}
 *      - Classic 200S display = setIndicatorLightSwitch; 1000S display = setDisplay{screenSwitch}
 *
 *    vs VeSyncLV600S (LV600S Hub Connect LUH-A603S-WUS):
 *      - Both use camelCase V2-style payloads; 1000S auto mode wire value is 'auto'
 *        (LV600S Hub Connect uses 'humidity' for auto — different mist_modes mapping)
 *      - 1000S has NIGHTLIGHT/NIGHTLIGHT_BRIGHTNESS features on EU variant; A603S does not
 *      - 1000S has AUTO_STOP; A603S does not
 *      - 1000S has NO warm mist; A603S has warm mist via setLevel
 *
 *    Nightlight gating:
 *      US/WUSR variants: features=[AUTO_STOP] only — no nightlight hardware.
 *        nightLight nested object will be absent from API response.
 *      EU/WEUR variant:  features=[NIGHTLIGHT, NIGHTLIGHT_BRIGHTNESS, AUTO_STOP].
 *        nightLight = {nightLightSwitch: 0|1, brightness: 0-100} in API response.
 *      Both variants: nightLight attributes are passive read-only. Driver exposes
 *        setNightlight command (sets nightLightSwitch + brightness together).
 *        Runtime-gated: non-WEU users see the command but it no-ops with INFO log.
 *        Capability "SwitchLevel" NOT declared; nightlight is a separate named attribute.
 *
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-05-03: v2.5  setDisplay + setAutoStop methods extracted to LevoitHumidifierLib
 *                       (now shared with OM1000S/Sprout/Sup6000S).
 *    2026-05-03: v2.4.2  Phase 4 Round 5 — migrated to LevoitHumidifierLib (11 shared methods
 *                        removed from driver). BP24-B ensureSwitchOn() on setMistLevel. BP18
 *                        requireNotNull on setDisplay + setAutoStop. C3 state-change gate on setDisplay.
 *    2026-04-29: v2.4  Phase 5 — captureDiagnostics + error ring-buffer via LevoitDiagnosticsLib.
 *    2026-04-28: v2.2.1  Initial release. US + EU OasisMist 1000S in a single driver.
 *                        pyvesync VeSyncHumid1000S class. V2-style payload conventions.
 *                        EU nightlight gated at runtime on state.deviceType == "LUH-M101S-WEUR".
 *                        Ships as [PREVIEW] — no maintainer hardware. Built from
 *                        pyvesync fixtures (LUH-M101S-WUS.yaml + LUH-M101S-WEUR.yaml)
 *                        and VeSyncHumid1000S class implementation. See CROSS-CHECK above.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitHumidifier

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit OasisMist 1000S Humidifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.3] Levoit OasisMist 1000S (LUH-M101S-WUS/-WUSR/-WEUR) — mist 1-9, target humidity 30-80%, auto/sleep/manual modes, auto-stop, display; WEUR adds nightlight (runtime-gated). pyvesync VeSyncHumid1000S class; V2-style payloads (powerSwitch/workMode/virtualLevel). No warm mist.",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "RelativeHumidityMeasurement"    // humidity attribute
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"

        attribute "mode",               "string"    // auto | sleep | manual
        attribute "mistLevel",          "number"    // 0-9 (0 = inactive when off)
        attribute "targetHumidity",     "number"    // 30-80 %
        attribute "waterLacks",         "string"    // yes | no
        attribute "displayOn",          "string"    // on | off
        attribute "autoStopEnabled",    "string"    // on | off  (writable via setAutoStop)
        attribute "autoStopReached",    "string"    // yes | no  (read-only — device-triggered)
        // Nightlight: declared for all variants (Hubitat static-metadata limitation).
        // Commands gate at runtime on state.deviceType == "LUH-M101S-WEUR".
        // Non-WEUR users see these on device page; they no-op with INFO log.
        attribute "nightlightOn",       "string"    // on | off  (WEUR only; passive on US/WUSR)
        attribute "nightlightBrightness", "number"  // 0-100     (WEUR only; passive on US/WUSR)
        attribute "info",               "string"    // HTML tile summary

        command "setMode",              [[name:"Mode*",    type:"ENUM",   constraints:["auto","sleep","manual"]]]
        command "setMistLevel",         [[name:"Level*",   type:"NUMBER", description:"1-9"]]
        command "setHumidity",          [[name:"Percent*", type:"NUMBER", description:"30-80"]]
        command "setDisplay",           [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        command "setAutoStop",          [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]]]
        // Nightlight (WEUR only -- runtime-gated; no-ops with INFO log on US/WUSR)
        command "setNightlight",        [[name:"On/Off*",  type:"ENUM",   constraints:["on","off"]],
                                         [name:"Brightness", type:"NUMBER", description:"0-100 (0=off)"]]
        command "toggle"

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

// ---------- Power ----------
// Power on/off provided by #include level99.LevoitHumidifier; payload supplied via this hook.
// VeSyncHumid1000S toggle_switch: {powerSwitch: int(toggle), switchIdx: 0}
// Different from VeSyncHumid200300S which uses {enabled: bool, id: 0}
Map powerPayload(boolean on){ [powerSwitch: on ? 1 : 0, switchIdx: 0] }
// LevoitHumidifier hook: state keys kept across Save Preferences (updated() clears the rest).
List preservedStateKeys(){ [] }
// LevoitHumidifier hook after a successful power write: nothing else changes with power here.
void afterPowerWrite(boolean on){ }

// toggle: provided by #include level99.LevoitHumidifier

// ---------- Mode ----------
// VeSyncHumid1000S set_mode: {workMode: mist_modes[mode]}
// Mist modes: auto->'auto', sleep->'sleep', manual->'manual' (straight mapping, unlike A603S).
// No firmware-variant issue documented for 1000S (canonical pyvesync fixture uses 'auto').
// BP24: SHOULD-ON — asking an off device to change mode auto-turns it on (matches speed/level
//   setters; pyvesync set_mode has no power gate and sets device ON on success). ensureSwitchOn()
//   runs AFTER validation so invalid input cannot wake an off device.
def setMode(mode){
    logDebug "setMode(${mode})"
    if (!requireNonEmptyEnum(mode, "setMode")) return
    String m = (mode as String).trim().toLowerCase()
    if (!(m in ["auto","sleep","manual"])) { logError "Invalid mode: ${m} -- must be: auto, sleep, manual"; recordError("Invalid mode: ${m}", [method:"setHumidityMode"]); return }
    ensureSwitchOn()
    // BP30 Layer 3: drop an identical mode write issued within the storm dedup window. An
    // out-of-window re-request always fires, so a drifted cloud state stays correctable from
    // Hubitat (see isDuplicateWrite). The turningOn/powerOnPending guard keeps an in-flight
    // power-on's establishment write from being suppressed. Layers 1+2 are the primary storm fix.
    if (stormDuplicate("mode", m, "setMode")) return false
    def resp = hubBypass("setHumidityMode", [workMode: m], "setHumidityMode(${m})")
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
// VeSyncHumid1000S set_mist_level: API method 'setVirtualLevel',
// payload {levelIdx: 0, virtualLevel: N, levelType: 'mist'}.
// pyvesync <=3.4.2 sent method 'virtualLevel', which the VeSync cloud rejects, so the write
// always failed; fixed upstream in pyvesync 3.5.1 (PR #566). Note 'virtualLevel' is still the
// correct payload/response FIELD name -- only the method name was wrong.
// Different field names from VeSyncHumid200300S ({id, level, type}).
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
    def resp = hubBypass("setVirtualLevel", [levelIdx: 0, virtualLevel: clamped, levelType: "mist"], "setVirtualLevel(mist,${clamped})")
    if (httpOk(resp)) {
        state.mistLevel = clamped
        device.sendEvent(name:"mistLevel", value: clamped)
        logInfo "Mist level: ${clamped}"
    } else {
        reportWriteError("Mist level write failed: ${clamped}", [method:"setVirtualLevel"])
    }
}

// ---------- Target humidity ----------
// VeSyncHumid1000S set_humidity: {targetHumidity: N} -- top-level camelCase.
// Different from VeSyncHumid200300S: {target_humidity: N} (which nests under configuration).
// Range: 30-80% per pyvesync device_map.py (no custom humidity_min for this model family).
def setHumidity(percent){
    logDebug "setHumidity(${percent})"
    if (!requireNotNull(percent, "setHumidity")) return
    Integer p = safeIntArg(percent, 0)
    if (p <= 0) { logWarn "setHumidity called with ${p} -- 0% is not a valid target humidity; ignoring"; return }
    p = Math.max(30, Math.min(80, p))
    def resp = hubBypass("setTargetHumidity", [targetHumidity: p], "setTargetHumidity(${p})")
    if (httpOk(resp)) {
        state.targetHumidity = p
        device.sendEvent(name:"targetHumidity", value: p)
        logInfo "Target humidity: ${p}%"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Target humidity write failed: ${p}", resp, [method:"setTargetHumidity"])
    }
}

// V2-line shared body via lib; delegators preserve method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setDisplay(onOff) { doSetDisplayScreenSwitch(onOff) }
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setAutoStop(onOff) { doSetAutoStopSwitch(onOff) }

// ---------- Nightlight (WEUR only -- runtime-gated) ----------
// CROSS-CHECK [pyvesync device_map.py VeSyncHumid1000S WEUR entry]:
//   WEUR features=[NIGHTLIGHT, NIGHTLIGHT_BRIGHTNESS, AUTO_STOP].
//   US/WUSR features=[AUTO_STOP] only -- no nightlight hardware.
//
//   TWO distinct API methods (pyvesync VeSyncHumid1000S):
//     toggle_nightlight()         → POST setNightLightStatus {nightLightSwitch: int}
//                                   Pure on/off; does NOT set brightness.
//     set_nightlight_brightness() → POST setLightStatus {brightness: N, nightLightSwitch: int}
//                                   Sets brightness 0-100 AND nightLightSwitch (0 if brightness=0).
//
//   setNightlight(onOff) with no brightness arg → setNightLightStatus (toggle path).
//   setNightlight(onOff, brightness) with explicit brightness → setLightStatus (brightness path).
//   brightness=0 via setLightStatus means nightlight off (nightLightSwitch=0).
//   No separate RGB: 1000S nightlight is white with brightness control only.
private boolean isNightlightVariant(){
    if (state.deviceType == "LUH-M101S-WEUR") return true
    logInfo "Nightlight not supported on this hardware variant (${state.deviceType ?: 'unknown'}); ignoring command"
    return false
}

// setNightlight: nightlight on/off, with optional brightness control.
//   setNightlight("on")          → setNightLightStatus {nightLightSwitch: 1}  (toggle path)
//   setNightlight("off")         → setNightLightStatus {nightLightSwitch: 0}  (toggle path)
//   setNightlight("on",  70)     → setLightStatus {brightness: 70, nightLightSwitch: 1}
//   setNightlight("off", 0)      → setLightStatus {brightness: 0,  nightLightSwitch: 0}
// On non-WEUR variants: no-ops with INFO log.
//
// No C3 idempotency gate: two calls with the same on/off value but different brightness
// arguments send different payloads to the device. Comparing only the nightlightOn attribute
// would incorrectly suppress a legitimate brightness change that accompanies the same state.
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setNightlight(onOff, brightness = null){
    logDebug "setNightlight(${onOff}, ${brightness})"
    if (!requireNonEmptyEnum(onOff, "setNightlight")) return
    if (!isNightlightVariant()) return
    // BP25: normalize to lowercase before all comparisons.
    String nl = (onOff as String).trim().toLowerCase()
    // BP28: a non-numeric brightness ("abc", a blank Rule Machine slot) must NOT invert an
    // explicit on/off into an OFF write. parseLevelOrNull returns null for non-numeric/empty
    // input, which routes to the on/off toggle path (honoring onOff); a genuinely-numeric value
    // (including an explicit 0) takes the brightness path below, where 0 still means off.
    Integer br = (brightness == null) ? null : parseLevelOrNull(brightness)
    if (br == null) {
        // Pure on/off toggle -- use setNightLightStatus (pyvesync toggle_nightlight path)
        Integer nlSwitch = (canonOnOff(nl) == "on") ? 1 : 0
        def resp = hubBypass("setNightLightStatus", [nightLightSwitch: nlSwitch], "setNightLightStatus(${nl})")
        if (httpOk(resp)) {
            String onOffStr = (nlSwitch == 1) ? "on" : "off"
            device.sendEvent(name:"nightlightOn", value: onOffStr)
            logInfo "Nightlight: ${onOffStr}"
        } else {
            // BP29: device-off => one WARN (expected); any other failure => logError + record.
            reportWriteFailure("Nightlight toggle failed", resp, [method:"setNightLightStatus"])
        }
    } else {
        // Brightness control -- use setLightStatus (pyvesync set_nightlight_brightness path)
        br = Math.max(0, Math.min(100, br))
        // BP25: derive canonical on/off via the same helper the toggle path uses, so a truthy-variant
        // or garbage off arg ("false", "0", "no", "disable") with a positive brightness cannot invert
        // into an ON write. A literal `nl == "off"` check only caught the exact string "off".
        if (canonOnOff(nl) != "on") br = 0
        Integer nlSwitch = (br > 0) ? 1 : 0
        def resp = hubBypass("setLightStatus", [brightness: br, nightLightSwitch: nlSwitch], "setLightStatus(brightness=${br})")
        if (httpOk(resp)) {
            String onOffStr = (nlSwitch == 1) ? "on" : "off"
            device.sendEvent(name:"nightlightOn",         value: onOffStr)
            device.sendEvent(name:"nightlightBrightness", value: br)
            logInfo "Nightlight: ${onOffStr}, brightness=${br}"
        } else {
            reportWriteFailure("Nightlight brightness write failed", resp, [method:"setLightStatus"])
        }
    }
}

// refresh, update (0/1/2-arg): provided by #include level99.LevoitHumidifier

// ---------- applyStatus ----------
def applyStatus(status){
    logDebug "applyStatus()"

    // BP16 watchdog: auto-disable debugOutput after 30 min even across hub reboots.
    ensureDebugWatchdog()

    seedPrefs()

    // Self-seed state.deviceType from parent's stored data value.
    // Guards nightlight runtime-gate without requiring a forced Save Preferences.
    if (!state.deviceType) {
        state.deviceType = device.getDataValue("deviceType") ?: ""
    }

    def r = peelEnvelope(status)
    // Diagnostic raw dump (debugOutput-gated). Keep for ongoing field diagnostics.
    logDebug "applyStatus raw r keys=${r?.keySet()}, values=${r}"

    // ---- Power ----
    // 1000S response: powerSwitch (int 0|1) NOT `enabled` (bool).
    def powerRaw = r.powerSwitch
    boolean powerOn = asBool(powerRaw)
    emitSwitchState(powerOn)

    // ---- Humidity ----
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // ---- Target humidity -- top-level camelCase (unlike VeSyncHumid200300S nested snake_case) ----
    Integer targetH = null
    if (r.targetHumidity != null) targetH = r.targetHumidity as Integer
    if (targetH != null) device.sendEvent(name:"targetHumidity", value: targetH)

    // ---- Mode ----
    // 1000S mist_modes: auto->'auto', sleep->'sleep', manual->'manual' (direct mapping).
    // Still normalize 'humidity' and 'autoPro' defensively (future firmware may vary).
    String rawMode = (r.workMode ?: "manual") as String
    String userMode = (rawMode in ["humidity", "autoPro"]) ? "auto" : rawMode
    state.mode = userMode
    device.sendEvent(name:"mode", value: userMode)

    // ---- Mist level ----
    // BP#6: report 0 when device is off (virtualLevel may retain last-set value while off).
    Integer mistVirtual = null
    if (r.virtualLevel != null) {
        mistVirtual = r.virtualLevel as Integer
    } else if (r.mistLevel != null) {
        mistVirtual = r.mistLevel as Integer
    }
    // BP#6: clamp the active mist level to 0 when off (retains last-set value while off).
    mistVirtual = clampOffLevel(mistVirtual, powerOn)
    if (mistVirtual != null) device.sendEvent(name:"mistLevel", value: mistVirtual)

    // ---- Water lacks ----
    // 1000S: waterLacksState (int 0|1 or bool). Also check waterTankLifted.
    def waterLacksRaw = r.waterLacksState
    boolean waterLacks = asBool(waterLacksRaw)
    // Also consider tank lifted as a water-unavailable signal.
    if (!waterLacks && r.waterTankLifted != null) {
        def liftedRaw = r.waterTankLifted
        waterLacks = asBool(liftedRaw)
    }
    String waterLacksStr = waterLacks ? "yes" : "no"
    if (state.lastWaterLacks != waterLacksStr) {
        if (waterLacks) logInfo "Water reservoir empty or tank lifted"
    }
    state.lastWaterLacks = waterLacksStr
    device.sendEvent(name:"waterLacks", value: waterLacksStr)

    // ---- Auto-stop state (passive read) ----
    // autoStopSwitch = config; autoStopState = currently active
    def autoStopSwitchRaw = r.autoStopSwitch
    if (autoStopSwitchRaw != null) {
        boolean autoStopEnabled = asBool(autoStopSwitchRaw)
        device.sendEvent(name:"autoStopEnabled", value: autoStopEnabled ? "on" : "off")
    }
    def autoStopStateRaw = r.autoStopState
    if (autoStopStateRaw != null) {
        boolean autoStopReached = asBool(autoStopStateRaw)
        device.sendEvent(name:"autoStopReached", value: autoStopReached ? "yes" : "no")
    }

    // ---- Display ----
    // 1000S: screenSwitch (int 0|1) and screenState (actual display state).
    // Prefer screenState (actual) over screenSwitch (config); fall back to screenSwitch.
    def displayRaw = null
    if (r.screenState != null) {
        displayRaw = r.screenState
    } else if (r.screenSwitch != null) {
        displayRaw = r.screenSwitch
    }
    if (displayRaw != null) {
        boolean displayOn = asBool(displayRaw)
        device.sendEvent(name:"displayOn", value: displayOn ? "on" : "off")
    }

    // ---- Nightlight (WEUR only -- passive read on US/WUSR) ----
    // nightLight is a nested map: {nightLightSwitch: 0|1, brightness: 0-100}.
    // Always parse it defensively; only emit events when state.deviceType == WEUR
    // to avoid confusing US/WUSR users with nightlight events their hardware can't produce.
    // Exception: if nightLight data IS present on a non-WEUR device (unexpected), still
    // emit attributes — better to surface unexpected fields than silently suppress them.
    def nl = r?.nightLight
    if (nl instanceof Map) {
        def nlSwitchRaw = nl.nightLightSwitch
        def nlBrightness = nl.brightness
        if (nlSwitchRaw != null) {
            boolean nlOn = asBool(nlSwitchRaw)
            device.sendEvent(name:"nightlightOn", value: nlOn ? "on" : "off")
        }
        if (nlBrightness != null) {
            device.sendEvent(name:"nightlightBrightness", value: nlBrightness as Integer)
        }
    }

    // ---- Info HTML (local variables only — avoids device.currentValue race; BP#7) ----
    def parts = []
    if (r.humidity != null)    parts << "Humidity: ${r.humidity as Integer}%"
    if (targetH != null)       parts << "Target: ${targetH}%"
    if (mistVirtual != null)   parts << "Mist: ${mistVirtual > 0 ? 'L'+mistVirtual+' (1-9)' : 'off'}"
    parts << "Mode: ${userMode}"
    parts << "Water: ${waterLacksStr == 'yes' ? 'empty' : 'ok'}"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).
// hubBypass, httpOk provided by #include level99.LevoitHumidifier.

// ------------- END -------------
