/*
 * MIT License
 *
 * Copyright (c) 2026 Dan Cox (level99/Hubitat-VeSync community fork)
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
    name: "LevoitV2Air",
    namespace: "level99",
    author: "Dan Cox (level99)",
    description: "Shared methods for Levoit V2-Air purifier drivers (EverestAir + Sprout Air; pyvesync VeSyncAirBaseV2 class)",
    documentationLink: "https://github.com/level99/Hubitat-VeSync",
    importUrl: "https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/Drivers/Levoit/LevoitV2AirLib.groovy"
)

// Library contract:
//   REQUIRES: #include level99.LevoitDiagnostics  (provides recordError)
//   REQUIRES: #include level99.LevoitChildBase    (provides logInfo/logDebug/logError/logWarn/
//                                                  ensureDebugWatchdog/ensureSwitchOn/requireNotNull/
//                                                  requireNonEmptyEnum/safeIntArg/parseLevelOrNull/
//                                                  canonOnOff/beginPowerOnWindow/clearPowerOnWindow/
//                                                  isDuplicateWrite/clearDuplicateWrite/reportWriteError/
//                                                  reportWriteFailure/hubBypass/httpOk)
//   HOST HOOKS (each including driver MUST provide):
//     - getValidModes() -> List<String> : the ordered list of valid workMode values for setMode.
//         EverestAir: ["auto","sleep","manual","turbo"] ; Sprout Air: ["auto","sleep","manual"].
//         Drives BOTH the membership check AND the invalid-mode error message (via join).
//     - applyStatus(status) : each driver owns its own status parser (the sensor/feature sets
//         diverge substantially between EverestAir and Sprout Air), so applyStatus is NOT in this lib.
//         The lib's update()/update(status)/update(status,nightLight) all call the host applyStatus.
//   PROVIDES: lifecycle, power, speed/level, mode, display/child-lock, and polling plumbing shared
//             byte-for-byte across the two V2-Air purifiers (the only data-like divergence is
//             getValidModes()).
//   BEHAVIOR CONTRACTS:
//     - setMode(null)/setSpeed(null)/setFanSpeed(null)/setDisplay(null)/setChildLock(null):
//       all null inputs rejected via requireNotNull/requireNonEmptyEnum with logWarn + early
//       return; no API call (BP18 null-guard).
//     - setDisplay/setChildLock: C3 state-change gate against the current attribute (no-op when
//       the value already matches).
//     - cycleSpeed(): ensureSwitchOn() at entry (BP24-A) -> device turned on if off before cycling.
//     - setLevel(0): off(); setLevel(N>0): ensureSwitchOn() (BP23 SwitchLevel convention).
//     - setMode returns a reliable success boolean; on() returns a reliable success boolean.
//       setSpeed's on/sleep/auto emits are gated on those booleans (BP29 write-gated optimistic emit).

// ---- Lifecycle ----
def installed(){ logDebug "Installed ${settings}"; updated() }
def updated(){
    logDebug "Updated ${settings}"
    // Preserve state.timerId across state.clear() — it's the id an active device timer must
    // reference to be cancelled. Wiping it on every Save Preferences would leave cancelTimer()
    // unable to cancel a running timer (silent no-op). Harmless no-op for Sprout Air (no timer).
    clearStatePreserving(["timerId"])
    unschedule(); initialize()
    runIn(3, "refresh")
    if (settings?.debugOutput) {
        runIn(1800, "logDebugOff")
        state.debugEnabledAt = now()
    } else {
        state.remove("debugEnabledAt")
    }
}
def uninstalled(){ logDebug "Uninstalled" }
def initialize(){
    logDebug "Initializing"
    // FanControl: publish the static speed enum once so dashboard fan-tiles and integrations
    // populate their speed picker. V2-Air hardware exposes 3 manual levels (low/medium/high);
    // sleep/auto delegate to setMode. on/off included per the standard FanControl enum.
    device.sendEvent(name:"supportedFanSpeeds",
        value: groovy.json.JsonOutput.toJson(["off","low","medium","high","sleep","auto","on"]))
}

// ---- Power ----
// VeSyncAirBaseV2 toggle_switch: {powerSwitch: int, switchIdx: 0}
// V2-style convention — different from VeSyncAirBypass Core line: {switch: 'on'/'off', id: 0}
def on(){
    logDebug "on()"
    // Re-entrance guard: guards against re-entry when a speed/mode setter calls ensureSwitchOn()
    // during an in-flight turn-on. The recursion vector is setFanSpeed -> ensureSwitchOn -> on;
    // on() itself only issues setSwitch, so without this flag a setter that auto-ons would re-enter
    // on() before the first call completes. state.turningOn matches humidifier drivers (e.g. Sup6000S).
    if (state.turningOn) { logDebug "Already turning on, skipping re-entrant call"; return false }
    // BP30: async-window storm guard — collapse a burst of overlapping on() commands into ONE
    // effective power sequence. Returns false while a power-on is already in flight.
    // A power-on still in its window has succeeded (a failed one closes the window, B2), so the
    // skipped call reports success: setSpeed("on") then still shows the speed.
    if (!beginPowerOnWindow()) { logDebug "Power-on already in flight (BP30 storm guard); skipping redundant burst"; return true }
    state.turningOn = true
    try {
        def resp = hubBypass("setSwitch", [powerSwitch: 1, switchIdx: 0], "setSwitch(powerSwitch=1)")
        // on() stays a PURE Switch op (emits only switch:"on") — it is the COMMON auto-on path
        // (ensureSwitchOn()->on() from setFanSpeed/setLevel/cycleSpeed). Emitting a speed here would
        // fire a spurious intermediate speed (stale lastFanSpeed) on every off->fan-write before the
        // real target lands. The optimistic speed mirror is emitted by the caller (setSpeed case "on").
        // Returns a reliable success boolean so setSpeed("on") can gate its optimistic speed emit
        // on a CONFIRMED power-on (BP29 write-gated).
        if (httpOk(resp)) { state.lastSwitchSet = "on"; device.sendEvent(name:"switch", value:"on"); logInfo "Power on"; return true }
        else { clearPowerOnWindow(); reportWriteError("Power on failed", [method:"setSwitch"]); return false }
    } finally {
        state.remove('turningOn')
    }
}

def off(){
    logDebug "off()"
    // Defensive symmetry with on()'s guard; no active re-entrance vector into off() today.
    if (state.turningOff) { logDebug "Already turning off, skipping re-entrant call"; return }
    state.turningOff = true
    try {
        // BP30: cancel any open power-on window so a deliberate off -> on fires a fresh sequence,
        // and clear the fanSpeed dedup slot so a low -> off -> low re-establish write within the
        // 2s window is not suppressed (matches the release's failure-path-clear theme, RULE50).
        clearPowerOnWindow()
        clearDuplicateWrite("fanSpeed")
        def resp = hubBypass("setSwitch", [powerSwitch: 0, switchIdx: 0], "setSwitch(powerSwitch=0)")
        if (httpOk(resp)) {
            state.lastSwitchSet = "off"
            device.sendEvent(name:"switch", value:"off")
            // BP6: clear the active FanControl/SwitchLevel mirrors on the off edge so the dashboard
            // fan/dimmer tiles read off/0 immediately (not the retained level) ahead of the next poll.
            // Centralized here so EVERY off entry point is covered: direct off(), setLevel(0),
            // setSpeed("off"), and toggle().
            device.sendEvent(name:"speed", value:"off")
            device.sendEvent(name:"level", value: 0)
            logInfo "Power off"
        }
        else { reportWriteError("Power off failed", [method:"setSwitch"]) }
    } finally {
        state.remove('turningOff')
    }
}

def toggle(){
    logDebug "toggle()"
    String current = state.lastSwitchSet ?: device.currentValue("switch")
    current == "on" ? off() : on()
}

// ---- Mode ----
// VeSyncAirBaseV2 set_mode: {workMode: mode} via setPurifierMode.
// CRITICAL: manual mode is established via setLevel (fan speed), NOT setPurifierMode.
// Per pyvesync VeSyncAirBaseV2.set_mode(): when mode==MANUAL, delegates to set_fan_speed(1).
// Sending setPurifierMode {workMode:'manual'} returns inner code -1 on this class.
// The valid workMode set is host-specific (getValidModes) — EverestAir adds "turbo".
// BP24: SHOULD-ON — asking an off device to change mode auto-turns it on (matches speed/level
//   setters; pyvesync VeSyncAirBaseV2.set_mode has no power gate and sets device ON on success).
//   ensureSwitchOn() runs AFTER validation so invalid input cannot wake an off device. The outer
//   ensureSwitchOn() here is the load-bearing auto-on guard for BOTH paths (manual and mode); the
//   manual path's later setFanSpeed call also calls ensureSwitchOn, but by then the device is
//   already on so that inner call is a no-op — it is not what powers the device on.
// Returns a reliable success boolean (true on a confirmed cloud write / delegated success, or on a
// storm duplicate of a write sent within the dedup window that succeeded or is still in flight,
// since a failed write clears the slot) so setSpeed's sleep/auto branches can gate their optimistic speed emit on it (BP29
// write-gated). Invalid input and a refused write return false.
// The "mode" and "fanSpeed" dedup slots are kept consistent: a fan-speed write also sets manual
// mode, so a successful fan-speed write clears the "mode" slot unless it holds "manual", and a
// successful non-manual mode write clears the "fanSpeed" slot. Otherwise low -> auto -> low (or auto -> low -> auto) within
// the window would drop the last write as a "duplicate" of the first.
def setMode(mode){
    logDebug "setMode(${mode})"
    if (!requireNonEmptyEnum(mode, "setMode")) return false
    String m = (mode as String).trim().toLowerCase()
    List validModes = getValidModes()
    if (!(m in validModes)) {
        logError "Invalid mode: ${m} -- must be: ${validModes.join(", ")}"
        recordError("Invalid mode: ${m}", [method:"setPurifierMode"])
        return false
    }
    ensureSwitchOn()
    // BP30 Layer 3 (A1): dedup BEFORE the manual delegation so the "mode" slot reflects the NEW
    // effective mode even when manual delegates to setFanSpeed — otherwise auto->manual->auto within
    // the window would falsely suppress the 3rd write (slot stale at "auto"). The turningOn/
    // powerOnPending guard keeps an in-flight power-on's establishment write from being suppressed.
    if (stormDuplicate("mode", m, "setMode")) return true
    if (m == "manual") {
        // Manual established by setting fan speed (same as pyvesync VeSyncAirBaseV2.set_mode(MANUAL)).
        // A1-delegation: the "mode" slot is already recorded; if the delegated setFanSpeed FAILS,
        // clear it so a same-value setMode("manual") retry is not falsely suppressed.
        // setFanSpeed returns false only for a failed write (a repeated identical write returns true).
        boolean ok = setFanSpeed(state.lastFanSpeed ?: 1)
        if (!ok) clearDuplicateWrite("mode")
        return ok
    }
    def resp = hubBypass("setPurifierMode", [workMode: m], "setPurifierMode(${m})")
    if (httpOk(resp)) {
        state.mode = m
        device.sendEvent(name:"mode", value: m)
        logInfo "Mode: ${m}"
        // BP30 cross-slot: the device left manual, so no recorded fan-speed write is in effect
        // (null keeps nothing): the next fan-speed write is sent.
        clearDuplicateWriteUnless("fanSpeed", null)
        return true
    } else {
        clearDuplicateWrite("mode")   // B1: failed write must not suppress an immediate retry
        reportWriteError("Mode write failed: ${m}", [method:"setPurifierMode"])
        return false
    }
}

// ---- Fan speed ----
// VeSyncAirBaseV2 set_fan_speed: setLevel {levelIdx:0, manualSpeedLevel:N, levelType:'wind'}
// Range: 1-3 (device_map.py fan_levels=[1,2,3] for both EverestAir and Sprout Air).
// Setting a fan speed implicitly establishes manual mode.
def setFanSpeed(speed){
    logDebug "setFanSpeed(${speed})"
    // BP18: null-guard — Rule Machine blank slots pass null; silent coercion to speed 1 is wrong.
    if (!requireNotNull(speed, "setFanSpeed")) return
    Integer spd = safeIntArg(speed, 1, 1, 3)
    // BP24-B: auto-on from off-state. on() re-entrance guard (state.turningOn) prevents recursion
    // when setMode("manual") delegates here and on() calls setFanSpeed internally.
    ensureSwitchOn()
    // BP30 Layer 3: drop an identical fanSpeed write issued within the storm dedup window. An
    // out-of-window re-request always fires, so a drifted cloud state stays correctable from
    // Hubitat (see isDuplicateWrite). The turningOn/powerOnPending guard keeps an in-flight
    // power-on's establishment write from being suppressed. Layers 1+2 are the primary storm fix.
    // Returns true: an identical fan-speed write was sent within the window (succeeded, or is still
    // in flight; a failed one clears the slot); setMode("manual") relies on this.
    if (stormDuplicate("fanSpeed", spd, "setFanSpeed")) return true
    def resp = hubBypass("setLevel", [levelIdx: 0, manualSpeedLevel: spd, levelType: "wind"], "setLevel(wind,${spd})")
    boolean ok = httpOk(resp)
    if (ok) {
        state.lastFanSpeed = spd
        state.mode = "manual"
        device.sendEvent(name:"fanSpeed", value: spd)
        device.sendEvent(name:"mode",     value: "manual")
        // Optimistic update of the standard FanControl/SwitchLevel attrs so dashboard/voice tiles
        // reflect the command immediately (not only after the next parent poll). Uses the SAME
        // fan-level -> speed/level mapping as applyStatus, so there is no flip on reconcile. Covers
        // every fan-level write path: setFanSpeed, setSpeed(low/medium/high), and setLevel.
        device.sendEvent(name:"speed", value: speedNameFor(spd))
        device.sendEvent(name:"level", value: speedToLevel(spd))
        logInfo "Fan speed: ${spd}, mode: manual"
        // BP30 cross-slot: the write also set manual mode, so an earlier non-manual mode write is no
        // longer in effect (the next one is a change); a recorded "manual" still holds and keeps
        // deduping, so a repeated setMode("manual") returns true without a write.
        clearDuplicateWriteUnless("mode", "manual")
    } else {
        clearDuplicateWrite("fanSpeed")   // B1: failed write must not suppress an immediate retry
        reportWriteError("Fan speed write failed: ${spd}", [method:"setLevel"])
    }
    return ok   // A1-delegation: setMode("manual") observes this to clear its "mode" slot on failure
}

// ---- FanControl: cycleSpeed ----
// Standard Hubitat FanControl command (required alongside setSpeed; without it a dashboard/RM
// cycleSpeed throws MissingMethodException). Advances the manual fan level 1 -> 2 -> 3 -> 1 and
// routes through the SINGLE shared setFanSpeed cloud-write path, so the optimistic speed/level
// emit + BP30 dedup come for free. null/0 last speed -> 1.
// BP24-A: SHOULD-ON — FanControl convention; cycling speed on an off device turns it on first.
// The explicit ensureSwitchOn() matches the sibling cycleSpeed convention (Vital/Fan libs);
// setFanSpeed also calls it, but by then the device is already on so that inner call is a no-op.
def cycleSpeed(){
    logDebug "cycleSpeed()"
    ensureSwitchOn()
    Integer cur = (state.lastFanSpeed ?: 0) as Integer
    Integer next = (cur >= 3) ? 1 : (cur + 1)
    setFanSpeed(next)
}

// ---- FanControl: setSpeed (enum) ----
// Standard Hubitat FanControl command. Resolves the enum to the 3 manual speed levels
// (low/medium/high -> 1/2/3) and routes through the SINGLE shared setFanSpeed cloud-write path,
// which owns the "fanSpeed" BP30 dedup slot + failure-clear. No NEW dedup slot is introduced here,
// so RULE49/RULE50 stay satisfied and a storm of identical setSpeed calls coalesces via setFanSpeed.
// off/on -> off()/on(); sleep/auto delegate to setMode (workMode values, not fan-speed levels per
// pyvesync device_map.py). turbo (EverestAir only) is intentionally NOT a speed value — it is a
// setMode-only mode.
// BP24: an invalid value is rejected BEFORE any auto-on/delegation (validate-before-on) — so a
// malformed speed never wakes an off device or drifts to a real speed.
// BP29 (v2.11): the on/sleep/auto optimistic `speed` emits are now WRITE-GATED, mirroring the
// low/medium/high -> setFanSpeed and off -> off() paths (which already emit only on a confirmed
// write). on() and setMode() now return a reliable success boolean; the emit fires only when that
// underlying write succeeded, so a failed power-on / mode write no longer reports a speed the
// device never reached. (V2 Air deliberately reports speed:"sleep" for sleep mode — "sleep" is a
// supportedFanSpeeds value — diverging from Vital's speed:"on" convention.)
def setSpeed(speed){
    logDebug "setSpeed(${speed})"
    if (!requireNonEmptyEnum(speed, "setSpeed")) return
    String s = (speed as String).trim().toLowerCase()
    switch (s) {
        case "off":    off();            return   // off() emits speed:"off"+level:0 in its httpOk branch (success-gated)
        case "on":     if (on()) device.sendEvent(name:"speed", value: state.lastFanSpeed ? speedNameFor(state.lastFanSpeed) : "on"); return   // write-gated on on()'s confirmed power-on
        case "low":    setFanSpeed(1);   return
        case "medium": setFanSpeed(2);   return
        case "high":   setFanSpeed(3);   return
        case "sleep":  if (setMode("sleep")) device.sendEvent(name:"speed", value:"sleep"); return   // write-gated on setMode's success; "sleep" divergence noted above
        case "auto":   if (setMode("auto"))  device.sendEvent(name:"speed", value:"auto");  return   // write-gated on setMode's success
        default:
            logWarn "setSpeed: invalid speed '${s}' -- must be one of: off, low, medium, high, sleep, auto, on; ignoring"
            return
    }
}

// ---- SwitchLevel: setLevel ----
// Standard Hubitat SwitchLevel command. Maps 0-100 to the 3 fan-speed bands and routes through the
// SINGLE shared setFanSpeed cloud-write path (no new dedup slot — see setSpeed).
// BP28: parseLevelOrNull distinguishes an explicit 0 (-> off) from non-numeric garbage (-> ignore,
// device unchanged). setLevel(N>0) auto-ons via setFanSpeed's ensureSwitchOn (BP23 SwitchLevel convention).
def setLevel(val){
    logDebug "setLevel(${val})"
    Integer pct = parseLevelOrNull(val)
    if (pct == null) { logWarn "setLevel: ignoring non-numeric value '${val}'"; return }
    pct = Math.max(0, Math.min(100, pct))
    if (pct == 0) { off(); return }
    Integer lvl = (pct <= 33) ? 1 : (pct <= 66 ? 2 : 3)
    // No pre-emit of `level` here: setFanSpeed emits speed + level (at the band ceiling) in its
    // success branch, so `level` updates only on a CONFIRMED write and settles directly on the
    // banded value — no 50->66 visible flip, and no level reported when the cloud write fails.
    setFanSpeed(lvl)
}

// 2-arg SwitchLevel overload (BP1) — VeSync has no hardware fade; the duration arg is ignored.
def setLevel(val, duration){ setLevel(val) }

// FanControl/SwitchLevel display helpers — map the 1-3 fan level to the standard `speed` enum
// name and a representative 0-100 `level` band (band ceilings, so setLevel(33/66/100) round-trip).
private String speedNameFor(lvl){
    switch (lvl as Integer) { case 1: return "low"; case 2: return "medium"; case 3: return "high"; default: return "low" }
}
private Integer speedToLevel(lvl){
    switch (lvl as Integer) { case 1: return 33; case 2: return 66; case 3: return 100; default: return 33 }
}

// ---- Display ----
// VeSyncAirBaseV2 toggle_display: setDisplay {screenSwitch: int}
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setDisplay(onOff){
    logDebug "setDisplay(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setDisplay")) return
    // BP25: normalize to lowercase before C3 gate and payload coercion.
    // "ON" evaluates ("ON" == "on") as false → sends screenSwitch:0 (off) when intent was on.
    String v = (onOff as String).trim().toLowerCase()
    // Canonical on/off derived from truthy test — sendEvent always emits "on" or "off".
    String canon = canonOnOff(v)
    // C3 state-change gate: suppress redundant cloud calls when value already matches attribute.
    if (device.currentValue("displayOn") == canon) return
    Integer sw = (canon == "on") ? 1 : 0
    def resp = hubBypass("setDisplay", [screenSwitch: sw], "setDisplay(${canon})")
    if (httpOk(resp)) {
        device.sendEvent(name:"displayOn", value: canon)
        logInfo "Display: ${canon}"
    } else {
        // BP29: device-off => one WARN (expected); any other failure => logError + record.
        reportWriteFailure("Display write failed", resp, [method:"setDisplay"])
    }
}

// ---- Child lock ----
// VeSyncAirBaseV2 toggle_child_lock: setChildLock {childLockSwitch: int}
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setChildLock(onOff){
    logDebug "setChildLock(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setChildLock")) return
    // BP25: normalize to lowercase before C3 gate and payload coercion.
    // "ON" evaluates ("ON" == "on") as false → sends childLockSwitch:0 (unlocked) when intent was locked.
    String v = (onOff as String).trim().toLowerCase()
    // Canonical on/off derived from truthy test — sendEvent always emits "on" or "off".
    String canon = canonOnOff(v)
    // C3 state-change gate: suppress redundant cloud calls when value already matches attribute.
    if (device.currentValue("childLock") == canon) return
    Integer sw = (canon == "on") ? 1 : 0
    def resp = hubBypass("setChildLock", [childLockSwitch: sw], "setChildLock(${canon})")
    if (httpOk(resp)) {
        device.sendEvent(name:"childLock", value: canon)
        logInfo "Child lock: ${canon}"
    } else {
        reportWriteFailure("Child lock write failed", resp, [method:"setChildLock"])
    }
}

// ---- Refresh ----
def refresh(){ update() }

// ---- Update / status ----
// Each host driver owns applyStatus (the sensor/feature sets diverge); the lib routes all three
// update signatures into it. The 2-arg form is REQUIRED (BP1) — the parent always dispatches 2 args.
def update(){
    logDebug "update() self-fetch"
    def resp = hubBypass("getPurifierStatus", [:], "update")
    if (httpOk(resp)) {
        def status = resp?.data
        if (!status?.result) { logError "No status returned from getPurifierStatus"; recordError("No status returned from getPurifierStatus", [method:"update"]) }
        else applyStatus(status)
    }
}

def update(status){
    logDebug "update() from parent (1-arg)"
    applyStatus(status)
    return true
}

def update(status, nightLight){
    logDebug "update() from parent (2-arg, nightLight ignored)"
    applyStatus(status)
    return true
}
