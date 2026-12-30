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
 *  Levoit EverestAir Air Purifier (LAP-EL551S-WUS / LAP-EL551S-WEU /
 *                                   LAP-EL551S-AEUR / LAP-EL551S-AUS)
 *
 *  Targets:    US:  LAP-EL551S-WUS
 *              EU:  LAP-EL551S-WEU, LAP-EL551S-AEUR
 *              AUS: LAP-EL551S-AUS
 *              All four model codes route to this single driver.
 *  Marketing:  Levoit EverestAir / EverestAir-P (same API class, different marketing SKUs)
 *  pyvesync:   VeSyncAirBaseV2 class (same base class as Vital 200S / Vital 100S / Sprout Air).
 *              No separate VeSyncAirEverest class exists — device_map.py maps all
 *              LAP-EL551S model codes to VeSyncAirBaseV2 directly.
 *  Reference:  pyvesync device_map.py + devices/vesyncpurifier.py VeSyncAirBaseV2 class
 *              https://github.com/webdjoe/pyvesync
 *
 *  CROSS-CHECK [pyvesync device_map.py / VeSyncAirBaseV2 class]:
 *    How the EverestAir differs from all sibling VeSyncAirBaseV2 purifiers:
 *
 *    vs Vital 200S (LAP-V201S) / Vital 100S (LAP-V102S):
 *      - EverestAir ADDS: TURBO mode ("turbo" workMode via setPurifierMode)
 *        Vital line has: auto/manual/sleep/pet only.
 *      - EverestAir ADDS: VENT_ANGLE feature (fanRotateAngle response field).
 *        pyvesync exposes fanRotateAngle as a READ-ONLY status field in _set_state().
 *        No setter method exists in pyvesync (searched devices/vesyncpurifier.py —
 *        no setFanRotateAngle / setVentAngle / fan_rotate setter anywhere in the class
 *        hierarchy). ventAngle is therefore a PASSIVE READ-ONLY attribute.
 *        Future firmware may add a write path — if a user captures a working payload
 *        via captureDiagnostics(), a setVentAngle command can be added at that time.
 *      - EverestAir ADDS: LIGHT_DETECT feature (same as Vital 200S; toggle_light_detection
 *        via setLightDetection {lightDetectionSwitch: int}).
 *        Vital 100S intentionally omits LIGHT_DETECT despite API field being present.
 *      - Fan level range: 1-3 (same as Sprout Air; Vital 200S has 1-4).
 *      - Modes: auto, manual, sleep, TURBO (Vital line: auto, manual, sleep, pet).
 *      - No pet mode (PurifierModes.PET not in device_map.py entry).
 *
 *    vs VeSyncAirBypass (Core 200S/300S/400S/600S — old API):
 *      - Switch: {powerSwitch: int, switchIdx: 0} NOT {switch: 'on'/'off', id: 0}
 *      - Mode: setPurifierMode {workMode: str} NOT setPurifierMode {mode: str}
 *      - Fan speed: setLevel {levelIdx:0, manualSpeedLevel:N, levelType:'wind'}
 *        NOT setLevel {level:N, id:0, type:'wind'}
 *
 *    vs VeSyncAirSprout (Sprout Air LAP-B851S):
 *      - EverestAir has TURBO + VENT_ANGLE + LIGHT_DETECT; Sprout Air has NIGHTLIGHT instead.
 *      - Both have AIR_QUALITY (AQLevel, PM25) and fan levels 1-3.
 *      - Sprout Air has nightlight attribute; EverestAir has ventAngle + lightDetection.
 *      - Shared V2-Air command surface (power/mode/speed/level/display/child-lock/polling) lives
 *        in LevoitV2AirLib; getValidModes() supplies EverestAir's turbo-inclusive mode list.
 *
 *    TURBO MODE CONVENTION (first-of-kind in this codebase):
 *      TURBO is a workMode value ("turbo") handled by setPurifierMode exactly like auto/sleep.
 *      pyvesync VeSyncAirBaseV2.set_mode() accepts any value in self.modes — for EverestAir
 *      that includes PurifierModes.TURBO = "turbo". The fixture (EL551S.yaml) confirms:
 *        set_turbo_mode -> payload: {method: setPurifierMode, data: {workMode: turbo}}
 *      TURBO does not have a separate toggle method in pyvesync (no turn_on_turbo()).
 *      Hubitat driver: setMode("turbo") → setPurifierMode {workMode:"turbo"}.
 *      This sets the convention: for all future drivers where turbo is a mode value,
 *      use setMode("turbo") not a separate setTurbo command.
 *
 *    VENT_ANGLE CONVENTION (first-of-kind in this codebase):
 *      PurifierFeatures.VENT_ANGLE = "fan_rotate" in pyvesync const.py.
 *      The response field is `fanRotateAngle` (read by _set_state() into state.fan_rotate_angle).
 *      pyvesync has NO setter method for fan rotation — no setFanRotateAngle, no set_vent_angle,
 *      no turn_on_fan_rotate exists anywhere in the VeSyncAirBaseV2 or VeSyncAirBypass hierarchy.
 *      This driver exposes ventAngle as a NUMBER attribute (degrees or enum bucket — exact
 *      interpretation depends on firmware). If the community discovers a working write payload,
 *      a setVentAngle command can be added in a patch release.
 *
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-09-19: v2.11 Extracted the shared V2-Air command surface (lifecycle, power, mode, fan
 *                      speed/level, display, child-lock, polling) into LevoitV2AirLib
 *                      (#include level99.LevoitV2Air), shared byte-for-byte with Sprout Air.
 *                      getValidModes() hook supplies EverestAir's turbo-inclusive mode list.
 *                      BP29: setSpeed on/sleep/auto now emit the `speed` mirror only on a confirmed
 *                      on()/setMode write (write-gated), matching the low/medium/high/off paths.
 *                      No behavior change beyond the write-gated emit; unique methods
 *                      (setLightDetection/resetFilter/setTimer/cancelTimer) + applyStatus retained.
 *    2026-06-28: v2.10 Added standard FanControl (setSpeed enum + cycleSpeed) + SwitchLevel
 *                      (setLevel) capabilities so fan speed/level drive from dashboard tiles, Rule
 *                      Machine, and voice (Alexa/Google/HomeKit). setSpeed/setLevel/cycleSpeed
 *                      resolve to a 1-3 speed and route through the existing setFanSpeed cloud-write
 *                      path (single dedup slot; sleep/auto delegate to setMode). Existing
 *                      setFanSpeed(1-3) + fanSpeed attribute preserved (BP9). Emits
 *                      speed/supportedFanSpeeds/level (RULE47); off edge clears speed/level tiles.
 *    2026-05-03: v2.5  Added setTimer/cancelTimer commands. Cookie-cutter port from Tower Fan
 *                      timer pattern (Phase 5b-hardened with requireNotNull + dead-?:0 removed).
 *                      pyvesync VeSyncAirBaseV2 set_timer/clear_timer parity.
 *    2026-04-29: v2.4  Phase 5 — captureDiagnostics + error ring-buffer via LevoitDiagnosticsLib.
 *    2026-04-28: v2.2.1  Initial release. All 4 LAP-EL551S model codes in a single driver.
 *                        pyvesync VeSyncAirBaseV2 class (same as Vital 200S/Sprout Air).
 *                        TURBO mode (first in codebase) via setPurifierMode {workMode:"turbo"}.
 *                        VENT_ANGLE passive read (fanRotateAngle, no write path in pyvesync).
 *                        LIGHT_DETECT (setLightDetection {lightDetectionSwitch: int}).
 *                        Ships as [PREVIEW] — no maintainer hardware. Built from pyvesync
 *                        VeSyncAirBaseV2 class, device_map.py EverestAir entry, EL551S.yaml
 *                        fixture. See CROSS-CHECK above.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitV2Air

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit EverestAir Air Purifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.3] Levoit EverestAir Air Purifier (LAP-EL551S-WUS/-WEU/-AEUR/-AUS) — fan 1-3, auto/sleep/manual/turbo modes, AQ sensors (AQLevel/PM2.5), light detection, display, child lock, vent angle (passive read). pyvesync VeSyncAirBaseV2 class. V2-style payloads. First driver in codebase with TURBO mode and VENT_ANGLE attribute.",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "FanControl"                     // provides speed + supportedFanSpeeds attrs + setSpeed command (emitted in applyStatus/initialize)
        capability "SwitchLevel"                    // provides level attr + setLevel command (emitted in applyStatus)
        capability "AirQuality"                     // provides the standard airQuality attribute (emitted in applyStatus)
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"

        attribute "mode",              "string"     // auto | sleep | manual | turbo
        attribute "fanSpeed",          "number"     // 0-3 (0 = inactive when off; 255 sentinel mapped to 0)
        attribute "airQuality",        "number"     // standard AirQuality cap: US-AQI 0-500 (from PM2.5)
        attribute "airQualityIndex",   "number"     // 1-4 categorical (Levoit AQ level)
        attribute "pm25",              "number"     // PM2.5 µg/m³
        attribute "pm1",               "number"     // PM1.0 µg/m³ (if present in response)
        attribute "pm10",              "number"     // PM10 µg/m³ (if present in response)
        attribute "aqPercent",         "number"     // Levoit's own AQ percent index (AQPercent field)
        attribute "displayOn",         "string"     // on | off
        attribute "childLock",         "string"     // on | off
        attribute "lightDetection",    "string"     // on | off  (LIGHT_DETECT feature — enabled/disabled)
        attribute "lightDetected",     "string"     // yes | no  (passive read — is ambient light detected?)
        attribute "ventAngle",         "number"     // VENT_ANGLE passive read (fanRotateAngle from response; no write path in pyvesync)
        attribute "filterLife",        "number"     // filter life %
        attribute "timerRemain",       "number"     // timer remaining (seconds)
        attribute "info",              "string"     // HTML tile summary

        // TURBO MODE: setMode accepts "turbo" as a valid value. This is the first driver
        // in this codebase with turbo mode. The enum constraint lists all 4 modes.
        command "setMode",             [[name:"Mode*", type:"ENUM", constraints:["auto","sleep","manual","turbo"]]]
        command "setFanSpeed",         [[name:"Speed*", type:"NUMBER", description:"1-3"]]
        // FanControl standard command — ENUM override so dashboards show a picker. low/medium/high
        // map to fan levels 1/2/3; off/on map to off()/on(); sleep/auto delegate to setMode.
        // (turbo stays a setMode value, not a fan speed — per pyvesync device_map.py.)
        command "setSpeed",            [[name:"Speed*", type:"ENUM", constraints:["off","low","medium","high","sleep","auto","on"]]]
        command "setDisplay",          [[name:"On/Off*", type:"ENUM", constraints:["on","off"]]]
        command "setChildLock",        [[name:"On/Off*", type:"ENUM", constraints:["on","off"]]]
        // LIGHT_DETECT: same endpoint as Vital 200S — setLightDetection {lightDetectionSwitch: int}
        command "setLightDetection",   [[name:"On/Off*", type:"ENUM", constraints:["on","off"]]]
        command "resetFilter"
        command "setTimer", [
            [name:"Seconds*", type:"NUMBER", description:"Seconds until timer fires (0 to cancel)"],
            [name:"Action",   type:"ENUM",   constraints:["off","on"], description:"Action when timer fires (default: off)"]
        ]
        command "cancelTimer"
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

// Lifecycle, power (on/off/toggle), mode (setMode), fan speed (setFanSpeed), cycleSpeed,
// setSpeed, setLevel×2, speedNameFor/speedToLevel, setDisplay, setChildLock, refresh, and the
// three update() signatures are provided by #include level99.LevoitV2Air (LevoitV2AirLib.groovy).

// ---------- Host hook: valid modes ----------
// EverestAir adds TURBO to the base V2-Air mode set. The order drives both the setMode membership
// check and the invalid-mode error message (LevoitV2Air.setMode joins this list).
def getValidModes(){ ["auto","sleep","manual","turbo"] }

// ---------- Light detection ----------
// LIGHT_DETECT feature flag (PurifierFeatures.LIGHT_DETECT = 'light_detect').
// Same API as Vital 200S: setLightDetection {lightDetectionSwitch: int}
// lightDetection attribute: whether the feature is ON/OFF (user setting).
// lightDetected attribute: whether ambient light is currently detected (passive read from status).
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setLightDetection(onOff){
    logDebug "setLightDetection(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setLightDetection")) return
    // BP25: normalize to lowercase before C3 gate and payload coercion.
    // "ON" evaluates ("ON" == "on") as false → sends lightDetectionSwitch:0 (off) when intent was on.
    String v = (onOff as String).trim().toLowerCase()
    // Canonical on/off derived from truthy test — sendEvent always emits "on" or "off".
    String canon = canonOnOff(v)
    // C3 state-change gate: suppress redundant cloud calls when value already matches attribute.
    if (device.currentValue("lightDetection") == canon) return
    Integer sw = (canon == "on") ? 1 : 0
    def resp = hubBypass("setLightDetection", [lightDetectionSwitch: sw], "setLightDetection(${canon})")
    if (httpOk(resp)) {
        device.sendEvent(name:"lightDetection", value: canon)
        logInfo "Light detection: ${canon}"
    } else {
        reportWriteFailure("Light detection write failed", resp, [method:"setLightDetection"])
    }
}

// ---------- Reset filter ----------
// VeSyncAirBaseV2 reset_filter: resetFilter {}
def resetFilter(){
    logDebug "resetFilter()"
    def resp = hubBypass("resetFilter", [:], "resetFilter()")
    if (httpOk(resp)) {
        device.sendEvent(name:"filterLife", value: 100)
        logInfo "Filter reset to 100%"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Filter reset failed", resp, [method:"resetFilter"])
    }
}

// ---------- Timer ----------
// VeSyncAirBaseV2 set_timer/clear_timer parity.
// EverestAir is VeSyncAirBaseV2 class — uses addTimerV2 / delTimerV2 API names
// and the PurifierV2TimerPayloadData shape, same as Vital 200S / Vital 100S.
// Timer shape (set): {enabled:true, startAct:[{type:"powerSwitch", act:0|1}], tmgEvt:{clkSec:<seconds>}}
// Timer shape (cancel): {id: <timerId>, subDeviceNo: 0}
// action parameter: "off" (act:0, device powers off when timer fires) or "on" (act:1).
// The Tower Fan uses setTimer/clearTimer (different device class) -- do NOT use those names here.
def setTimer(seconds, action="off"){
    if (!requireNotNull(seconds, "setTimer")) return
    int secs = safeIntArg(seconds, 0)   // BP26: safeIntArg never throws on non-numeric RM input
    if (secs <= 0) { cancelTimer(); return }
    // action defaults to "off" in the Groovy signature; only null-guard when explicitly null
    String act = (action != null) ? (action as String).trim().toLowerCase() : "off"
    if (!(act in ["on","off"])) { logError "setTimer: invalid action '${act}'"; recordError("setTimer: invalid action '${act}'", [method:"addTimerV2"]); return }
    logDebug "setTimer(${secs}s, action=${act})"
    int actVal = (act == "on") ? 1 : 0
    // Payload matches pyvesync PurifierV2TimerPayloadData / PurifierV2TimerActionItems:
    //   top-level defaults type:0, subDeviceNo:0, repeat:0; each startAct item carries num:0.
    def data = [
        enabled: true,
        startAct: [[type: "powerSwitch", act: actVal, num: 0]],
        tmgEvt: [clkSec: secs],
        type: 0,
        subDeviceNo: 0,
        repeat: 0
    ]
    def resp = hubBypass("addTimerV2", data, "addTimerV2(${secs}s,${act})")
    if (httpOk(resp)) {
        // Capture timer ID from response so cancelTimer can reference it.
        // Type-guard: a non-JSON body makes resp.data a String; the .result read would throw.
        def tid = (resp?.data instanceof Map) ? (resp.data.result?.result?.id ?: resp.data.result?.id) : null
        if (tid != null) {
            state.timerId = tid
        } else {
            logDebug "setTimer: response did not include timer id -- cancelTimer will use state.timerId if known"
        }
        logInfo "Timer set: power ${act} in ${secs}s (id=${state.timerId})"
    } else {
        reportWriteFailure("Timer set failed", resp, [method:"addTimerV2"])
    }
}

def cancelTimer(){
    logDebug "cancelTimer()"
    if (!state.timerId) {
        logDebug "cancelTimer: no active timer id in state -- no-op"
        return
    }
    def resp = hubBypass("delTimerV2", [id: state.timerId, subDeviceNo: 0], "delTimerV2(id=${state.timerId})")
    if (httpOk(resp)) {
        state.remove("timerId")
        logInfo "Timer cancelled"
    } else {
        reportWriteFailure("Timer cancel failed", resp, [method:"delTimerV2"])
    }
}

// ---------- applyStatus ----------
def applyStatus(status){
    logDebug "applyStatus()"

    // BP16 watchdog: auto-disable debugOutput after 30 min even across hub reboots.
    ensureDebugWatchdog()

    seedPrefs()
    def r = peelEnvelope(status)
    // Diagnostic raw dump (debugOutput-gated).
    logDebug "applyStatus raw r keys=${r?.keySet()}, values=${r}"

    // ---- Power ----
    def powerRaw = r.powerSwitch
    boolean powerOn = asBool(powerRaw)
    emitSwitchState(powerOn)

    // ---- Mode ----
    // workMode wire values: 'auto', 'manual', 'sleep', 'turbo' (PurifierModes constants).
    // 'turbo' is unique to EverestAir in this codebase — maps 1:1 to the "turbo" attribute value.
    String rawMode = (r.workMode ?: "manual") as String
    state.mode = rawMode
    device.sendEvent(name:"mode", value: rawMode)

    // ---- Fan speed ----
    // fanSpeedLevel 255 means off (device reports last-set level when off; pyvesync maps 255->0).
    // BP#6 analog: clamp to 0 when device is off.
    Integer fanSpeedRaw = null
    if (r.fanSpeedLevel != null) {
        fanSpeedRaw = (r.fanSpeedLevel as Integer)
        if (fanSpeedRaw == 255) fanSpeedRaw = 0
    } else if (r.manualSpeedLevel != null) {
        fanSpeedRaw = r.manualSpeedLevel as Integer
    }
    fanSpeedRaw = clampOffLevel(fanSpeedRaw, powerOn)
    if (fanSpeedRaw != null) {
        device.sendEvent(name:"fanSpeed", value: fanSpeedRaw)
        if (fanSpeedRaw > 0) state.lastFanSpeed = fanSpeedRaw
    }

    // ---- FanControl speed (enum) + SwitchLevel level — standard-capability mirrors of fanSpeed ----
    // speed: BP6 power-gated by the !powerOn branch — "off" while the device is off, else the named
    // manual speed; for non-manual modes it reflects the mode: auto->"auto", sleep->"sleep",
    // turbo->"high" (turbo has no distinct supportedFanSpeeds value, so it reports as "high").
    // level: mirrors the (already-clamped) fan level, so it reads 0 while off (BP6) and a 0-100 band
    // when running — consistent with fanSpeed.
    if (!powerOn) {
        device.sendEvent(name:"speed", value:"off")
    } else {
        switch (rawMode) {
            case "manual": if (fanSpeedRaw != null) device.sendEvent(name:"speed", value: speedNameFor(fanSpeedRaw)); break
            case "sleep":  device.sendEvent(name:"speed", value:"sleep"); break   // V2 Air: "sleep" is a valid supportedFanSpeeds value (diverges from Vital's speed:"on")
            case "turbo":  device.sendEvent(name:"speed", value:"high");  break
            default:       device.sendEvent(name:"speed", value:"auto");  break
        }
    }
    if (fanSpeedRaw != null) {
        device.sendEvent(name:"level", value: (fanSpeedRaw > 0 ? speedToLevel(fanSpeedRaw) : 0))
    }

    // ---- Air quality sensors ----
    if (r.AQLevel  != null) device.sendEvent(name:"airQualityIndex", value: r.AQLevel  as Integer)
    if (r.PM25     != null) {
        Integer pm = r.PM25 as Integer
        device.sendEvent(name:"pm25", value: pm)
        // Standard AirQuality-capability attribute: a US-AQI (0-500) derived from PM2.5 via the
        // shared EPA breakpoint ladder (LevoitChildBase.usAqiFromPm25), so this matches the Core
        // purifiers' airQuality semantics exactly. airQualityIndex remains the Levoit 1-4
        // categorical level (a separate attribute).
        // E4: emit the derived airQuality only on a PM2.5 CHANGE (mirrors CoreAQPurifierLib's
        // state.prevPM gate) — avoids a redundant airQuality event every poll when PM is steady.
        if (state.prevPM == null || state.prevPM != pm) {
            state.prevPM = pm
            def usAqi = usAqiFromPm25(pm)
            if (usAqi != null) device.sendEvent(name:"airQuality", value: usAqi)
        }
    }
    if (r.PM1      != null) device.sendEvent(name:"pm1",             value: r.PM1      as Integer)
    if (r.PM10     != null) device.sendEvent(name:"pm10",            value: r.PM10     as Integer)
    if (r.AQPercent != null) device.sendEvent(name:"aqPercent",      value: r.AQPercent as Integer)

    // ---- Filter life ----
    if (r.filterLifePercent != null) device.sendEvent(name:"filterLife", value: r.filterLifePercent as Integer)

    // ---- Timer ----
    if (r.timerRemain != null) device.sendEvent(name:"timerRemain", value: r.timerRemain as Integer)

    // ---- Display ----
    // Prefer screenState (actual) over screenSwitch (config).
    def displayRaw = r.screenState != null ? r.screenState : r.screenSwitch
    if (displayRaw != null) {
        boolean displayOn = asBool(displayRaw)
        device.sendEvent(name:"displayOn", value: displayOn ? "on" : "off")
    }

    // ---- Child lock ----
    def childLockRaw = r.childLockSwitch
    if (childLockRaw != null) {
        boolean childLock = asBool(childLockRaw)
        device.sendEvent(name:"childLock", value: childLock ? "on" : "off")
    }

    // ---- Light detection (LIGHT_DETECT feature) ----
    // lightDetectionSwitch: whether the light-detect feature is enabled (user preference).
    // environmentLightState: whether ambient light is currently sensed (passive read).
    def ldSwitch = r.lightDetectionSwitch
    if (ldSwitch != null) {
        boolean ldOn = asBool(ldSwitch)
        device.sendEvent(name:"lightDetection", value: ldOn ? "on" : "off")
    }
    def ldState = r.environmentLightState
    if (ldState != null) {
        boolean ldDetected = asBool(ldState)
        device.sendEvent(name:"lightDetected", value: ldDetected ? "yes" : "no")
    }

    // ---- Vent angle (VENT_ANGLE feature — passive read only) ----
    // VENT_ANGLE convention (first-of-kind in this codebase):
    // pyvesync _set_state() reads: self.state.fan_rotate_angle = details.fanRotateAngle
    // No setter method exists in pyvesync — fanRotateAngle is status-only.
    // Exposed as NUMBER attribute for observation; exact unit (degrees vs enum) TBD by community.
    if (r.fanRotateAngle != null) {
        device.sendEvent(name:"ventAngle", value: r.fanRotateAngle as Integer)
    }

    // ---- Info HTML (local variables only — avoids device.currentValue race; BP#7) ----
    def parts = []
    if (r.AQLevel != null) parts << "AQ: ${r.AQLevel as Integer}"
    if (r.PM25    != null) parts << "PM2.5: ${r.PM25 as Integer}µg/m³"
    parts << "Mode: ${rawMode}"
    if (fanSpeedRaw != null) parts << "Fan: ${fanSpeedRaw}"
    if (r.filterLifePercent != null) parts << "Filter: ${r.filterLifePercent as Integer}%"
    if (r.fanRotateAngle != null) parts << "Vent: ${r.fanRotateAngle as Integer}°"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).

// hubBypass, httpOk are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).

// ------------- END -------------
