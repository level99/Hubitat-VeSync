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
 *  Levoit Superior 6000S Evaporative Humidifier (LEH-S601S) — Hubitat driver
 *
 *  Targets:    LEH-S601S-WUS, LEH-S601S-WUSR, LEH-S601S-WEUR, LEH-S602S-WUS
 *  Marketing:  Levoit Superior 6000S Smart Evaporative Humidifier
 *  Reference:  pyvesync VeSyncSuperior6000S + LEH-S601S.yaml fixture
 *              https://github.com/webdjoe/pyvesync
 *  Project:    https://github.com/level99/Hubitat-VeSync
 *
 *  History:
 *    2026-12-13: v2.11 Added startDrying (optional cycle: "2 hours" = dryingLevel 1, "30 minutes" =
 *                      dryingLevel 2) and stopDrying ({dryingLevel:0, exitDryState:1}; the unit ends
 *                      off), both live-verified on an LEH-S601S-WUS. Added "humidity" to setMode.
 *                      dryingState 2 now maps to "paused" (it is PAUSE per the VeSync app and pyvesync
 *                      const.py, not "complete"); "Wick drying cycle complete" logs only on 1 -> 0.
 *                      setDryingMode's label now says it sets Dry Mode: Power Off.
 *    2026-12-14: v2.11 stopDrying is sent only while a cycle runs (with none running the stop
 *                      turns the unit off) and reports switch off + dryingMode paused on success;
 *                      off() and setMode report a running cycle paused (live-verified). A refused
 *                      start/stop logs VeSync's code and message. setDisplay in sleep returns
 *                      false; a 0 temperature reading is skipped.
 *    2026-12-20: v2.11 Added the "Dry Mode: Water Shortage" setting (dry the wick when the tank
 *                      runs out): waterShortageDrying attribute (status waterShortageDryingSwitch)
 *                      and setWaterShortageDrying command (bypassV2 setWaterShortageDrying,
 *                      boolean body). Separate from setDryingMode (Dry Mode: Power Off).
 *    2026-05-03: v2.5  BREAKING — attribute renames for cross-line consistency:
 *                       display → displayOn, autoStopConfig → autoStopEnabled,
 *                       autoStopActive → autoStopReached. Existing dashboards/RM
 *                       rules referencing the old names must be updated. setDisplay
 *                       and setAutoStop now provided by LevoitHumidifierLib (V2-line
 *                       shared). One-week-since-v2.4-ship grace period; very few users.
 *    2026-05-03: v2.4.2  Phase 4 Round 5 — migrated to LevoitHumidifierLib (11 shared
 *                        methods removed). BP24-C partial guard on setMistLevel upgraded to full
 *                        BP24-B ensureSwitchOn(). BP18 requireNotNull on setDisplay + setChildLock
 *                        + setAutoStop + setDryingMode. C3 state-change gate on setDisplay +
 *                        setChildLock. logInfo added to setDisplay + setChildLock (NIT fold-in).
 *    2026-04-29: v2.4  Added captureDiagnostics command + diagnostics attribute via
 *                      LevoitDiagnostics library. Added recordError() ring-buffer calls at
 *                      all logError sites.
 *    2026-04-25: v2.0  Community fork initial release (Dan Cox). Full driver based on canonical
 *                      pyvesync payloads. Capabilities: Switch, SwitchLevel, RelativeHumidity-
 *                      Measurement, TemperatureMeasurement, Refresh, Actuator. Setters: setMode
 *                      (manual/auto/sleep), setMistLevel (1-9), setTargetHumidity (30-80%),
 *                      setDisplay, setChildLock, setAutoStop, setDryingMode, toggle. Reads
 *                      humidity, target humidity, temperature, mist level, water status,
 *                      drying-mode state (active/complete/idle/off), auto-stop state, water-
 *                      pump cleaning cycle, wick filter %, timer remaining. Handles double-
 *                      wrapped bypassV2 envelope. Diagnostic raw-response logging gated by
 *                      debugOutput preference for ongoing field diagnostics.
 */

#include level99.LevoitDiagnostics
#include level99.LevoitChildBase
#include level99.LevoitHumidifier

metadata {
    definition(
        singleThreaded: true,  // BP30 Layer 1: serialize command + async-callback execution (storm hardening)
        name: "Levoit Superior 6000S Humidifier",
        namespace: "NiklasGustafsson",
        author: "Dan Cox (community fork)",
        description: "Levoit Superior 6000S (LEH-S601S) evaporative humidifier — mist 1-9, target humidity, modes, wick drying (start/stop cycle, dry after power-off, dry on water shortage), auto-stop, water pump cleaning, ambient temp; canonical pyvesync payloads",
        version: "2.11.1",
        documentationLink: "https://github.com/level99/Hubitat-VeSync")
    {
        capability "Switch"
        capability "SwitchLevel"                    // mist level 1-9 mapped to 0-100
        // Sup6000S exposes mist as SwitchLevel (0-100) for dashboard-dimmer + voice "% mist" control;
        // sibling humidifiers (Classic 200/300S, Dual 200S, LV600S, OasisMist 1000/450S, Sprout) keep
        // mist on the discrete setMistLevel command and do NOT declare SwitchLevel — intentional: this
        // model's continuous mist scale fits a 0-100 dimmer surface, the others' do not.
        capability "RelativeHumidityMeasurement"    // current ambient humidity
        capability "TemperatureMeasurement"         // ambient temp from device sensor
        capability "Actuator"
        capability "Refresh"

        attribute "mode", "string"               // auto | manual | sleep | humidity (auto reverse-mapped from autoPro)
        attribute "mistLevel", "number"          // 1-9, actual reported
        attribute "virtualLevel", "number"       // 1-9, set level
        attribute "targetHumidity", "number"     // %, target
        attribute "water", "string"              // ok | empty | removed
        attribute "displayOn", "string"          // on | off
        attribute "childLock", "string"          // on | off
        attribute "autoStopEnabled", "string"    // on | off
        attribute "autoStopReached", "string"    // yes | no
        // active (cycle running) | paused (cycle stopped before it finished) | idle (no cycle;
        // Dry Mode: Power Off enabled) | off (no cycle; Dry Mode: Power Off disabled)
        attribute "dryingMode", "string"
        attribute "dryingTimeRemain", "number"   // seconds remaining in drying cycle
        // on | off — Dry Mode: Water Shortage (dry the wick when the tank runs out). Not reported
        // by firmware that lacks the setting; then the attribute stays unset.
        attribute "waterShortageDrying", "string"
        attribute "wickFilterLife", "number"     // 0-100 %
        attribute "timerRemain", "number"        // seconds
        attribute "pumpCleanStatus", "string"    // cleaning | idle (water pump self-clean cycle)
        attribute "pumpCleanRemain", "number"    // seconds remaining in pump clean cycle
        attribute "info", "string"               // HTML summary
        attribute "diagnostics", "string"        // captureDiagnostics() output
        // "true" | "false" — parent marks "false" after 3 self-heal attempts fail; flips back to "true" on first successful poll (BP21)
        attribute "online", "string"

        command "setMode",            [[name:"Mode*",            type:"ENUM",   constraints:["auto","manual","sleep","humidity"]]]
        command "setMistLevel",       [[name:"Level*",           type:"NUMBER", description:"1-9"]]
        command "setTargetHumidity",  [[name:"Percent*",         type:"NUMBER", description:"30-80"]]
        command "setDisplay",         [[name:"On/Off*",          type:"ENUM",   constraints:["on","off"]]]
        command "setChildLock",       [[name:"On/Off*",          type:"ENUM",   constraints:["on","off"]]]
        command "setAutoStop",        [[name:"On/Off*",          type:"ENUM",   constraints:["on","off"]]]
        command "setDryingMode",      [[name:"Dry Mode: Power Off*", type:"ENUM", constraints:["on","off"],
                                        description:"Dries the wick automatically after the humidifier is switched off. Does not start a drying cycle (use Start Drying). Separate from Dry Mode: Water Shortage."]]
        command "setWaterShortageDrying", [[name:"Dry Mode: Water Shortage*", type:"ENUM", constraints:["on","off"],
                                        description:"Dries the wick automatically when the water tank runs out. Separate from Dry Mode: Power Off."]]
        command "startDrying",        [[name:"Cycle",            type:"ENUM",   constraints:["2 hours","30 minutes"],
                                        description:"Starts a wick drying cycle; the humidifier turns itself on to dry. Blank = the unit's last cycle length (2 hours if unknown)."]]
        // stopDrying: pauses the drying cycle and leaves the humidifier OFF (the unit always ends off).
        command "stopDrying"
        command "toggle"
        command "captureDiagnostics"
    }

    preferences {
        input "descriptionTextEnable", "bool", title: "Enable descriptive (info-level) logging?", defaultValue: true
        input "debugOutput", "bool", title: "Enable debug logging?", defaultValue: false
    }
}

// Lifecycle, refresh, toggle, update (0/1/2-arg), hubBypass, httpOk
// are provided by #include level99.LevoitHumidifier (LevoitHumidifierLib.groovy).

// ---------- Power ----------
// Power on/off provided by #include level99.LevoitHumidifier; payload supplied via this hook.
// V2-family switch payload: {powerSwitch: 0|1, switchIdx: 0}
Map powerPayload(boolean on){ [powerSwitch: on ? 1 : 0, switchIdx: 0] }
// LevoitHumidifier hook: state keys kept across Save Preferences (updated() clears the rest).
// The drying state stopDrying() gates on (without it a Stop Drying after a save and before the
// next poll would send nothing while a cycle runs), and the cycle length a blank startDrying()
// reuses (without it that call would send 2 hours).
List preservedStateKeys(){ ["lastDryingMode", "dryingStartPendingAt", "dryingLevel"] }
// LevoitHumidifier hook after a successful power write. A power-off pauses a running drying cycle
// (the unit reports dryingState 2, remain frozen; live-verified), so report it paused now rather
// than at the next poll. A power-on during a cycle changes nothing (drying continues).
void afterPowerWrite(boolean on){ if (!on) markDryingPausedIfActive() }

// toggle: provided by #include level99.LevoitHumidifier (state.lastSwitchSet preferred pattern)

// ---------- Mode ----------
// BP24: SHOULD-ON — asking an off device to change mode auto-turns it on (matches speed/level
//   setters; pyvesync set_mode has no power gate and sets device ON on success). ensureSwitchOn()
//   runs AFTER validation so invalid input cannot wake an off device.
// Returns true only when the device is (or is heading to) the requested mode — a clean boolean
// so callers (e.g. setMistLevel's sleep-exit) can gate a follow-on write on the mode change
// actually taking. Invalid/blank input and a failed cloud write return false.
def setMode(mode){
    logDebug "setMode(${mode})"
    if (!requireNonEmptyEnum(mode, "setMode")) return false
    String m = (mode as String).trim().toLowerCase()
    // "humidity" is a work mode of its own (pyvesync device_map lists autoPro/sleep/humidity/manual
    // for LEH-S601S); it is sent and reported verbatim.
    if (!(m in ["auto","manual","sleep","humidity"])) { logError "Invalid mode: ${m}"; recordError("Invalid mode: ${m}", [method:"setHumidityMode"]); return false }
    ensureSwitchOn()
    // BP30 Layer 3: drop an identical mode write issued within the storm dedup window. An
    // out-of-window re-request always fires, so a drifted cloud state stays correctable from
    // Hubitat (see isDuplicateWrite). The turningOn/powerOnPending guard keeps an in-flight
    // power-on's establishment write from being suppressed. Layers 1+2 are the primary storm fix.
    // A dedup-suppress means an identical mode write was sent within the window (succeeded, or is
    // still in flight; a failed one clears the slot) — return true so a sleep-exit caller proceeds
    // rather than aborting on a redundant-but-correct request.
    if (stormDuplicate("mode", m, "setMode")) return true
    // autoPro is the canonical API value for "auto" on Superior 6000S
    String apiMode = (m == "auto") ? "autoPro" : m
    def resp = hubBypass("setHumidityMode", [workMode: apiMode], "setHumidityMode(${apiMode})")
    if (httpOk(resp)) {
        state.mode = m
        device.sendEvent(name:"mode", value: m)
        logInfo "Mode: ${m}"
        // A mode write pauses a running drying cycle; the unit stays on (live-verified).
        markDryingPausedIfActive()
        return true
    } else {
        clearDuplicateWrite("mode")   // B1: failed write must not suppress an immediate retry
        reportWriteError("Mode write failed: ${m}", [method:"setHumidityMode"])
        return false
    }
}

// ---------- Mist level ----------
// BP30: intentionally NOT dedup-gated — setMistLevel is a SwitchLevel setpoint, not a
// redundant-mode storm vector; its collision class is already killed by L1 serialization.
// (Same rationale fleet-wide for every humidifier's setMistLevel; see the BP30 fix-scope waiver.)
def setMistLevel(level){
    logDebug "setMistLevel(${level})"
    if (!requireNotNull(level, "setMistLevel")) return
    // BP24: SHOULD-ON — mist-level command; calls ensureSwitchOn() below (SwitchLevel convention).
    // setMistLevel(0) means "turn off" (SwitchLevel/MistLevel convention; release-notes contract for
    // all humidifiers). Evaluate the power-off branch BEFORE the sleep-mode short-circuit so a
    // setMistLevel(0) issued while sleeping still powers the device off rather than silently skipping.
    // BP28: distinguish explicit 0 (-> off) from non-numeric garbage (-> ignore, device unchanged).
    Integer lvl = parseLevelOrNull(level)
    if (lvl == null) { logWarn "setMistLevel: ignoring non-numeric value '${level}'"; return }
    if (lvl <= 0) { off(); return }
    Integer clamped = Math.max(1, Math.min(9, lvl))
    // BP24 SHOULD-ON: a positive mist-level command should take effect. Sup6000S V2 firmware
    // rejects setVirtualLevel while in sleep mode (inner code -1), so RESOLVE the blocker rather
    // than dead-ending: exit sleep first (switch to manual, which also powers the device on), then
    // write the level. If the mode-exit cloud write FAILS, stop and do NOT emit a level the device
    // never took (BP29): report and return. A slightly-stale mode read degrades gracefully either
    // way — a false "sleep" just issues a harmless redundant manual write, a false non-"sleep" lets
    // the firmware reject and reportWriteError surface it.
    if (device.currentValue("mode") == "sleep") {
        if (!setMode("manual")) {
            logWarn "setMistLevel: could not exit sleep mode; mist level ${clamped} not applied"
            return
        }
    }
    ensureSwitchOn()
    def resp = hubBypass("setVirtualLevel", [levelIdx: 0, virtualLevel: clamped, levelType: "mist"], "setVirtualLevel(${clamped})")
    if (httpOk(resp)) {
        state.virtualLevel = clamped
        device.sendEvent(name:"virtualLevel", value: clamped)
        device.sendEvent(name:"level", value: percentFromLevel(clamped))
        logInfo "Mist level: ${clamped}"
    } else {
        reportWriteError("Mist level write failed: ${clamped}", [method:"setVirtualLevel"])
    }
}

// 2-arg setLevel overload — Hubitat SwitchLevel capability standard signature.
// VeSync devices do NOT support hardware-level fade/duration, so the duration
// parameter is intentionally ignored. Delegates to the 1-arg version.
// Without this overload, any caller using the standard 2-arg form (Rule Machine
// with duration, dashboard tiles, MCP setLevel(N, D), third-party apps) throws
// MissingMethodException — Hubitat sandbox catches it silently and the command
// fails without user feedback.
def setLevel(val, duration) {
    setLevel(val)
}

// SwitchLevel capability path: map 0-100 to 1-9
// SwitchLevel convention: setLevel(0) means "turn off" (Hubitat capability contract).
// Without this guard, pct=0 → levelFromPercent(0) → 1 → setMistLevel(1) → ensureSwitchOn()
// turns an off device ON at level 1 — inverted behaviour.
def setLevel(val){
    logDebug "setLevel(${val})"
    // BP28: distinguish explicit 0 (-> off) from non-numeric garbage (-> ignore, device unchanged).
    Integer pct = parseLevelOrNull(val)
    if (pct == null) { logWarn "setLevel: ignoring non-numeric value '${val}'"; return }
    pct = Math.max(0, Math.min(100, pct))
    if (pct == 0) { off(); return }
    Integer lvl = levelFromPercent(pct)
    // BP29: do NOT pre-emit the level here. setMistLevel's success branch emits the reconciled
    // level (percentFromLevel(clamped)); pre-emitting fired a level event even when setMistLevel
    // short-circuited without a write (e.g. sleep-mode reject), reporting a level the device never took.
    setMistLevel(lvl)
}

// ---------- Target humidity ----------
def setTargetHumidity(percent){
    logDebug "setTargetHumidity(${percent})"
    if (!requireNotNull(percent, "setTargetHumidity")) return
    Integer p = safeIntArg(percent, 0)
    if (p <= 0) { logWarn "setTargetHumidity called with ${p} -- 0% is not a valid target humidity; ignoring"; return }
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

// ---------- Feature setters ----------
// V2-line shared bodies via lib; delegators preserve method-presence semantics.
// BP24: NO-ON — configures a device preference; powering on is not implied.
// BUG #212: Sup6000S V2 firmware rejects setDisplay during sleep mode (inner code -1).
// Skip with an INFO explanation rather than logging a false-positive ERROR. Returns false: the
// display was not changed.
def setDisplay(onOff) {
    if (!requireNonEmptyEnum(onOff, "setDisplay")) return false
    if (device.currentValue("mode") == "sleep") {
        logInfo "Skipping setDisplay during sleep mode (Sup6000S firmware rejects preference writes in sleep mode; change mode first)"
        return false
    }
    // true when the display already matches or the write succeeded; false on a refused write.
    return doSetDisplayScreenSwitch(onOff)
}
// BP24: NO-ON — configures a device preference; powering on is not implied.
def setAutoStop(onOff) { doSetAutoStopSwitch(onOff) }

// BP24: NO-ON — configures a device preference; powering on is not implied.
def setChildLock(onOff){
    logDebug "setChildLock(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setChildLock")) return false
    // BP25: derive canonical on/off for sendEvent and C3 gate — never emit raw "true"/"1"/"yes".
    String val = (onOff as String).trim().toLowerCase()
    String canon = canonOnOff(val)
    if (device.currentValue("childLock") == canon) return true
    Integer v = (canon == "on") ? 1 : 0
    def resp = hubBypass("setChildLock", [childLockSwitch: v], "setChildLock(${canon})")
    if (httpOk(resp)) {
        device.sendEvent(name:"childLock", value: canon)
        logInfo "Child lock: ${canon}"
    } else { reportWriteFailure("Child lock write failed", resp, [method:"setChildLock"]) }
}

// BP24: NO-ON — configures a device preference; powering on is not implied.
// Sets the app's "Dry Mode: Power Off" option (automatic wick drying after power-off). It does NOT
// start a drying cycle — startDrying does that.
def setDryingMode(onOff){
    logDebug "setDryingMode(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setDryingMode")) return false
    // No C3 idempotency gate: the dryingMode attribute reflects the hardware's current drying
    // state (active/paused/idle/off), not the autoDryingSwitch user preference that this
    // method writes. Comparing against dryingMode would incorrectly suppress the write when
    // the device is mid-cycle (state="active", user-pref="on").
    String canon = canonOnOff(onOff)
    Integer v = (canon == "on") ? 1 : 0
    def resp = hubBypass("setDryingMode", [autoDryingSwitch: v], "setDryingMode(${canon})")
    if (httpOk(resp)) logInfo "Dry Mode: Power Off set: ${canon}"
    else { reportWriteFailure("Drying mode write failed", resp, [method:"setDryingMode"]) }
}

// BP24: NO-ON — configures a device preference; powering on is not implied.
// Sets the app's "Dry Mode: Water Shortage" option: the unit dries the wick when the water tank
// runs out. It is a separate setting from setDryingMode (Dry Mode: Power Off) and reported as its
// own top-level status field, so the waterShortageDrying attribute is the preference itself and
// the C3 gate below compares against it. The request body is a boolean, as the VeSync app sends
// it (the other switches on this unit take 0/1).
// Returns true when the setting already matches or the write succeeded; false otherwise.
def setWaterShortageDrying(onOff){
    logDebug "setWaterShortageDrying(${onOff})"
    if (!requireNonEmptyEnum(onOff, "setWaterShortageDrying")) return false
    // BP25: derive canonical on/off for sendEvent, the C3 gate and the payload.
    String val = (onOff as String).trim().toLowerCase()
    String canon = canonOnOff(val)
    if (device.currentValue("waterShortageDrying") == canon) return true
    Boolean v = (canon == "on")
    def resp = hubBypass("setWaterShortageDrying", [waterShortageDryingSwitch: v], "setWaterShortageDrying(${canon})")
    Boolean ok = httpOk(resp)
    if (ok) {
        device.sendEvent(name:"waterShortageDrying", value: canon)
        logInfo "Dry Mode: Water Shortage set: ${canon}"
    } else {
        reportWriteFailure("Water shortage drying write failed${vesyncRefusalDetail(resp)}", resp, [method:"setWaterShortageDrying"])
    }
    return ok
}

// ---------- Wick drying cycle ----------
// Both commands use bypassV2 setDryingMode with a dryingLevel payload (live-verified on an
// LEH-S601S-WUS, 2026-12-13; pyvesync has no fixture for it). Level 1 runs ~7200 s, level 2
// ~1800 s. Level 3 is accepted but the unit runs it as level 2, so it is not offered.
@groovy.transform.Field static final Map DRYING_CYCLES = ["2 hours": 1, "30 minutes": 2]
// Reported dryingLevel -> level a blank-cycle startDrying sends (anything else sends 1).
@groovy.transform.Field static final Map STORED_DRYING_LEVEL_TO_SEND = [1: 1, 2: 2, 3: 2]

// BP24: NO-ON — the driver never calls on() first. The unit powers itself on to dry (it reports
// powerSwitch 1 while drying, workMode unchanged) whether it was off or on; on() would start
// humidifying instead, which is not what was asked.
// No C3 idempotency gate: this is an action, not an on/off preference. Gating on dryingMode would
// block a restart with a different cycle length and a correction when the cached state has drifted.
def startDrying(cycle = null){
    logDebug "startDrying(${cycle})"
    Integer level
    // BP18: a blank Rule Machine slot (null / "") is the documented "use the last cycle length" case.
    if (cycle == null || (cycle as String).trim().isEmpty()) {
        // 1 and 2 are reused; 3 is what the unit runs as 2; unknown or 0 falls back to 1.
        level = (STORED_DRYING_LEVEL_TO_SEND[state.dryingLevel as Integer] ?: 1) as Integer
    } else {
        String c = (cycle as String).trim().toLowerCase().replaceAll(/\s+/, " ")
        level = DRYING_CYCLES[c] as Integer
        if (level == null) {
            logError "Invalid drying cycle: ${cycle} (expected one of ${DRYING_CYCLES.keySet()})"
            recordError("Invalid drying cycle", [method:"startDrying"])
            return false
        }
    }
    String label = DRYING_CYCLES.find { it.value == level }?.key
    def resp = hubBypass("setDryingMode", [dryingLevel: level], "startDrying(${level})")
    // httpOk checks VeSync's inner result code too: the unit can refuse a start with HTTP 200,
    // top-level code 0 and "request success", carrying the refusal only in result.code
    // (seen live: 11017000, which pyvesync's utils/errors.py names BYPASS_NOT_SUPPORTED).
    if (httpOk(resp)) {
        // A blank call before the next poll reuses the cycle just started.
        state.dryingLevel = level
        // Until a poll reports the cycle running (or DRYING_START_PENDING_MS pass), the accepted
        // start counts as a running cycle, so a stopDrying right after it is sent, not skipped.
        state.dryingStartPendingAt = now()
        // BP30 cross-slot: a mode write now also pauses this cycle, so a repeat of the last mode
        // write must be sent, not dropped as a storm duplicate of one made before the cycle.
        clearDuplicateWrite("mode")
        logInfo "Wick drying start requested: ${label}"
        return true
    }
    reportWriteFailure("Start drying write failed: ${label}${vesyncRefusalDetail(resp)}", resp, [method:"startDrying"])
    return false
}

// BP24: NO-ON — stopping a cycle never powers the unit on; it always ends OFF (even if it was
// humidifying before the cycle started).
// Sent ONLY while a cycle is running. With no cycle running the same stop is accepted and turns
// the unit OFF while leaving the drying state as it was (live-verified), so it is not sent: the
// requested end state, "not drying", already holds. The last poll can be out of date (the cycle
// may have ended, or been paused in the VeSync app or by a rule, since), so stopDrying first reads
// the unit's current status (the same read a poll makes, applied as a poll would be):
//   - it reports dryingState 1 (drying): the stop is sent;
//   - it reports 0 or 2 (done / paused): the stop is sent only if a start was accepted less than
//     DRYING_START_PENDING_MS ago (a reply right after a start can still report the old state);
//   - the read failed or carried no drying state: the last known state decides (dryingCycleActive).
// This gate reads the driver's drying state, not the dryingMode attribute.
def stopDrying(){
    logDebug "stopDrying()"
    Integer fresh = readDryingState()
    boolean running
    if (fresh == null) {
        logDebug "stopDrying: no current drying state from the status read; deciding on the last known state"
        running = dryingCycleActive()
    } else {
        running = (fresh == 1) || dryingStartPending()
    }
    if (!running) {
        logInfo "Stop drying: the drying cycle is not running (paused or done); nothing sent (a stop sent now would turn the humidifier off)"
        return true
    }
    def resp = hubBypass("setDryingMode", [dryingLevel: 0, exitDryState: 1], "stopDrying")
    if (httpOk(resp)) {
        // The unit ends off and the cycle is paused (live-verified), so report both now, as off()
        // does for the switch: switch, toggle's lastSwitchSet, and no open power-on window.
        // Otherwise a following setMistLevel / toggle would read "on" and skip powering it back on.
        clearPowerOnWindow()
        emitSwitchState(false)
        markDryingPausedIfActive()
        logInfo "Wick drying stop requested (the cycle pauses and the humidifier ends off)"
        return true
    }
    reportWriteFailure("Stop drying write failed${vesyncRefusalDetail(resp)}", resp, [method:"stopDrying"])
    return false
}

// How long an accepted start counts as a running cycle without a poll reporting dryingState 1.
// Matches the 180 s window the OasisMist 450S allows the cloud to catch up after a write: a poll
// soon after the start can still report the old state, and a firmware that never reports
// dryingState must not leave the start pending forever.
@groovy.transform.Field static final Long DRYING_START_PENDING_MS = 180_000L

// A drying cycle is running: the last reported dryingState was 1, or a start was accepted less
// than DRYING_START_PENDING_MS ago and no poll has reported the cycle running since.
private boolean dryingCycleActive(){
    if (state.lastDryingMode == "active") return true
    return dryingStartPending()
}

// A start was accepted less than DRYING_START_PENDING_MS ago and no reply has reported the cycle
// running since.
private boolean dryingStartPending(){
    Long startedAt = state.dryingStartPendingAt as Long
    return startedAt != null && (now() - startedAt) < DRYING_START_PENDING_MS
}

// stopDrying's status read: the request the poll makes (getHumidifierStatus), applied through
// applyStatus as a poll would be. Returns the reply's dryingState (0, 1 or 2), or null when the
// read failed (httpOk already reported it) or the reply carries no drying state; nothing else is
// logged, since the caller then falls back to the last known state.
private Integer readDryingState(){
    def resp = hubBypass("getHumidifierStatus", [:], "stopDrying status read")
    if (!httpOk(resp)) return null
    def status = resp.data
    if (!(status instanceof Map) || !status.result) return null
    Map r = peelEnvelope(status as Map)
    // A reply with no device fields is not applied: applyStatus would report its defaults (e.g.
    // the switch off) for a device it has no data about.
    if (r.isEmpty()) return null
    applyStatus(status)
    if (!(r.dryingMode instanceof Map)) return null
    Integer dState = parseLevelOrNull(r.dryingMode.dryingState)
    return (dState in [0, 1, 2]) ? dState : null
}

// Report a running cycle as paused (dryingState 2), as a power-off, a mode write and a stop all do.
private void markDryingPausedIfActive(){
    if (!dryingCycleActive()) return
    state.remove("dryingStartPendingAt")
    state.lastDryingMode = "paused"
    device.sendEvent(name:"dryingMode", value: "paused")
    logInfo "Wick drying paused"
}

// VeSync's own refusal for a failure line: the result code and message exactly as VeSync sent
// them (the top-level ones when the request itself was refused), e.g.
// " (VeSync result code 11017000, msg: request success)". Empty when there is no VeSync reply
// (an HTTP failure or a non-JSON body, which httpOk already logged).
private String vesyncRefusalDetail(resp){
    Map v = bypassVerdict(resp)
    if (!(v.kind in ["inner", "outer"])) return ""
    def body = resp.data
    def code = (v.kind == "inner") ? v.inner : v.outer
    def msg = (v.kind == "inner" && body.result instanceof Map && body.result.msg != null) ? body.result.msg : body.msg
    String where = (v.kind == "inner") ? "result code" : "top-level code"
    String m = (msg != null) ? ", msg: ${(msg as String).take(200)}" : ""
    return " (VeSync ${where} ${code}${m})"
}

// refresh, update (0/1/2-arg): provided by #include level99.LevoitHumidifier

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

    // Power
    def powerOn = asBool(r.powerSwitch)
    emitSwitchState(powerOn)

    // Current ambient humidity
    if (r.humidity != null) device.sendEvent(name:"humidity", value: r.humidity as Integer)

    // Target humidity (auto setpoint)
    if (r.targetHumidity != null) device.sendEvent(name:"targetHumidity", value: r.targetHumidity as Integer)

    // Temperature: API gives F × 10 (e.g. 683 → 68.3°F). emitTemperature (LevoitChildBase)
    // rounds to 1 decimal and converts to the hub's configured scale. A 0 reading is an
    // uninitialized sensor (as on the sibling drivers) and is skipped like a missing one.
    if (r.temperature != null && (r.temperature as Integer) != 0) emitTemperature(r.temperature as Integer)

    // Mode — reverse-map autoPro -> auto for user-friendly reporting
    String workMode = (r.workMode ?: "manual") as String
    String reportedMode = (workMode == "autoPro") ? "auto" : workMode
    state.mode = reportedMode
    device.sendEvent(name:"mode", value: reportedMode)

    // Wick drying cycle running? While drying the unit reports powerSwitch 1 but does not mist, so
    // the ACTIVE mist readouts (mistLevel, info tile) are clamped as if it were off.
    Map dryMap = (r.dryingMode instanceof Map) ? (r.dryingMode as Map) : null
    Integer dState = (dryMap != null) ? (dryMap.dryingState as Integer) : null
    // Effective drying state: this reply's dryingState when present; otherwise the last known one
    // (a reply without dryingState leaves dryingMode unchanged, so the clamp must follow it).
    boolean drying = (dState != null) ? (dState == 1) : (state.lastDryingMode == "active")
    boolean misting = powerOn && !drying

    // Mist levels: mistLevel = actual reported, virtualLevel = requested set level
    // BP#6: clamp the actual mist level to 0 when off or drying (mistLevel retains last-set value while off).
    if (r.mistLevel != null) {
        device.sendEvent(name:"mistLevel", value: clampOffLevel(r.mistLevel as Integer, misting))
    }
    if (r.virtualLevel != null) {
        Integer vl = r.virtualLevel as Integer
        // virtualLevel / level are the SETPOINT (dimmer/SwitchLevel target) — intentionally
        // retain their value while off so the slider shows what the device will run at next.
        device.sendEvent(name:"virtualLevel", value: vl)
        device.sendEvent(name:"level", value: percentFromLevel(vl))
    }

    // Water status — removed takes priority over empty
    String water = "ok"
    if (asBool(r.waterTankLifted))  water = "removed"
    else if (asBool(r.waterLacksState)) water = "empty"
    if (state.lastWater != water) logInfo "Water: ${water}"
    state.lastWater = water
    device.sendEvent(name:"water", value: water)

    // Display: prefer screenState (actual) over screenSwitch (config) if both present.
    // asBool() coercion (matches the sibling display blocks) — never throws on a String
    // flag value; the null-guard avoids emitting a bogus "off" when neither field is present.
    def displayRaw = r.screenState != null ? r.screenState : r.screenSwitch
    if (displayRaw != null) {
        device.sendEvent(name:"displayOn", value: asBool(displayRaw) ? "on" : "off")
    }

    // Child lock
    device.sendEvent(name:"childLock", value: asBool(r.childLockSwitch) ? "on" : "off")

    // Auto-stop: config (switch) vs active state
    device.sendEvent(name:"autoStopEnabled", value: asBool(r.autoStopSwitch) ? "on" : "off")
    device.sendEvent(name:"autoStopReached", value: asBool(r.autoStopState) ? "yes" : "no")

    // Drying mode — nested map {dryingLevel, autoDryingSwitch, dryingRemain, dryingState}.
    // dryingState enum (VeSync app DryingState and pyvesync const.py agree): 0=DONE, 1=DOING, 2=PAUSE.
    // 2 is a cycle stopped before it finished (remain frozen; the unit ends off), NOT a finished one.
    if (dryMap != null) {
        Integer dAuto   = dryMap.autoDryingSwitch as Integer
        Integer dRemain = dryMap.dryingRemain as Integer
        // Remember the unit's cycle length so startDrying() with a blank cycle can reuse it. Only a
        // real cycle length (1-3) is kept; anything else leaves the last known one. While a start
        // is pending, only a reply showing the cycle running is taken: an earlier one can still
        // carry the previous cycle's length.
        Integer dLevel = dryMap.dryingLevel as Integer
        boolean staleLevel = dryingStartPending() && dState != 1
        if (!staleLevel && dLevel != null && dLevel >= 1 && dLevel <= 3) state.dryingLevel = dLevel
        if (dState == null) {
            // No dryingState in this reply: leave dryingMode, its history and the logs as they are
            // rather than guessing idle/off (which could also log a false "complete").
            if (dRemain != null) device.sendEvent(name:"dryingTimeRemain", value: dRemain)
        } else {
            String dryingStr
            switch (dState) {
                case 1:  dryingStr = "active";  break  // drying the wick now
                case 2:  dryingStr = "paused";  break  // cycle stopped before it finished
                default: dryingStr = (dAuto == 1) ? "idle" : "off"  // 0: done / no cycle
            }
            String prevDrying = state.lastDryingMode as String
            // No log on the first poll (no previous state): that is not a transition.
            if (prevDrying != null && prevDrying != dryingStr) {
                if (dryingStr == "active") logInfo "Wick drying cycle started"
                if (dryingStr == "paused") logInfo "Wick drying paused"
                // Complete only when a running cycle ran out (1 -> 0), not on a pause.
                if (prevDrying == "active" && (dryingStr == "idle" || dryingStr == "off")) logInfo "Wick drying cycle complete"
            }
            state.lastDryingMode = dryingStr
            // A reported running cycle ends the pending start; any other state leaves it to expire,
            // since a poll right after the start can still report the old state.
            if (dState == 1) state.remove("dryingStartPendingAt")
            device.sendEvent(name:"dryingMode",       value: dryingStr)
            device.sendEvent(name:"dryingTimeRemain", value: dRemain ?: 0)
        }
    }

    // Dry Mode: Water Shortage — a top-level 0/1 switch (a sibling of waterLacksState, not part of
    // the dryingMode map). Absent on firmware without the setting: emit nothing then.
    if (r.waterShortageDryingSwitch != null) {
        device.sendEvent(name:"waterShortageDrying", value: asBool(r.waterShortageDryingSwitch) ? "on" : "off")
    }

    // Water pump cleaning cycle status (Superior 6000S exclusive — undocumented in pyvesync)
    // cleanStatus is a 0/1 flag (0 = idle, 1 = cleaning) — asBool() coercion never throws on
    // a String value; remainTime is a genuine numeric, so it keeps its plain `as Integer`.
    if (r.waterPump instanceof Map) {
        Integer pumpRemain = r.waterPump.remainTime as Integer
        device.sendEvent(name:"pumpCleanStatus", value: asBool(r.waterPump.cleanStatus) ? "cleaning" : "idle")
        device.sendEvent(name:"pumpCleanRemain", value: pumpRemain ?: 0)
    }

    // Wick filter life
    if (r.filterLifePercent != null) {
        Integer wfl = r.filterLifePercent as Integer
        device.sendEvent(name:"wickFilterLife", value: wfl)
        Integer lastWfl = state.lastWickLife as Integer
        if (lastWfl == null || lastWfl >= 20) {
            if (wfl < 10) logInfo "Wick filter at ${wfl}% — consider cleaning or replacement (urgent)"
            else if (wfl < 20) logInfo "Wick filter at ${wfl}% — consider cleaning or replacement"
        } else if (lastWfl >= 10 && wfl < 10) {
            logInfo "Wick filter at ${wfl}% — consider cleaning or replacement (urgent)"
        }
        state.lastWickLife = wfl
    }

    // Timer remaining
    if (r.timerRemain != null) device.sendEvent(name:"timerRemain", value: r.timerRemain as Integer)

    // Info HTML — use local variables; don't read device.currentValue (may race with sendEvent)
    def parts = []
    if (r.humidity != null)          parts << "Humidity: ${r.humidity as Integer}%"
    if (r.targetHumidity != null)    parts << "Target: ${r.targetHumidity as Integer}%"
    // BP#6: the info tile shows the SET mist level (virtualLevel setpoint), clamped to "off"
    // when the device is powered off or drying, so the tile doesn't claim a running mist level.
    // The virtualLevel/level ATTRIBUTES above keep the raw setpoint (dimmer convention) — only
    // this human-readable label is clamped for display.
    if (r.virtualLevel != null) {
        Integer mistDisplay = clampOffLevel(r.virtualLevel as Integer, misting)
        parts << "Mist: ${mistDisplay > 0 ? 'L'+mistDisplay+' (1-9)' : (drying ? 'off (drying wick)' : 'off')}"
    }
    parts << "Mode: ${reportedMode}"
    parts << "Water: ${water}"
    if (r.filterLifePercent != null) parts << "Wick: ${r.filterLifePercent as Integer}%"
    device.sendEvent(name:"info", value: parts.join("<br>"))
}

// ---------- Internal helpers ----------
private int percentFromLevel(Integer lvl){
    if (lvl == null || lvl < 1) return 0
    if (lvl >= 9) return 100
    // Level 1 is the lowest ACTIVE mist level, not "off": (lvl-1)*12.5 gave level 1 -> 0%, and 0%
    // conventionally means OFF in SwitchLevel — contradicting switch=on while the device mists at L1.
    // Floor an active level at 1% so a running L1 never emits level 0.
    return Math.max(1, Math.round((lvl - 1) * (100.0 / 8.0)) as int)
}

private int levelFromPercent(Integer pct){
    if (pct == null || pct <= 0) return 1
    if (pct >= 100) return 9
    int lvl = Math.floor(pct * 8.0 / 100.0).intValue() + 1
    return Math.max(1, Math.min(9, lvl))
}

// logDebug, logError, logWarn, logInfo, logDebugOff, ensureDebugWatchdog
// are provided by #include level99.LevoitChildBase (LevoitChildBaseLib.groovy).
// hubBypass, httpOk provided by #include level99.LevoitHumidifier.

// ------------- END -------------
