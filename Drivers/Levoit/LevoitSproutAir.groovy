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
 *  Levoit Sprout Air Purifier (LAP-B851S-WUS / LAP-B851S-WEU / LAP-B851S-AEUR /
 *                              LAP-B851S-AUS / LAP-B851S-WNA / LAP-BAY-MAX01S)
 *
 *  Targets:    US:  LAP-B851S-WUS, LAP-B851S-WNA
 *              EU:  LAP-B851S-WEU, LAP-B851S-AEUR
 *              AUS: LAP-B851S-AUS
 *              BAY: LAP-BAY-MAX01S
 *              All six model codes route to this single driver.
 *  Marketing:  Levoit Sprout 3-in-1 Air Purifier / Sprout Series
 *  pyvesync:   VeSyncAirSprout class (inherits VeSyncAirBaseV2 -> VeSyncAirBypass ->
 *              BypassV2Mixin + VeSyncPurifier)
 *  Reference:  pyvesync device_map.py + devices/vesyncpurifier.py VeSyncAirSprout class
 *              https://github.com/webdjoe/pyvesync
 *
 *  CROSS-CHECK [pyvesync device_map.py / VeSyncAirSprout class]:
 *    How the Sprout Air Purifier differs from ALL sibling purifier classes:
 *
 *    vs VeSyncAirBypass (Core 200S/300S/400S/600S — old API):
 *      - Switch: {powerSwitch: int, switchIdx: 0} NOT {switch: 'on'/'off', id: 0}
 *      - Mode: setPurifierMode {workMode: str} NOT setPurifierMode {mode: str}
 *      - Fan speed: setLevel {levelIdx:0, manualSpeedLevel:N, levelType:'wind'}
 *        NOT setLevel {level:N, id:0, type:'wind'}
 *      - Sprout fan levels: 1-3 only (device_map.py fan_levels=[1,2,3])
 *        (Core 200S: 1-3; Core 300S: 1-3; Core 400S: 1-4; Core 600S: 1-4)
 *      - Nightlight: setNightLight {night_light: 'on'/'off'/'dim'} (inherited from
 *        VeSyncAirBypass via VeSyncAirBaseV2; uses string enum NOT int toggle)
 *        Core 200S light uses same endpoint but the Core 200S exposes it as a
 *        separate child device; Sprout exposes it as an attribute on the same device
 *      - Sprout has AQ sensors (AIR_QUALITY feature flag); Core 200S does not
 *
 *    vs VeSyncAirBaseV2 (Vital 200S LAP-V201S, Vital 100S LAP-V102S):
 *      - Vital line: no NIGHTLIGHT feature; Sprout: NIGHTLIGHT in feature_map
 *      - Vital 200S: manualSpeedLevel range 1-4; Sprout: 1-3
 *      - Vital 200S: AQ sensors + PM2.5 + filter life + auto-preference + child lock +
 *        light-detection + sleep preference + timer; Sprout is simpler (no timer,
 *        no light detection, no sleep preference, but adds nightlight)
 *      - Both use {workMode: str} with setPurifierMode + setLevel with manualSpeedLevel
 *
 *    vs VeSyncAirEverest (EverestAir LAP-EL551S):
 *      - Shared V2-Air command surface (power/mode/speed/level/display/child-lock/polling) lives
 *        in LevoitV2AirLib; getValidModes() supplies Sprout Air's mode list (no turbo).
 *      - Sprout Air has NIGHTLIGHT; EverestAir has TURBO + VENT_ANGLE + LIGHT_DETECT.
 *
 *    vs VeSyncAirSprout (this driver):
 *      Modes: auto, manual, sleep (workMode wire values: 'auto', 'manual', 'sleep')
 *      Response fields: powerSwitch, workMode, fanSpeedLevel (255 = off -> 0),
 *        manualSpeedLevel, childLockSwitch, AQLevel, PM25, PM1, PM10, AQI,
 *        screenSwitch, screenState, humidity, temperature (div 10), VOC, CO2,
 *        nightlight {nightLightSwitch: bool/int, brightness: int}
 *      Note: manual mode requires setLevel, NOT setPurifierMode (pyvesync
 *        VeSyncAirBaseV2.set_mode: if mode==MANUAL, delegates to set_fan_speed(1))
 *
 *    Nightlight:
 *      All Sprout Air variants have nightlight (AIR_QUALITY + NIGHTLIGHT feature flags,
 *      no regional gating in device_map.py). setNightLight uses string enum:
 *      'on', 'off', 'dim'. Driver exposes setNightlightMode("on"/"off"/"dim")
 *      and the response nightLightSwitch/brightness for passive read.
 *      No runtime gate needed — all variants support it.
 *
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-09-19: v2.11 Extracted the shared V2-Air command surface (lifecycle, power, mode, fan
 *                      speed/level, display, child-lock, polling) into LevoitV2AirLib
 *                      (#include level99.LevoitV2Air), shared byte-for-byte with EverestAir.
 *                      getValidModes() hook supplies Sprout Air's mode list (no turbo).
 *                      BP29: setSpeed on/sleep/auto now emit the `speed` mirror only on a confirmed
 *                      on()/setMode write (write-gated), matching the low/medium/high/off paths.
 *                      No behavior change beyond the write-gated emit; unique method
 *                      (setNightlightMode) + applyStatus retained.
 *    2026-06-28: v2.10 Added standard FanControl (setSpeed enum + cycleSpeed) + SwitchLevel
 *                      (setLevel) capabilities so fan speed/level drive from dashboard tiles, Rule
 *                      Machine, and voice (Alexa/Google/HomeKit). setSpeed/setLevel/cycleSpeed
 *                      resolve to a 1-3 speed and route through the existing setFanSpeed cloud-write
 *                      path (single dedup slot; sleep/auto delegate to setMode). Existing
 *                      setFanSpeed(1-3) + fanSpeed attribute preserved (BP9). Emits
 *                      speed/supportedFanSpeeds/level (RULE47); off edge clears speed/level tiles.
 *    2026-04-29: v2.4  Phase 5 — captureDiagnostics + error ring-buffer via LevoitDiagnosticsLib.
 *    2026-04-28: v2.2.1  Initial release. All 6 LAP-B851S model codes + LAP-BAY-MAX01S
 *                        in a single driver. pyvesync VeSyncAirSprout class.
 *                        V2-style payload conventions (VeSyncAirBaseV2 inheritance).
 *                        Ships as [PREVIEW] — no maintainer hardware. Built from
 *                        pyvesync VeSyncAirSprout + VeSyncAirBaseV2 class implementation
 *                        and device_map.py. See CROSS-CHECK above.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitV2Air

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit Sprout Air Purifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "[PREVIEW v2.3] Levoit Sprout Air Purifier (LAP-B851S-WUS/-WEU/-AEUR/-AUS/-WNA, LAP-BAY-MAX01S) — fan 1-3, auto/sleep/manual modes, AQ sensors (AQLevel/PM2.5/PM1/PM10/AQI/VOC/CO2), child lock, display, nightlight (on/off/dim). pyvesync VeSyncAirSprout class (VeSyncAirBaseV2). V2-style payloads. No timer.",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "FanControl"                     // provides speed + supportedFanSpeeds attrs + setSpeed command (emitted in applyStatus/initialize)
        capability "SwitchLevel"                    // provides level attr + setLevel command (emitted in applyStatus)
        capability "AirQuality"                     // provides the standard airQuality attribute (emitted in applyStatus)
        capability "RelativeHumidityMeasurement"    // humidity attribute
        capability "TemperatureMeasurement"         // temperature attribute
        capability "Sensor"
        capability "Actuator"
        capability "Refresh"

        attribute "mode",             "string"      // auto | sleep | manual
        attribute "fanSpeed",         "number"      // 0-3 (0 = inactive when off)
        attribute "airQuality",       "number"      // standard AirQuality cap: US-AQI 0-500 (from PM2.5)
        attribute "airQualityIndex",  "number"      // 1-4 categorical (Levoit AQ level)
        attribute "pm25",             "number"      // PM2.5 µg/m³
        attribute "pm1",              "number"      // PM1.0 µg/m³
        attribute "pm10",             "number"      // PM10 µg/m³
        attribute "aqi",              "number"      // AQI percent (Levoit's own index)
        attribute "voc",              "number"      // VOC (raw sensor reading)
        attribute "co2",              "number"      // CO2 ppm
        attribute "displayOn",        "string"      // on | off
        attribute "childLock",        "string"      // on | off
        attribute "nightlightOn",     "string"      // on | off | dim
        attribute "nightlightBrightness", "number"  // 0-100
        attribute "info",             "string"      // HTML tile summary

        command "setMode",            [[name:"Mode*",      type:"ENUM",   constraints:["auto","sleep","manual"]]]
        command "setFanSpeed",        [[name:"Speed*",     type:"NUMBER", description:"1-3"]]
        // FanControl standard command — ENUM override so dashboards show a picker. low/medium/high
        // map to fan levels 1/2/3; off/on map to off()/on(); sleep/auto delegate to setMode.
        command "setSpeed",           [[name:"Speed*",     type:"ENUM",   constraints:["off","low","medium","high","sleep","auto","on"]]]
        command "setDisplay",         [[name:"On/Off*",    type:"ENUM",   constraints:["on","off"]]]
        command "setChildLock",       [[name:"On/Off*",    type:"ENUM",   constraints:["on","off"]]]
        command "setNightlightMode",  [[name:"Mode*",      type:"ENUM",   constraints:["on","off","dim"]]]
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
// Sprout Air has no turbo mode. The order drives both the setMode membership check and the
// invalid-mode error message (LevoitV2Air.setMode joins this list).
def getValidModes(){ ["auto","sleep","manual"] }

// ---------- Nightlight ----------
// VeSyncAirBypass set_nightlight_mode: setNightLight {night_light: 'on'/'off'/'dim'}
// NOTE: This uses a different API endpoint from the Sprout Humidifier nightlight.
// Purifier nightlight: setNightLight with string enum {'on', 'off', 'dim'}.
// Humidifier nightlight: setLightStatus with {brightness, colorTemperature, nightLightSwitch}.
// These are different inherited methods from different base classes.
//
// No C3 idempotency gate: this is a three-state enum setter ("on"/"off"/"dim"), not a
// boolean on/off toggle. The nightlightOn attribute stores all three states, so same-state
// suppression would require comparing the full enum value — which is valid in principle
// but this method is not classified as an on/off setter in the C3 gate scope.
def setNightlightMode(nlMode){
    logDebug "setNightlightMode(${nlMode})"
    if (!requireNonEmptyEnum(nlMode, "setNightlightMode")) return
    String m = (nlMode as String).trim().toLowerCase()
    if (!(m in ["on","off","dim"])) { logError "Invalid nightlight mode: ${m} -- must be: on, off, dim"; recordError("Invalid nightlight mode: ${m}", [method:"setNightLight"]); return }
    def resp = hubBypass("setNightLight", [night_light: m], "setNightLight(${m})")
    if (httpOk(resp)) {
        device.sendEvent(name:"nightlightOn", value: m)   // stores "on", "off", or "dim"
        logInfo "Nightlight: ${m}"
    } else {
        reportWriteFailure("Nightlight write failed: ${m}", resp, [method:"setNightLight"])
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
    // workMode wire values: 'auto', 'manual', 'sleep' — direct mapping (PurifierModes).
    String rawMode = (r.workMode ?: "manual") as String
    state.mode = rawMode
    device.sendEvent(name:"mode", value: rawMode)

    // ---- Fan speed ----
    // fanSpeedLevel 255 means off (device reports last-set level when off; pyvesync maps 255->0).
    // BP#6 pattern: clamp to 0 when device is off.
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
    // manual speed (or the mode for auto/sleep). level: mirrors the (already-clamped) fan level, so
    // it reads 0 while off (BP6) and a 0-100 band when running — consistent with fanSpeed.
    if (!powerOn) {
        device.sendEvent(name:"speed", value:"off")
    } else {
        switch (rawMode) {
            case "manual": if (fanSpeedRaw != null) device.sendEvent(name:"speed", value: speedNameFor(fanSpeedRaw)); break
            case "sleep":  device.sendEvent(name:"speed", value:"sleep"); break   // V2 Air: "sleep" is a valid supportedFanSpeeds value (diverges from Vital's speed:"on")
            default:       device.sendEvent(name:"speed", value:"auto");  break
        }
    }
    if (fanSpeedRaw != null) {
        device.sendEvent(name:"level", value: (fanSpeedRaw > 0 ? speedToLevel(fanSpeedRaw) : 0))
    }

    // ---- Air quality sensors ----
    if (r.AQLevel != null) device.sendEvent(name:"airQualityIndex", value: r.AQLevel as Integer)
    if (r.PM25 != null) {
        Integer pm = r.PM25 as Integer
        device.sendEvent(name:"pm25", value: pm)
        // Standard AirQuality-capability attribute: a US-AQI (0-500) derived from PM2.5 via the
        // shared EPA breakpoint ladder (LevoitChildBase.usAqiFromPm25), so this matches the Core
        // purifiers' airQuality semantics exactly. airQualityIndex remains the Levoit 1-4
        // categorical level; the custom `aqi` attribute (Levoit's own index, r.AQI) is unchanged below.
        // E4: emit the derived airQuality only on a PM2.5 CHANGE (mirrors CoreAQPurifierLib's
        // state.prevPM gate) — avoids a redundant airQuality event every poll when PM is steady.
        if (state.prevPM == null || state.prevPM != pm) {
            state.prevPM = pm
            def usAqi = usAqiFromPm25(pm)
            if (usAqi != null) device.sendEvent(name:"airQuality", value: usAqi)
        }
    }
    if (r.PM1  != null)  device.sendEvent(name:"pm1",   value: r.PM1   as Integer)
    if (r.PM10 != null)  device.sendEvent(name:"pm10",  value: r.PM10  as Integer)
    if (r.AQI  != null)  device.sendEvent(name:"aqi",   value: r.AQI   as Integer)
    if (r.VOC  != null)  device.sendEvent(name:"voc",   value: r.VOC   as Integer)
    if (r.CO2  != null)  device.sendEvent(name:"co2",   value: r.CO2   as Integer)

    // ---- Humidity ----
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // ---- Temperature (divided by 10) ----
    if (r.temperature != null) {
        Integer tempRaw = r.temperature as Integer
        // API gives F × 10; emitTemperature (LevoitChildBase) converts to the hub scale.
        // Skip 0 raw (sensor absent / not yet warmed up).
        if (tempRaw != 0) emitTemperature(tempRaw)
    }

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

    // ---- Nightlight (passive read) ----
    // nightlight is a nested map: {nightLightSwitch: bool/int, brightness: int}
    // nightLightSwitch can be bool (PurifierNightlight model uses bool field).
    def nl = r?.nightlight
    if (nl instanceof Map) {
        def nlSwitchRaw = nl.nightLightSwitch
        def nlBrightRaw = nl.brightness
        // nightlightOn is a TRI-STATE enum ("on"/"off"/"dim") set by setNightlightMode. The response
        // only carries the boolean nightLightSwitch + a brightness, so map the boolean alone would
        // clobber a "dim" back to "on" every poll. Reconstruct the tri-state: off when the light is
        // off, dim when it is on at reduced brightness, on at full brightness.
        if (nlSwitchRaw != null || nlBrightRaw != null) {
            boolean nlOn = asBool(nlSwitchRaw)
            Integer nlBright = (nlBrightRaw != null) ? (nlBrightRaw as Integer) : null
            String nlMode
            if (!nlOn || nlBright == 0)             nlMode = "off"
            // NOTE: the dim-vs-on boundary (brightness < 100 => "dim") is INFERRED and
            // hardware-unconfirmed — pending live/A2 confirmation. Do not tighten it here.
            else if (nlBright != null && nlBright < 100) nlMode = "dim"
            else                                    nlMode = "on"
            device.sendEvent(name:"nightlightOn", value: nlMode)
            // Brightness: report 0 when the light is off so the dashboard never shows an
            // "off" nightlight with a stale positive brightness (VeSync retains the last
            // brightness across an off). Emit the reported value otherwise.
            if (nlBrightRaw != null) {
                Integer reportBright = (nlMode == "off") ? 0 : (nlBrightRaw as Integer)
                device.sendEvent(name:"nightlightBrightness", value: reportBright)
            }
        }
    }

    // ---- Info HTML (local variables only — avoids device.currentValue race; BP#7) ----
    def parts = []
    if (r.AQLevel != null) parts << "AQ: ${r.AQLevel as Integer}"
    if (r.PM25    != null) parts << "PM2.5: ${r.PM25 as Integer}µg/m³"
    if (r.humidity != null) parts << "Humidity: ${r.humidity as Integer}%"
    parts << "Mode: ${rawMode}"
    if (fanSpeedRaw != null) parts << "Fan: ${fanSpeedRaw}"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).

// hubBypass, httpOk are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).

// ------------- END -------------
