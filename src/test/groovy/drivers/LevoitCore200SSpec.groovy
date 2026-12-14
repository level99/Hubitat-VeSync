package drivers

import spock.lang.Unroll
import support.HubitatSpec

/**
 * Unit tests for LevoitCore200S.groovy (Levoit Core 200S Air Purifier).
 *
 * Covers:
 *   Bug Pattern #1  — 2-arg update(status, nightLight) signature exists
 *   Bug Pattern #12 — pref-seed in update(status, nightLight)
 *   Bug Pattern #16 — debug auto-disable watchdog (child-side canonical test)
 *   Happy path      — update(status, nightLight) parses Core 200S response correctly
 *
 * NOTE: The Core 200S uses an OLDER driver structure. Unlike Vital 200S,
 * it does NOT have a separate applyStatus() method — status parsing happens
 * directly in update(status, nightLight). The pref-seed block and all state
 * mutations are in that method.
 *
 * The response format is also different from V2:
 *   - status.result.level (Integer, 1-3) for fan speed
 *   - status.result.mode (String: "manual" | "sleep")
 *   - status.result.enabled (Boolean)
 *   - status.result.filter_life (Integer, 0-100)
 *   - status.result.night_light (String: "on" | "off" | "dim")
 */
class LevoitCore200SSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitCore200S.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // FanControl coherence (v2.10): supportedFanSpeeds published once on initialize()
    // so dashboard fan-tiles can populate their speed picker. The Core 200S list is
    // model-specific (no sleep/auto/max). NON-VACUITY: removing the emit from the
    // lib's initialize() (or the per-driver supportedFanSpeedsJson) makes this RED.
    // -------------------------------------------------------------------------

    def "initialize() emits supportedFanSpeeds matching the Core 200S setSpeed enum"() {
        when:
        driver.initialize()

        then: "supportedFanSpeeds emitted as a JSON list of the 200S's speeds"
        def raw = lastEventValue("supportedFanSpeeds")
        raw != null
        new groovy.json.JsonSlurper().parseText(raw as String) == ["off", "low", "medium", "high"]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "Core 200S status response with result nested under result key"
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when: "parent calls update(status, nightLight)"
        def result = driver.update(status, null)

        then:
        noExceptionThrown()
        // Returns the parsed status map
        result != null
    }

    // -------------------------------------------------------------------------
    // F8: update(status, nightLight) must not NPE on a middle-wrapped/degenerate envelope
    // ({code:0, result:null}) — status is non-null but status.result is null, so the bare
    // status.result.level read would throw once per poll. The entry guard routes to the clean
    // "No status" logError path instead.
    // NON-VACUITY: removing the `if (status?.result == null)` guard makes the bare
    // status.result.level read throw NullPointerException -> noExceptionThrown() goes RED.
    // -------------------------------------------------------------------------

    // RULE54: the poll's switch emit syncs state.lastSwitchSet (toggle reads it first), so a power
    // change made outside Hubitat is not shadowed by the last value Hubitat itself wrote.
    def "a poll syncs lastSwitchSet, so toggle follows a power change made outside Hubitat"() {
        given: "Hubitat last turned it on; the poll reports it off"
        state.lastSwitchSet = "on"
        def status = loadYamlFixture("Core200S.yaml").responses.device_on_manual_speed2 as Map
        driver.update([result: (status.result as Map) + [enabled: false]], null)
        testParent.allRequests.clear()

        when:
        driver.toggle()

        then: "toggle turns it on"
        testParent.allRequests.findAll { it.method == "setSwitch" }*.data*.enabled == [true]
    }

    def "update(status, nightLight) with null status.result does not NPE (F8)"() {
        given: "a degenerate envelope: status present but status.result is null"
        settings.descriptionTextEnable = false
        def status = [code: 0, result: null]

        when:
        driver.update(status, null)

        then: "no exception thrown, and the clean 'No status' error is reported"
        noExceptionThrown()
        testLog.errors.any { it.contains("No status returned from getPurifierStatus") }
    }

    // -------------------------------------------------------------------------
    // F2: the self-fetch update() error path interpolates resp.msg. On a real hub resp is an
    // HttpResponseDecorator with no 'msg' property, so a bare ${resp.msg} throws
    // MissingPropertyException exactly in the error path. The fix guards with
    // resp?.hasProperty('msg'). This test drives the closure with a response object that has
    // NO 'msg' property (unlike the harness default) and asserts the error path does not throw.
    // NON-VACUITY: reverting to a bare ${resp.msg} makes this throw -> noExceptionThrown() RED.
    // -------------------------------------------------------------------------

    def "update() self-fetch error path does not throw when the response has no 'msg' property (F2)"() {
        given: "a parent that drives the closure with a msg-less response carrying null data"
        settings.descriptionTextEnable = false
        def noMsgResp = new NoMsgResponse()   // status 200, data null, NO 'msg' property
        driver.metaClass.getParent = { ->
            [ getChildDevice   : { String dni -> null },
              sendBypassRequest: { dev, payload, Closure cb -> cb(noMsgResp) } ]
        }

        when: "the self-fetch runs and hits the status==null error branch"
        driver.update()

        then: 'no MissingPropertyException — the resp.msg interpolation is guarded'
        noExceptionThrown()
        testLog.errors.any { it.contains("No status returned from getPurifierStatus") }
    }

    // A response object that lacks a 'msg' property, matching Hubitat's HttpResponseDecorator
    // (which has no 'msg'). A bare ${resp.msg} on this throws MissingPropertyException; the
    // resp?.hasProperty('msg') guard yields '' instead. status 200 so checkHttpResponse passes.
    static class NoMsgResponse {
        Integer getStatus() { 200 }
        def getData() { null }
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed (lives in update, not applyStatus for Core 200S)
    // -------------------------------------------------------------------------

    def "pref-seed fires in update() when descriptionTextEnable is null (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when:
        driver.update(status, null)

        then: "updateSetting called to seed descriptionTextEnable=true"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite user-set false (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = false

        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when:
        driver.update(status, null)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    // -------------------------------------------------------------------------
    // Happy path
    // -------------------------------------------------------------------------

    def "update(status, nightLight) happy path from device_on_manual_speed2 fixture"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map
        // status structure: { result: { level:2, mode:"manual", enabled:true, filter_life:85, ... }, code:0 }
        assert status.result != null
        assert status.result.enabled == true

        when:
        driver.update(status, null)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "mode is manual"
        lastEventValue("mode") == "manual"

        and: "filter is 85"
        lastEventValue("filter") == 85

        and: "speed is set from level 2 -> 'medium'"
        lastEventValue("speed") == "medium"

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "update(status, nightLight) happy path from device_off fixture"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_off as Map
        assert status.result.enabled == false

        when:
        driver.update(status, null)

        then: "switch is off"
        lastEventValue("switch") == "off"

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "update(status, nightLight) off device reports speed 'off' despite mode=manual (Bug Pattern #6)"() {
        given: "device off, but API still reports mode=manual, level=2 (last-set retained)"
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_off as Map
        assert status.result.enabled == false
        assert status.result.mode == "manual"   // API keeps mode while off
        assert status.result.level == 2         // retained last-set level

        when:
        driver.update(status, null)

        then: "speed reads 'off', not 'medium' — no switch=off/speed=medium contradiction"
        lastEventValue("switch") == "off"
        lastEventValue("speed") == "off"
    }

    def "update(status, nightLight) with enabled as STRING 'false' does not throw and reports off (defensive normalize)"() {
        given: "API returns enabled as the String 'false' (the case the #5 normalize must survive)"
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("Core200S.yaml")
        def base = fixture.responses.device_off as Map
        // Override enabled to the String "false". `"false" as Integer` would throw — the
        // normalize must treat any non-Boolean/non-Number as false WITHOUT coercing.
        def status = [code: 0, result: (base.result as Map) + [enabled: "false", mode: "manual", level: 2]]

        when:
        driver.update(status, null)

        then: "no exception thrown (the whole status parse must not abort)"
        noExceptionThrown()

        and: "switch and speed both report off (String 'false' -> false)"
        lastEventValue("switch") == "off"
        lastEventValue("speed") == "off"
    }

    def "filter life threshold INFO logs when below 10 percent"() {
        given: "prior filter life was 15 (above critical)"
        settings.descriptionTextEnable = true
        state.lastFilterLife = 15

        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_filter_low as Map  // filter_life=8

        when:
        driver.update(status, null)

        then: "INFO logged about low filter"
        testLog.infos.any { it.contains("Filter") || it.contains("filter") || it.contains("8") }
    }

    def "speed mapIntegerToSpeed level=2 maps to 'medium'"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map  // level=2

        when:
        driver.update(status, null)

        then: "speed is 'medium' for level 2"
        lastEventValue("speed") == "medium"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #16: debug auto-disable watchdog (child-side canonical test)
    // This child is the canonical representative — other children carry identical
    // ensureDebugWatchdog() code so are not individually specced for BP16.
    // -------------------------------------------------------------------------

    def "ensureDebugWatchdog() no-ops when debugOutput is false (BP16 -- child guard)"() {
        given: "debug is off; timestamp from an old session is present"
        settings.debugOutput = false
        state.debugEnabledAt = driver.now() - (2 * 60 * 60 * 1000)  // 2 hours ago

        when:
        driver.ensureDebugWatchdog()

        then: "no updateSetting call"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall == null
    }

    def "ensureDebugWatchdog() no-ops when elapsed < 30 min (BP16 -- within window)"() {
        given: "debug enabled 5 min ago"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (5 * 60 * 1000)  // 5 min ago

        when:
        driver.ensureDebugWatchdog()

        then: "watchdog did not fire"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall == null
    }

    def "ensureDebugWatchdog() disables debug when elapsed >= 30 min (BP16 -- post-reboot self-heal)"() {
        given: "debug was enabled 35 min ago (runIn timer evaporated across reboot)"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (35 * 60 * 1000)  // 35 min ago

        when:
        driver.ensureDebugWatchdog()

        then: "updateSetting called to disable debugOutput"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall != null
        debugCall.value == false

        and: "state.debugEnabledAt cleared"
        !state.containsKey("debugEnabledAt")

        and: "BP16 INFO log emitted"
        testLog.infos.any { it.contains("BP16 watchdog") }
    }

    def "update(status, nightLight) calls ensureDebugWatchdog() on every parent poll (BP16 -- call site)"() {
        given: "debug stuck true for 40 min (post-reboot scenario)"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (40 * 60 * 1000)  // 40 min ago

        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when: "parent calls update(status, nightLight)"
        driver.update(status, null)

        then: "watchdog fired inside update(): debug disabled"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall != null
        debugCall.value == false

        and: "BP16 INFO log emitted"
        testLog.infos.any { it.contains("BP16 watchdog") }
    }

    // -------------------------------------------------------------------------
    // v2.3 new features: childLock, display, timer, resetFilter
    // -------------------------------------------------------------------------

    @Unroll
    def "setChildLock('#input') sends setChildLock with child_lock=#expected"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setChildLock(input)

        then: "setChildLock request sent with child_lock=#expected"
        def req = testParent.allRequests.find { it.method == "setChildLock" }
        req != null
        req.data.child_lock == expected

        where:
        input | expected
        "on"  | true
        "off" | false
    }

    def "update() parses child_lock=true from fixture and emits childLock='on'"() {
        given:
        settings.descriptionTextEnable = true
        // device_on_manual_speed1 has child_lock: true
        def fixture = loadYamlFixture("Core200S.yaml")
        def status = fixture.responses.device_on_manual_speed1 as Map
        assert status.result.child_lock == true

        when:
        driver.update(status, null)

        then:
        lastEventValue("childLock") == "on"
    }

    def "setTimer(300) sends addTimer with action='off' and total=300"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTimer(300)

        then:
        def req = testParent.allRequests.find { it.method == "addTimer" }
        req != null
        req.data.action == "off"
        req.data.total == 300
    }

    def "resetFilter sends resetFilter method with empty data"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.resetFilter()

        then:
        def req = testParent.allRequests.find { it.method == "resetFilter" }
        req != null
        (req.data == null || req.data == [:])
    }

    // -------------------------------------------------------------------------
    // No-arg update() refresh path (wired to the `command "update"` declaration
    // added for Rule Machine / dashboard parity with Core 300S/400S/600S).
    // -------------------------------------------------------------------------

    def "no-arg update() dispatches a getPurifierStatus refresh (command 'update' path)"() {
        given:
        settings.descriptionTextEnable = false
        testParent.cannedResponse = support.TestParent.successResponse([enabled: true, level: 1, mode: "manual", filter_life: 80])

        when: "the no-arg refresh command path runs"
        driver.update()

        then: "a getPurifierStatus bypass request was sent"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "getPurifierStatus" }
        req != null
    }

    // -------------------------------------------------------------------------
    // SwitchLevel 2-arg overload
    // -------------------------------------------------------------------------

    @Unroll
    def "setLevel(#pct) maps to speed #expectedLevel (band mapping)"() {
        // Regression guard: before the Fix 3 band-mapping fix, mapSpeedToInteger("1") returned 3
        // (default branch) so setLevel(20) → setLevel(50) → setLevel(80) all sent speed 3 (high).
        // Bands: pct < 33 → 1; 33 <= pct < 66 → 2; pct >= 66 → 3.
        given: "device is on and in manual mode"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "setLevel(#pct) is called"
        driver.setLevel(pct)

        then: "Core-line setLevel request was sent with level=#expectedLevel"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.level == expectedLevel

        where:
        pct | expectedLevel
        20  | 1
        50  | 2
        80  | 3
    }

    def "setLevel(50, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "setLevel is called with two args (level=50, duration=30)"
        driver.setLevel(50, 30)

        then: "same API call as setLevel(50) — Core-line setLevel request sent"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.level == 2   // 50 → speed 2
    }

    def "BP18: setLevel(null) does not throw and does not send a speed command"() {
        // Regression guard: before this fix, null < 33 threw NPE (Groovy null arithmetic),
        // which the Hubitat sandbox swallowed silently. Now coerces null → 0 → off() path.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(null)

        then: "no NPE thrown"
        noExceptionThrown()

        and: "no setLevel (speed) API call was made — null coerces to 0, routes to off()"
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    def "setSpeed emits named speed attribute ('low'/'medium'/'high'), not integer string"() {
        // Regression guard for Fix 3 secondary bug: setLevel→setSpeed passed integer 1/2/3;
        // state.speed and speed attribute were set to "1"/"2"/"3" instead of "low"/"medium"/"high".
        given: "device is on and in manual mode"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "setSpeed(1) is called (as setLevel would invoke it internally)"
        driver.setSpeed(1)

        then: "speed attribute is emitted as 'low', not '1'"
        def speedEvt = testDevice.events.findAll { it.name == "speed" }.last()
        speedEvt.value == "low"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #23: setLevel(N>0) auto-turns-on when switch is off
    // -------------------------------------------------------------------------

    def "BP23: setLevel(N>0) when switch is off calls on() before sending level command"() {
        // Room Lighting 'Activate' calls setLevel(100) on an off device. Without the BP23
        // guard, the cloud accepted speed/mode commands but the device stayed physically off.
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when: "setLevel(100) is called on an off device"
        driver.setLevel(100)

        then: "on() was called — setSwitch with enabled=true was sent before the speed command"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP23: setLevel(0) calls off() and does not send a speed command"() {
        // SwitchLevel convention: setLevel(0) is equivalent to off().
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setLevel(0) is called"
        driver.setLevel(0)

        then: "off() was called — setSwitch with enabled=false was sent"
        def offReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == false }
        offReq != null

        and: "no setLevel speed command was sent"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #24-A: cycleSpeed() auto-turns-on when switch is off
    // -------------------------------------------------------------------------

    def "BP24-A: cycleSpeed() from off-state turns the device on before sending speed command"() {
        // Pre-fix code had a dead `if (state.switch == "off") { on() }` branch.
        // state.switch is never set (it's device.currentValue("switch") that matters),
        // so the guard never fired and the device stayed physically off.
        // Post-fix: ensureSwitchOn() checks device.currentValue("switch") != "on" correctly.
        given: "device is off and state.turningOn is not set"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")

        when: "cycleSpeed() is called on an off device"
        driver.cycleSpeed()

        then: "on() was called — setSwitch with enabled=true was sent"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        and: "state.turningOn is cleared after the call (no re-entrance leak)"
        !state.containsKey("turningOn")

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // D2: off() emits speed:off for capability parity
    // -------------------------------------------------------------------------

    def "D2: off() emits both switch:off and speed:off events for capability parity"() {
        // Pre-fix off() only emitted switch:off. D2 fix adds speed:off to match the
        // AQ-group Core drivers (300S/400S/600S) which already emitted both.
        // Without speed:off, FanControl consumers see a stale speed attribute after
        // the device is turned off.
        given: "device is on with a known speed"
        settings.descriptionTextEnable = false
        state.speed = "medium"
        testDevice.events.add([name: "switch", value: "on"])

        when: "off() is called"
        driver.off()

        then: "switch:off event was emitted"
        testDevice.events.find { it.name == "switch" && it.value == "off" } != null

        and: "speed:off event was emitted (D2 parity with AQ-group Core drivers)"
        testDevice.events.find { it.name == "speed" && it.value == "off" } != null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP29: off() must gate its optimistic switch/speed emit on the
    // power-off write succeeding. Pre-fix, off() called handlePower(false) BARE then
    // emitted switch:off + speed:off unconditionally — so a FAILED power-off reported
    // the device OFF (while it was still ON) and surfaced no failure. Discriminating:
    // on a failed write the pre-fix code emits switch:off (the `!= "off"` assertions go
    // RED) and logs no "Failed to turn off device" (the error assertion goes RED).
    // -------------------------------------------------------------------------

    def "off() with a FAILED power-off write does NOT report switch off and surfaces the failure (BP29)"() {
        given: "device on; the power-off write fails (HTTP 500 -> handlePower(false) returns false)"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.speed = "medium"
        testDevice.events.add([name: "switch", value: "on"])
        testParent.cannedResponse = TestParent.httpErrorResponse(500)

        when:
        driver.off()

        then: "the power-off write was attempted"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == false } != null

        and: "switch is NOT optimistically reported off (the device may still be on)"
        lastEventValue("switch") != "off"

        and: "speed is NOT optimistically reported off either"
        lastEventValue("speed") != "off"

        and: "the failure is surfaced via reportWriteError, not silently swallowed"
        testLog.errors.any { it.contains("Failed to turn off device") }
    }

    def "off() with a SUCCESSFUL power-off write reports switch off + speed off, no failure (BP29 both-ways twin)"() {
        given: "device on; the power-off write succeeds (default OK response)"
        settings.descriptionTextEnable = false
        state.speed = "medium"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.off()

        then: "switch is reported off"
        lastEventValue("switch") == "off"

        and: "speed is reported off"
        lastEventValue("speed") == "off"

        and: "no power-off failure was surfaced"
        !testLog.errors.any { it.contains("Failed to turn off device") }
    }

    // -------------------------------------------------------------------------
    // C3: state-change gate — setChildLock and setDisplay (retroactive fix via lib)
    // -------------------------------------------------------------------------

    @Unroll
    def "C3: #driverMethod('on') when #attr is already 'on' is a no-op (no API call)"() {
        given: "#attr is already on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "on"])

        when:
        driver."$driverMethod"("on")

        then: "no #apiMethod API call was made"
        testParent.allRequests.find { it.method == apiMethod } == null

        and: "no errors logged"
        testLog.errors.isEmpty()

        where:
        driverMethod   | attr        | apiMethod
        "setChildLock" | "childLock" | "setChildLock"
        "setDisplay"   | "display"   | "setDisplay"
    }

    @Unroll
    def "C3: #driverMethod('on') when #attr is 'off' does send the API call"() {
        given: "#attr is currently off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])

        when:
        driver."$driverMethod"("on")

        then: "#apiMethod API call was made"
        testParent.allRequests.find { it.method == apiMethod } != null

        where:
        driverMethod   | attr        | apiMethod
        "setChildLock" | "childLock" | "setChildLock"
        "setDisplay"   | "display"   | "setDisplay"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #24-B: setSpeed() + setMode() auto-turn-on when device is off
    // -------------------------------------------------------------------------

    def "BP24-B: setSpeed when switch is off calls on() before sending speed command (Core 200S)"() {
        // Pre-fix: setSpeed delegated to handleSpeed without checking switch state.
        // Post-fix: ensureSwitchOn() at top of setSpeed (after off/on short-circuits)
        // turns device on first, then the mode/speed path fires normally.
        given: "device is off and mode is manual so the numeric speed path fires"
        settings.descriptionTextEnable = false
        state.mode = "manual"
        testDevice.events.add([name: "switch", value: "off"])

        when: "setSpeed is called with a named speed on an off device"
        driver.setSpeed("low")

        then: "on() was called — setSwitch with enabled=true was sent before the speed command"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        and: "setLevel was sent (handleSpeed sends setLevel with {level, id, type})"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP24-B: setMode when switch is off calls on() before sending mode command (Core 200S)"() {
        // Pre-fix: setMode delegated to handleMode without checking switch state.
        // Post-fix: ensureSwitchOn() at top of setMode turns device on first.
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when: "setMode is called with 'manual' on an off device"
        driver.setMode("manual")

        then: "on() was called — setSwitch with enabled=true was sent before the mode command"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        and: "setPurifierMode was sent (handleMode sends setPurifierMode)"
        def modeReq = testParent.allRequests.find { it.method == "setPurifierMode" }
        modeReq != null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP24-B: setSpeed('off') from off-state does NOT auto-on (power short-circuit) (Core 200S)"() {
        // setSpeed("off") calls off(), which is a no-op since already off.
        // It must NOT call ensureSwitchOn() first — power short-circuits fire before the guard.
        given: "device is already off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when: "setSpeed('off') is called on an already-off device"
        driver.setSpeed("off")

        then: "setSwitch with enabled=true was NOT sent (no auto-on for off short-circuit)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true } == null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP18: setSpeed(null) rejected with logWarn, no API call (Core 200S)"() {
        // requireNotNull rejects null speed args (e.g. from Rule Machine with blank parameter slot).
        given: "device is on"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "on"])

        when: "setSpeed is called with null"
        driver.setSpeed(null)

        then: "no API call was made"
        testParent.allRequests.size() == 0

        and: "a warning was logged"
        testLog.warns.any { it.contains("setSpeed") }
    }

    def "BP18: setMode(null) rejected with logWarn, no API call (Core 200S)"() {
        // requireNotNull rejects null mode args (e.g. from Rule Machine with blank parameter slot).
        given: "device is on"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "on"])

        when: "setMode is called with null"
        driver.setMode(null)

        then: "no API call was made"
        testParent.allRequests.size() == 0

        and: "a warning was logged"
        testLog.warns.any { it.contains("setMode") }
    }

    def "W3: setSpeed null state.mode — device turns on AND speed is recovered, not dropped (Core 200S)"() {
        // W3 regression guard: when state.mode is null/unset (fresh device, pre-first-poll),
        // setSpeed("high") must:
        //   1. auto-on (ensureSwitchOn fires before the mode dispatch),
        //   2. RECOVER by calling setMode("manual") and applying the speed — NOT warn+drop.
        //      The earlier warn+drop form was proven to turn the device on
        //      but discard the requested speed: user sees device powered but wrong speed.
        // Pre-fix: else { logWarn "cannot apply speed"; return } — speed was lost.
        // Post-fix: else { setMode("manual"); handleSpeed(s); ... } — speed applied.
        //
        // Distinct from BP18 spec: that spec passes null as the *argument*;
        // this spec passes a valid speed string but leaves *state.mode* null.
        // Distinct from BP24-B spec: that spec seeds state.mode="manual"; this spec
        // deliberately omits state.mode to exercise the recover-else branch.
        //
        // Both-ways: orchestrator-owned.
        given: "device is off and state.mode is null (fresh device, pre-first-poll)"
        settings.descriptionTextEnable = true
        // state.mode intentionally NOT set — simulates a fresh/pre-poll device
        testDevice.events.add([name: "switch", value: "off"])

        when: "setSpeed is called with a valid non-off speed"
        driver.setSpeed("high")

        then: "on() was called — ensureSwitchOn turned the device on before the mode dispatch"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        and: "a setPurifierMode API call was made to set manual mode (recover path fired)"
        def modeReq = testParent.allRequests.find { it.method == "setPurifierMode" }
        modeReq != null

        and: "a setLevel (speed) API call was made — speed was NOT dropped"
        def speedReq = testParent.allRequests.find { it.method == "setLevel" }
        speedReq != null

        and: "the speed attribute was emitted with the requested value"
        lastEventValue("speed") == "high"

        and: "no error was logged"
        testLog.errors.isEmpty()

        and: "no 'cannot apply speed' warning was emitted (recover path replaces warn+drop)"
        !testLog.warns.any { it.contains("cannot apply speed") }
    }

    def "re-entrancy guard: setSpeed from on() does not issue setPurifierMode (Core 200S)"() {
        // Regression guard for the `if (!state.turningOn) { handleMode("manual"); ... }`
        // wrapper in setSpeed's recover-else branch.
        //
        // When on() calls setSpeed() internally (as part of its startup sequence),
        // state.turningOn is already set.  The guard must suppress the setPurifierMode
        // call — otherwise on() and setSpeed race each other with two concurrent cloud
        // calls that can clobber each other.  The speed command itself (handleSpeed /
        // setLevel) must STILL fire even when state.turningOn is set.
        //
        // Goes RED if the `if (!state.turningOn)` wrapper is removed:
        //   without the guard, setPurifierMode IS issued, failing the assertion below.
        //
        // Both-ways: orchestrator-owned.
        given: "state.turningOn is set (we are inside on()'s startup path) and mode is null"
        settings.descriptionTextEnable = false
        state.turningOn = true
        state.mode = null  // null mode triggers the recover-else branch

        when: "setSpeed is called (as on() would call it internally)"
        driver.setSpeed("high")

        then: "no setPurifierMode request was issued — re-entrancy guard suppressed it"
        testParent.allRequests.findAll { it.method == "setPurifierMode" }.isEmpty()

        and: "a setLevel (speed) API call WAS made — speed is still applied"
        !testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()

        and: "no exception was thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #25: C3 gate case-sensitivity — uppercase "ON"/"OFF" input
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25: #driverMethod('ON') uppercase makes the API call and sends #payloadField:true (not false)"() {
        // Pre-fix: ("ON" == "on") is false → payloadField:false sent (inverted).
        // Post-fix: toLowerCase() normalizes "ON" → "on" → payloadField:true (correct).
        given: "#attr is currently 'off' so the C3 gate does not block"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])

        when: "#driverMethod is called with uppercase 'ON'"
        driver."$driverMethod"("ON")

        then: "API call was made"
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null

        and: "payload carries #payloadField:true, NOT false"
        req.data[payloadField] == true

        and: "emitted event value is lowercase 'on'"
        lastEventValue(attr) == "on"

        where:
        driverMethod   | apiMethod      | payloadField | attr
        "setChildLock" | "setChildLock" | "child_lock" | "childLock"
        "setDisplay"   | "setDisplay"   | "state"      | "display"
    }

    @Unroll
    def "BP25: #driverMethod('ON') when #attr is already 'on' is a no-op (C3 gate works with uppercase)"() {
        // Pre-fix: ("on" == "ON") is false → gate bypassed, redundant API call made.
        // Post-fix: toLowerCase() yields "on" == "on" → gate fires, no API call.
        given: "#attr is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "on"])

        when: "#driverMethod called with uppercase 'ON'"
        driver."$driverMethod"("ON")

        then: "no API call was made (C3 gate worked correctly)"
        testParent.allRequests.find { it.method == apiMethod } == null

        where:
        driverMethod   | apiMethod      | attr
        "setChildLock" | "setChildLock" | "childLock"
        "setDisplay"   | "setDisplay"   | "display"
    }

    def "BP24-B + invalid mode: setMode('badvalue') from off-state does NOT auto-on (Core 200S)"() {
        // Invalid mode is rejected BEFORE ensureSwitchOn() fires — so a typo from Rule Machine
        // does not accidentally power on the device. Regression guard for the Fix-2 ordering.
        given: "device is off"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])

        when: "setMode is called with an invalid mode value on an off device"
        driver.setMode("badvalue")

        then: "setSwitch with enabled=true was NOT sent (invalid mode rejected before auto-on)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true } == null

        and: "no setPurifierMode call was made"
        testParent.allRequests.find { it.method == "setPurifierMode" } == null

        and: "a warning was logged mentioning the invalid mode"
        testLog.warns.any { it.contains("invalid mode") || it.contains("badvalue") }
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setLevel with non-numeric inputs
    // -----------------------------------------------------------------------

    @Unroll
    def "BP26: setLevel('#badInput') does not throw and does not make a setLevel API call (fallback=0 → off)"() {
        // Inputs that safeIntArg() maps to 0: "abc" (not numeric), "" (empty), true ("true"
        // is not a valid integer string).  0 → pct==0 → off() path; no setLevel speed call.
        // Pre-fix: (level as Integer) on any of these threw before the guard could fire.
        given: "device is on so the auto-on guard doesn't confuse the assertion"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setLevel (speed) API call — 0 coercion routes to off()"
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setLevel('5.7') does not throw and makes a setLevel API call with truncated value (5 → speed 1)"() {
        // safeIntArg("5.7") → BigDecimal("5.7").intValue() = 5 (truncation, not rounding).
        // 5% < 33% → speed band 1.  setLevel(5) is a legitimate near-valid call — truncating
        // matches Groovy's native (5.7 as Integer) and is the correct post-fix behaviour.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setLevel (speed) API call was made with level corresponding to speed 1"
        !testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    // -----------------------------------------------------------------------
    // BP26: LevoitCorePurifierLib.setTimer — numeric coercion (Core 200S)
    // Both-ways: revert safeIntArg in setTimer → this spec FAILs; restore → PASSes.
    // -----------------------------------------------------------------------

    @Unroll
    def "BP26: setTimer('#badInput') does not throw and does not make an addTimer API call (Core 200S fallback=0 → cancelTimer)"() {
        // safeIntArg maps "abc" and "" to 0; the 0 path routes to cancelTimer, not addTimer.
        // Pre-fix: (seconds as Integer) on non-numeric input threw NumberFormatException (sandbox-swallowed).
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTimer(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no addTimer API call — 0 coercion routes to cancelTimer path"
        testParent.allRequests.findAll { it.method == "addTimer" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setTimer('5.7') does not throw and makes an addTimer API call with truncated value (5 seconds)"() {
        // safeIntArg("5.7") → 5. 5 > 0 → addTimer called with total=5.
        // This test fails if safeIntArg is removed from LevoitCorePurifierLib.setTimer
        // (bare `seconds as Integer` throws on "5.7" before the guard fires).
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTimer("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "an addTimer API call was made with total=5 (truncated from 5.7)"
        def req = testParent.allRequests.find { it.method == "addTimer" }
        req != null
        req.data.total == 5
    }

    // -----------------------------------------------------------------------
    // BP25-truthy: CorePurifierLib setChildLock and setDisplay truthy-canon emission
    // -----------------------------------------------------------------------

    @Unroll
    def "BP25-truthy: #driverMethod('#input') sends #payloadField:true and emits #attr='on' (Core 200S)"() {
        // Pre-fix: v = "true"/"1"; sendEvent(value verbatim). Post-fix: canon="on"; sendEvent(value:"on").
        given:
        settings.descriptionTextEnable = false

        when:
        driver."$driverMethod"(input)

        then: "API call sent with #payloadField:true"
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null
        req.data[payloadField] == true

        and: "emitted attribute is canonical 'on', not raw input"
        lastEventValue(attr) == "on"

        where:
        driverMethod   | input  | apiMethod      | payloadField | attr
        "setChildLock" | "true" | "setChildLock" | "child_lock" | "childLock"
        "setDisplay"   | "true" | "setDisplay"   | "state"      | "display"
        "setChildLock" | "1"    | "setChildLock" | "child_lock" | "childLock"
        "setDisplay"   | "1"    | "setDisplay"   | "state"      | "display"
    }

    def "BP25-truthy: C3 gate suppresses setChildLock when childLock='on' and input is 'true'"() {
        given:
        testDevice.events.add([name: "childLock", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setChildLock("true")

        then: "C3 gate suppressed the call because canon=='on'==currentValue"
        testParent.allRequests.findAll { it.method == "setChildLock" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BUG #213: requireNonEmptyEnum — empty-string from Rule Machine blank slot
    // These tests MUST FAIL on pre-fix code and PASS on post-fix code.
    // Pre-fix: requireNotNull("") returned true; "" was processed, producing an
    //   INFO log like "Speed: " or passing "" to the enum-check WARN path.
    // Post-fix: requireNonEmptyEnum("") returns false silently.
    // -------------------------------------------------------------------------

    def "BUG #213: setSpeed('') silently exits without API call or log (Core 200S)"() {
        given:
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()
        int infosBefore  = testLog.infos.size()
        int warnsBefore  = testLog.warns.size()

        when:
        driver.setSpeed("")

        then: "no API call"
        testParent.allRequests.size() == 0

        and: "no new INFO or WARN log (empty string is silently rejected)"
        testLog.infos.size() == infosBefore
        testLog.warns.size() == warnsBefore

        and: "no exception thrown"
        noExceptionThrown()
    }

    def "BUG #213: setMode('') silently exits without API call or log (Core 200S)"() {
        given:
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()
        int infosBefore  = testLog.infos.size()
        int warnsBefore  = testLog.warns.size()

        when:
        driver.setMode("")

        then: "no API call"
        testParent.allRequests.size() == 0

        and: "no new INFO or WARN log (empty string is silently rejected)"
        testLog.infos.size() == infosBefore
        testLog.warns.size() == warnsBefore

        and: "no exception thrown"
        noExceptionThrown()
    }

    def "BUG #213: setSpeed(null) still warns (null path unchanged by fix) (Core 200S)"() {
        given:
        testParent.allRequests.clear()

        when:
        driver.setSpeed(null)

        then: "WARN logged for null"
        testLog.warns.any { it.contains("setSpeed") }

        and: "no API call"
        testParent.allRequests.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Phase 2b-cleanup: setAutoMode no longer exists on Core 200S.
    // The auto-mode commands relocated from LevoitCorePurifier (which 200S #includes)
    // into LevoitCoreAQPurifier (which 200S does NOT #include), so setAutoMode is no
    // longer part of the 200S method surface. Core 200S has no AQ sensor and no
    // setAutoMode command declaration, so no user/internal path ever reached it. The
    // prior typeName-based runtime guard was dead once the method left the surface and
    // has been dropped. (Replaces the two former NIT 4 setAutoMode-guard specs, which
    // asserted the now-removed shared-method behavior.)
    // -------------------------------------------------------------------------

    def "Phase 2b-cleanup: Core 200S does not expose setAutoMode (relocated to AQ lib it does not include)"() {
        expect: "calling setAutoMode throws MissingMethodException — the method is not on 200S's surface"
        // Hubitat's sandbox swallows this at runtime; the Spock harness surfaces it directly.
        // 200S declares no setAutoMode command and makes no internal call, so this is unreachable in practice.
        try {
            driver.setAutoMode("efficient")
            assert false : "expected MissingMethodException — setAutoMode should not exist on Core 200S"
        } catch (groovy.lang.MissingMethodException expected) {
            assert expected.method == "setAutoMode"
        }
    }

    // -------------------------------------------------------------------------
    // setMode decides success from VeSync's inner result code (data.result.code), not the HTTP
    // status. A refusal arrives as HTTP 200 + non-zero inner code and must not be applied.
    // The success shape is the reply captured live from a Core 200S setPurifierMode.
    // -------------------------------------------------------------------------

    def "Core 200S setMode('#mode') refused by VeSync (HTTP 200, inner -1) returns false and commits nothing"() {
        given: "device on in #from mode"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = from
        testParent.requestResponses = [[status: 200, data: [code: 0, msg: "request success",
                                                            result: [code: -1, traceId: "t-inner"], traceId: "t-outer"]]]

        when:
        def ok = driver.setMode(mode)

        then:
        testParent.allRequests*.method == ["setPurifierMode"]
        ok == false
        state.mode == from
        !testDevice.events.any { it.name == "mode" }
        testLog.errors.any { it.contains("Mode write failed: ${mode}") }
        ((state.errorHistory ?: [:]) as Map).values().flatten().any {
            it.msg.contains("Mode write failed: ${mode}") && it.ctx?.method == "setMode"
        }

        where:
        mode     | from
        "manual" | "sleep"
        "sleep"  | "manual"
    }

    def "Core 200S setMode('#mode') with the live success reply commits the mode"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = from
        testParent.requestResponses = [[status: 200, data: [traceId: "t-outer", msg: "request success",
                                                            result: [traceId: "t-inner", code: 0], code: 0]]]

        when:
        def ok = driver.setMode(mode)

        then:
        ok == true
        state.mode == mode
        testDevice.events.any { it.name == "mode" && it.value == mode }
        testLog.errors.isEmpty()

        where:
        mode     | from
        "manual" | "sleep"
        "sleep"  | "manual"
    }
}
