package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitSuperior6000S.groovy (Levoit Superior 6000S Humidifier).
 *
 * Covers:
 *   Bug Pattern #1  — 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  — double-wrap envelope peel (humidifier shape, two result layers)
 *   Bug Pattern #8  — dryingMode enum: 0=off/idle, 1=active, 2=paused (NOT boolean)
 *   Drying cycle     — startDrying / stopDrying payloads, blank-cycle fallback, refusals
 *   Humidity mode    — setMode("humidity") payload and from-off, status parse
 *   Bug Pattern #12 — pref-seed fires when descriptionTextEnable is null
 *   Happy path      — full applyStatus from LEH-S601S.yaml emits expected events
 *   State-change gating — lastWater null fires INFO; unchanged water does not
 */
class LevoitSuperior6000SSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitSuperior6000S.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "a double-wrapped humidifier status (device on, auto mode)"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        // Superior 6000S: parent passes resp.data.result which is double-wrapped
        def status = humidifierStatusEnvelope(deviceData)

        when:
        def result = driver.update(status, null)

        then:
        result == true
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #3: double-wrap envelope peel
    // -------------------------------------------------------------------------

    def "applyStatus peels double-wrap envelope to reach device fields (Bug Pattern #3)"() {
        given: "status in double-wrapped humidifier shape"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        // humidifierStatusEnvelope wraps as:
        //   { code:0, result: { code:0, result: {device fields}, traceId:... }, traceId:... }
        // The parent would pass resp.data.result to update(), so status = outer result:
        //   { code:0, result: { code:0, result: {device fields} } }
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "device fields were reached (humidity event proves it)"
        lastEventValue("humidity") == 45
        lastEventValue("switch") == "on"
    }

    def "applyStatus single-wrapped also works (guard against over-peel) (Bug Pattern #3)"() {
        given: "status in single-wrapped shape (as if someone calls from a purifier-like path)"
        def deviceData = [
            powerSwitch: 1,
            workMode: "manual",
            humidity: 55,
            targetHumidity: 60,
            mistLevel: 3,
            virtualLevel: 3,
            waterLacksState: 0,
            waterTankLifted: 0,
            autoStopSwitch: 0,
            autoStopState: 0,
            screenState: 1,
            screenSwitch: 1,
            filterLifePercent: 80,
            childLockSwitch: 0,
            temperature: 700,
            timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ]
        def status = v2StatusEnvelope(deviceData)  // single-wrap

        when:
        driver.applyStatus(status)

        then: "device fields reached even through single-wrap"
        lastEventValue("humidity") == 55
        noExceptionThrown()
    }

    def "applyStatus reports a non-zero SwitchLevel for mist level 1 (0 would read as OFF while misting)"() {
        // percentFromLevel(1) returned 0, so a device actively misting at its lowest level emitted
        // level=0 — which conventionally means OFF and contradicts switch=on. It now floors at 1%.
        given: "device on, misting at the lowest set level (virtualLevel 1)"
        def status = v2StatusEnvelope([powerSwitch: 1, workMode: "manual", humidity: 50, virtualLevel: 1, mistLevel: 1])

        when:
        driver.applyStatus(status)

        then: "level is a non-zero active percent, not 0"
        (lastEventValue("level") as Integer) >= 1
    }

    def "percentFromLevel/levelFromPercent still round-trip for every mist level 1-9"() {
        // The level-1 floor (max(1, ...)) must not break the level<->percent inverse. Every mist
        // level must map to a percent that maps back to the same level, and level 1 must be non-zero.
        expect:
        (1..9).each { lvl ->
            int pct = driver.percentFromLevel(lvl as Integer)
            assert pct > 0, "level ${lvl} produced percent 0 (would read as OFF)"
            assert driver.levelFromPercent(pct) == lvl, "round-trip broke: level ${lvl} -> ${pct}% -> ${driver.levelFromPercent(pct)}"
        }
    }

    def "applyStatus syncs state.lastSwitchSet so toggle honors an external power change"() {
        // Superior 6000S's toggle() (via LevoitHumidifier lib) prefers state.lastSwitchSet. The poll
        // must sync it, else an external off is shadowed by a stale "on" mirror and toggle inverts wrong.
        given: "stale lastSwitchSet 'on'; device now off externally"
        state.lastSwitchSet = "on"
        def status = v2StatusEnvelope([powerSwitch: 0, workMode: "manual", humidity: 50])

        when:
        driver.applyStatus(status)

        then: "switch reads off AND the toggle mirror is synced off"
        lastEventValue("switch") == "off"
        state.lastSwitchSet == "off"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #8: dryingMode enum 0/1/2 → idle-or-off/active/paused (NOT boolean)
    // -------------------------------------------------------------------------

    def "dryingMode=0 with autoDryingSwitch=1 reports 'idle' (Bug Pattern #8)"() {
        given: "device on auto mode, dryingState=0, autoDryingSwitch=1"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        // device_on_auto: dryingMode.dryingState=0, autoDryingSwitch=1
        assert (deviceData.dryingMode as Map).dryingState == 0
        assert (deviceData.dryingMode as Map).autoDryingSwitch == 1
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "dryingMode attribute is 'idle' (enabled but not active)"
        lastEventValue("dryingMode") == "idle"
    }

    def "dryingMode=0 with autoDryingSwitch=0 reports 'off' (Bug Pattern #8)"() {
        given: "device on manual mode, dryingState=0, autoDryingSwitch=0"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_manual as Map
        // device_on_manual: dryingMode.dryingState=0, autoDryingSwitch=0
        assert (deviceData.dryingMode as Map).dryingState == 0
        assert (deviceData.dryingMode as Map).autoDryingSwitch == 0
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "dryingMode is 'off' (disabled)"
        lastEventValue("dryingMode") == "off"
    }

    def "dryingMode=1 reports 'active' (Bug Pattern #8)"() {
        given: "drying cycle is actively running (dryingState=1)"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_drying_active as Map
        assert (deviceData.dryingMode as Map).dryingState == 1
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "dryingMode is 'active'"
        lastEventValue("dryingMode") == "active"
    }

    def "dryingMode=2 reports 'paused', not 'complete' (Bug Pattern #8; 2 is PAUSE)"() {
        given: "a drying cycle stopped before it finished (dryingState=2, remain frozen)"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_drying_paused as Map
        assert (deviceData.dryingMode as Map).dryingState == 2
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "dryingMode is 'paused' and the frozen remain is reported"
        lastEventValue("dryingMode") == "paused"
        lastEventValue("dryingTimeRemain") == 5400
    }

    def "dryingMode is NOT a boolean — value is a String enum (Bug Pattern #8)"() {
        given: "any fixture with dryingMode"
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "dryingMode attribute is a String, not a boolean"
        def val = lastEventValue("dryingMode")
        val instanceof String
        val in ["off", "idle", "active", "paused"]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires when descriptionTextEnable is null (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def status = humidifierStatusEnvelope(fixture.responses.device_on_auto as Map)

        when:
        driver.applyStatus(status)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite user-set false (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = false

        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def status = humidifierStatusEnvelope(fixture.responses.device_on_auto as Map)

        when:
        driver.applyStatus(status)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    // -------------------------------------------------------------------------
    // Happy path: full applyStatus from fixture
    // -------------------------------------------------------------------------

    def "applyStatus happy path from device_on_auto fixture emits expected events"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "mode is 'auto' (reverse-mapped from autoPro)"
        lastEventValue("mode") == "auto"

        and: "humidity is 45"
        lastEventValue("humidity") == 45

        and: "targetHumidity is 55"
        lastEventValue("targetHumidity") == 55

        and: "mistLevel is 3"
        lastEventValue("mistLevel") == 3

        and: "virtualLevel is 3"
        lastEventValue("virtualLevel") == 3

        and: "water is 'ok' (no lack, not lifted)"
        lastEventValue("water") == "ok"

        and: "displayOn is 'on' (screenState=1)"
        lastEventValue("displayOn") == "on"

        and: "childLock is 'off'"
        lastEventValue("childLock") == "off"

        and: "autoStopEnabled is 'on' (autoStopSwitch=1)"
        lastEventValue("autoStopEnabled") == "on"

        and: "temperature is populated"
        lastEventValue("temperature") != null

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "applyStatus off but API retains nonzero mistLevel -> clamps to 0 (Bug Pattern #6)"() {
        given: "device is OFF yet the cloud still reports the last-set mistLevel (5)"
        settings.descriptionTextEnable = false
        def deviceData = [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            mistLevel: 5, virtualLevel: 5, workMode: "manual",
            screenState: 1, screenSwitch: 1, childLockSwitch: 0,
            autoStopSwitch: 1, temperature: 683
        ]
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch off and mistLevel reports 0 (no stale 'Mist: 5' on an off device)"
        lastEventValue("switch") == "off"
        lastEventValue("mistLevel") == 0

        and: "the info tile shows 'Mist: off' (sourced from the setpoint, but clamped for display) — not 'Mist: L5'"
        def info = lastEventValue("info") as String
        info.contains("Mist: off")
        !info.contains("Mist: L5")

        and: "the virtualLevel/level SETPOINT attributes are intentionally retained (dimmer convention)"
        lastEventValue("virtualLevel") == 5
    }

    def "autoPro workMode is reverse-mapped to 'auto' in mode attribute"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_on_auto as Map
        assert deviceData.workMode == "autoPro"  // fixture confirms raw API value
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode attribute is 'auto', not 'autoPro'"
        lastEventValue("mode") == "auto"
        lastEventValue("mode") != "autoPro"
    }

    // -------------------------------------------------------------------------
    // State-change gating for water status
    // -------------------------------------------------------------------------

    def "water status INFO logged when lastWater is null (first poll) (state-change gating)"() {
        given: "no prior water state"
        settings.descriptionTextEnable = true
        assert state.lastWater == null

        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_water_empty as Map
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "water is 'empty' and INFO was logged"
        lastEventValue("water") == "empty"
        testLog.infos.any { it.contains("Water") || it.contains("water") || it.contains("empty") }
    }

    def "water status INFO NOT logged on second poll when value unchanged (state-change gating)"() {
        given: "lastWater already set to 'empty' (prior poll)"
        settings.descriptionTextEnable = true
        state.lastWater = "empty"

        def fixture = loadYamlFixture("LEH-S601S.yaml")
        def deviceData = fixture.responses.device_water_empty as Map
        def status = humidifierStatusEnvelope(deviceData)
        int infosBefore = testLog.infos.size()

        when:
        driver.applyStatus(status)

        then: "no new water-related INFO (same value, no state change)"
        // New infos that contain water-related keywords
        def newInfos = testLog.infos.drop(infosBefore)
        !newInfos.any { it.toLowerCase().contains("water") }
    }

    def "water='removed' when waterTankLifted=1 (takes priority over waterLacksState)"() {
        given:
        settings.descriptionTextEnable = false
        def deviceData = [
            powerSwitch: 1,
            workMode: "manual",
            humidity: 40,
            targetHumidity: 50,
            mistLevel: 0,
            virtualLevel: 3,
            waterLacksState: 1,   // also empty, but removed takes priority
            waterTankLifted: 1,
            autoStopSwitch: 0,
            autoStopState: 0,
            screenState: 1,
            screenSwitch: 1,
            filterLifePercent: 80,
            childLockSwitch: 0,
            temperature: 700,
            timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ]
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "water is 'removed' not 'empty'"
        lastEventValue("water") == "removed"
    }

    @Unroll
    def "setMode('#inputMode') sends workMode='#wireMode' to the API"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setMode(inputMode)

        then: "setHumidityMode was called with the expected wire value"
        def req = testParent.allRequests.find { it.method == "setHumidityMode" }
        req != null
        req.data.workMode == wireMode

        where:
        inputMode | wireMode
        "auto"     | "autoPro"   // reverse-mapped: 'auto' -> 'autoPro'
        "manual"   | "manual"    // passes through (not reverse-mapped)
        "humidity" | "humidity"  // its own work mode, sent verbatim
        "Humidity" | "humidity"  // case-tolerant like the other modes
    }

    // -------------------------------------------------------------------------
    // Theme C parity: state.lastSwitchSet consistency (matches Classic 300S / V100S pattern)
    // -------------------------------------------------------------------------

    def "on() seeds state.lastSwitchSet='on' (Theme C parity)"() {
        when: "on() is called"
        driver.on()

        then: "lastSwitchSet is 'on'"
        state.lastSwitchSet == "on"
    }

    def "off() seeds state.lastSwitchSet='off' (Theme C parity)"() {
        when: "off() is called"
        driver.off()

        then: "lastSwitchSet is 'off'"
        state.lastSwitchSet == "off"
    }

    def "toggle() uses state.lastSwitchSet to avoid device.currentValue race (Theme C parity)"() {
        given: "state.lastSwitchSet seeded to 'on'"
        state.lastSwitchSet = "on"

        when:
        driver.toggle()

        then: "setSwitch with powerSwitch=0 was sent (off was called)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0
    }

    def "toggle() falls back to device.currentValue('switch') when state not seeded (Theme C parity)"() {
        given: "state.lastSwitchSet not set; device.currentValue('switch') returns 'off'"
        assert state.lastSwitchSet == null
        testDevice.events.add([name: "switch", value: "off"])

        when: "toggle() falls back to currentValue"
        driver.toggle()

        then: "on was called (switch was off, so toggle goes to on)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 1
    }

    // ---- BP18: null-arg guard ----

    def "setMode(null) does not throw and emits a WARN log (BP18)"() {
        when:
        driver.setMode(null)
        then:
        noExceptionThrown()
        testLog.warns.any { it.contains("setMode") && it.contains("null") }
        testParent.allRequests.isEmpty()
    }

    // -------------------------------------------------------------------------
    // SwitchLevel 2-arg overload
    // -------------------------------------------------------------------------

    def "setLevel(50) 1-arg sends setVirtualLevel API call"() {
        // Baseline: confirm 1-arg setLevel routes to the mist-level API.
        given: "default state"
        settings.descriptionTextEnable = false

        when: "setLevel(50) is called -- maps to mist level ~5 out of 9"
        driver.setLevel(50)

        then: "setVirtualLevel API request was sent"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" }
        req != null
        req.data.containsKey("virtualLevel")
    }

    def "setLevel(50, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given: "default state"
        settings.descriptionTextEnable = false

        when: "setLevel is called with two args (level=50, duration=30)"
        driver.setLevel(50, 30)

        then: "same API call as setLevel(50) — setVirtualLevel request sent"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" }
        req != null
        req.data.containsKey("virtualLevel")
    }

    // -------------------------------------------------------------------------
    // BP24-B regression guard: setMistLevel from off-state triggers auto-on
    // Upgrades previous BP24-C partial guard to full ensureSwitchOn() pattern.
    // Superior 6000S V2-family payload: {powerSwitch:1, switchIdx:0}
    // This test MUST FAIL on pre-fix code and PASS on post-fix code.
    // -------------------------------------------------------------------------

    def "setMistLevel from off-state triggers on() via ensureSwitchOn() (BP24-B)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            mistLevel: 0, virtualLevel: 3,
            workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0,
            autoStopSwitch: 0, autoStopState: 0,
            screenState: 0, screenSwitch: 0,
            filterLifePercent: 80, childLockSwitch: 0,
            temperature: 700, timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ]
        driver.applyStatus(humidifierStatusEnvelope(offData))
        testParent.allRequests.clear()

        when: "setMistLevel called while device is off"
        driver.setMistLevel(5)

        then: "setSwitch(powerSwitch:1) was sent — V2-family payload (auto-on via ensureSwitchOn)"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null
        onReq.data.switchIdx == 0
    }

    // -------------------------------------------------------------------------
    // BP24 SHOULD-ON regression guard: setMode from off-state triggers auto-on (v2.9).
    // NON-VACUITY: deleting the ensureSwitchOn() line in setMode makes the on()
    // assertion go RED (no setSwitch powerSwitch=1 fires).
    // -------------------------------------------------------------------------

    def "setMode('auto') from off-state triggers on() via ensureSwitchOn() (BP24 SHOULD-ON)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            mistLevel: 0, virtualLevel: 3, workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0,
            autoStopSwitch: 0, autoStopState: 0,
            screenState: 0, screenSwitch: 0,
            filterLifePercent: 80, childLockSwitch: 0,
            temperature: 700, timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ]
        driver.applyStatus(humidifierStatusEnvelope(offData))
        testParent.allRequests.clear()

        when: "setMode('auto') called while device is off"
        driver.setMode("auto")

        then: "setSwitch(powerSwitch:1) was sent (auto-on via ensureSwitchOn)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the mode command was sent with workMode='autoPro' (Superior 6000S auto wire value)"
        def modeReq = testParent.allRequests.find { it.method == "setHumidityMode" }
        modeReq != null
        modeReq.data.workMode == "autoPro"
    }

    def "setMode('Auto') invalid case still works after lowercase-normalize; invalid mode does NOT auto-on (BP24 validate-before-on)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            mistLevel: 0, virtualLevel: 3, workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0, autoStopSwitch: 0, autoStopState: 0,
            screenState: 0, screenSwitch: 0, filterLifePercent: 80, childLockSwitch: 0,
            temperature: 700, timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ]
        driver.applyStatus(humidifierStatusEnvelope(offData))
        testParent.allRequests.clear()

        when: "an invalid mode is sent on an off device"
        driver.setMode("bogus")

        then: "validation rejected it BEFORE ensureSwitchOn — no on() fired"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no mode command was sent"
        testParent.allRequests.find { it.method == "setHumidityMode" } == null
    }

    // -------------------------------------------------------------------------
    // CONCERN 4 regression guard: setLevel(0) → off() (SwitchLevel capability convention)
    // Without the fix: pct=0 → levelFromPercent(0) → 1 → setMistLevel(1) → ensureSwitchOn()
    // turns device ON. With the fix: setLevel(0) calls off() and returns.
    // This test MUST FAIL on pre-fix code and PASS on post-fix code.
    // -------------------------------------------------------------------------

    @Unroll
    def "setLevel(0) calls off() and does NOT call setVirtualLevel when device is #switchState (SwitchLevel convention)"() {
        given: "device is #switchState"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: switchState])
        testParent.allRequests.clear()

        when: "setLevel(0) is called"
        driver.setLevel(0)

        then: "setSwitch(powerSwitch:0) was sent (off called)"
        def offReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 }
        offReq != null

        and: "setVirtualLevel was NOT sent (no mist-level command issued)"
        testParent.allRequests.every { it.method != "setVirtualLevel" }

        where:
        switchState << ["on", "off"]
    }

    // -------------------------------------------------------------------------
    // BP28 regression guard: non-numeric level/mist value must NOT turn device off.
    // Non-vacuity: (a) FAILS on pre-fix code (safeIntArg("garbage",0)->0->off());
    // PASSES on post-fix (parseLevelOrNull("garbage")->null->ignore). (b) guards the
    // explicit-0 contract so the fix can't over-correct and break setMistLevel(0).
    // -------------------------------------------------------------------------

    def "setMistLevel('garbage') is ignored — no off(), no cloud command (BP28)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when: "setMistLevel called with a non-numeric typo"
        driver.setMistLevel("garbage")

        then: "no off() (setSwitch powerSwitch:0) was sent"
        testParent.allRequests.every { !(it.method == "setSwitch" && it.data.powerSwitch == 0) }

        and: "no setVirtualLevel mist command was sent"
        testParent.allRequests.every { it.method != "setVirtualLevel" }
    }

    def "setMistLevel(0) still calls off() (BP28 explicit-0 contract preserved)"() {
        given: "device is on, not sleeping"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "mode", value: "manual"])
        testParent.allRequests.clear()

        when: "setMistLevel(0) is called"
        driver.setMistLevel(0)

        then: "off() (setSwitch powerSwitch:0) was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 } != null

        and: "no setVirtualLevel mist command was sent"
        testParent.allRequests.every { it.method != "setVirtualLevel" }
    }

    // -------------------------------------------------------------------------
    // CONCERN 3 regression guard: setAutoStop C3 state-change gate
    // setAutoStop("on") when autoStopEnabled is already "on" → no API call (no-op).
    // -------------------------------------------------------------------------

    def "setAutoStop('on') when already 'on' is a no-op (CONCERN 3 C3 gate)"() {
        given: "autoStopEnabled is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "autoStopEnabled", value: "on"])
        testParent.allRequests.clear()

        when: "setAutoStop('on') called — same value as current"
        driver.setAutoStop("on")

        then: "no API request was sent"
        testParent.allRequests.isEmpty()
    }

    def "setAutoStop('off') when 'on' sends API call (CONCERN 3 C3 gate — state change passes through)"() {
        given: "autoStopEnabled is currently 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "autoStopEnabled", value: "on"])
        testParent.allRequests.clear()

        when: "setAutoStop('off') called — value differs"
        driver.setAutoStop("off")

        then: "setAutoStopSwitch API call was sent with autoStopSwitch=0"
        def req = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        req != null
        req.data.autoStopSwitch == 0
    }

    // -------------------------------------------------------------------------
    // Regression guards — setTargetHumidity null/0/valid input handling
    // -------------------------------------------------------------------------

    def "setTargetHumidity(null) is rejected with logWarn and no API call (BP18 Fix 5)"() {
        // Pre-fix: (null as Integer) ?: 50 silently set humidity to 50; no warning.
        // Post-fix: requireNotNull rejects null before coercion.
        when:
        driver.setTargetHumidity(null)

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "setTargetHumidity" }.isEmpty()
        testLog.warns.any { it.contains("setTargetHumidity") || it.contains("null") }
    }

    def "setTargetHumidity(0) is rejected with logWarn and no API call (Fix 5 — 0% is not valid)"() {
        // 0% is not a meaningful humidifier target. Pre-fix: clamped to 30 silently.
        // Post-fix: p <= 0 → logWarn + return before the API call.
        when:
        driver.setTargetHumidity(0)

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "setTargetHumidity" }.isEmpty()
        testLog.warns.any { it.contains("0") }
    }

    def "setTargetHumidity(50) sends setTargetHumidity {targetHumidity:50} (Fix 5 happy path)"() {
        when:
        driver.setTargetHumidity(50)

        then:
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.targetHumidity == 50
        lastEventValue("targetHumidity") == 50
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setMistLevel with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setMistLevel('#badInput') does not throw and does not make a setVirtualLevel API call (Superior 6000S)"() {
        // safeIntArg() maps non-numeric inputs to 0; 0 triggers the lvl<=0 guard → off() path.
        // Superior 6000S uses setVirtualLevel with {levelIdx, virtualLevel, levelType:'mist'}.
        given: "device is on so the auto-on guard doesn't confuse the assertion"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setVirtualLevel (mist) API call"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setMistLevel('5.7') does not throw and makes a setVirtualLevel API call with truncated value (5) (Superior 6000S)"() {
        // safeIntArg("5.7") → 5 (truncation). Math.max(1, Math.min(9, 5)) = 5 → cloud call made.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setVirtualLevel API call was made with virtualLevel=5 (truncated from 5.7)"
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" }
        req != null
        req.data.virtualLevel == 5
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setTargetHumidity with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setTargetHumidity('#badInput') does not throw and does not make a setTargetHumidity API call (fallback=0 → rejected)"() {
        // Inputs that safeIntArg() maps to 0: "abc", "" (empty), true ("true" is not numeric).
        // 0 → p<=0 guard fires → logWarn + return; no cloud call.
        // Pre-fix: (percent as Integer) on any of these threw before the guard could fire.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTargetHumidity(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setTargetHumidity API call — 0 coercion rejected by minimum-humidity guard"
        testParent.allRequests.findAll { it.method == "setTargetHumidity" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setTargetHumidity('5.7') does not throw and makes a setTargetHumidity API call with clamped value (30)"() {
        // safeIntArg("5.7") → BigDecimal("5.7").intValue() = 5.  5 > 0 so the rejection guard
        // is skipped; Math.max(30, Math.min(80, 5)) = 30 (clamped to minimum).  A valid cloud
        // call is made with targetHumidity: 30.  Truncation is the correct post-fix behaviour.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTargetHumidity("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setTargetHumidity API call was made with targetHumidity=30 (5 clamped to minimum)"
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.targetHumidity == 30
    }

    // -------------------------------------------------------------------------
    // BP26: safeIntArg regression — setLevel non-numeric RM inputs must not throw
    // -------------------------------------------------------------------------

    @Unroll
    def "BP26: setLevel('#badInput') does not throw and routes to off() on Superior 6000S (fallback=0)"() {
        // safeIntArg coerces "abc"/""/true to 0; pct==0 routes to off(), no setVirtualLevel call.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setVirtualLevel API call — 0 routes to off()"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setLevel('5.7') does not throw and makes a setVirtualLevel API call (Superior 6000S)"() {
        // safeIntArg("5.7") → 5; levelFromPercent(5) → mist level 1 (5% of 0-100 maps to level 1 of 1-9).
        // setLevel delegates to setMistLevel after percent→level mapping.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setVirtualLevel API call was made (mist level set)"
        !testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP25-truthy: setChildLock truthy-variant canonical emission
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25-truthy: setChildLock('#truthyInput') sends childLockSwitch:1 and emits 'on'"() {
        // Pre-fix: val = raw input; sendEvent(value: raw). Post-fix: canon="on"; sendEvent(value:"on").
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setChildLock(truthyInput)

        then: "API call sent with childLockSwitch:1"
        def req = testParent.allRequests.find { it.method == "setChildLock" }
        req != null
        req.data.childLockSwitch == 1

        and: "emitted attribute is canonical 'on', not raw '${truthyInput}'"
        lastEventValue("childLock") == "on"

        where:
        truthyInput << ["true", "ON", "1"]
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
    // BP25-truthy: doSet* shared-helper path (setDisplay / setAutoStop delegators)
    // These methods delegate to LevoitHumidifierLib doSetDisplayScreenSwitch /
    // doSetAutoStopSwitch.  The truthy-canon ternary in the shared helpers must
    // emit "on" (not "true") and send the correct integer payload.
    // These specs MUST FAIL if value: canon is reverted to value: val in
    // LevoitHumidifierLib doSetDisplayScreenSwitch or doSetAutoStopSwitch.
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25-truthy: setDisplay('#truthyInput') sends screenSwitch:1 and emits 'on' (doSet* path)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setDisplay(truthyInput)

        then: "API call sent with screenSwitch:1"
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.screenSwitch == 1

        and: "emitted attribute is canonical 'on', not raw '${truthyInput}'"
        lastEventValue("displayOn") == "on"

        where:
        truthyInput << ["true", "1"]
    }

    @Unroll
    def "BP25-truthy: setAutoStop('#truthyInput') sends autoStopSwitch:1 and emits 'on' (doSet* path)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setAutoStop(truthyInput)

        then: "API call sent with autoStopSwitch:1"
        def req = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        req != null
        req.data.autoStopSwitch == 1

        and: "emitted attribute is canonical 'on', not raw '${truthyInput}'"
        lastEventValue("autoStopEnabled") == "on"

        where:
        truthyInput << ["true", "1"]
    }

    // -------------------------------------------------------------------------
    // BUG #212: sleep-mode guard — setDisplay and setMistLevel must skip during sleep
    // These tests MUST FAIL on pre-fix code and PASS on post-fix code.
    // -------------------------------------------------------------------------

    def "BUG #212: setDisplay skips cloud call when device is in sleep mode (Sup6000S firmware constraint)"() {
        // Pre-fix: setDisplay("on") delegated to doSetDisplayScreenSwitch without a sleep-mode check.
        // The cloud accepted the call but returned inner code -1, logging an ERROR.
        // Post-fix: setDisplay checks device.currentValue("mode") == "sleep" and returns early with INFO.
        given: "device mode is sleep"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "mode", value: "sleep"])
        testParent.allRequests.clear()

        when:
        def ok = driver.setDisplay("on")

        then: "no API call was made"
        testParent.allRequests.findAll { it.method == "setDisplay" }.isEmpty()

        and: "it reports that the display was not changed (false), not a success"
        ok == false

        and: "an INFO log was emitted (not an ERROR)"
        testLog.infos.any { it.toLowerCase().contains("sleep") }
        testLog.errors.isEmpty()
    }

    def "BUG #212: setDisplay proceeds normally when device is in manual mode (no false-positive)"() {
        // Guard must NOT fire for non-sleep modes.
        given: "device mode is manual"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mode", value: "manual"])
        testParent.allRequests.clear()

        when:
        driver.setDisplay("on")

        then: "API call was sent"
        !testParent.allRequests.findAll { it.method == "setDisplay" }.isEmpty()
    }

    // WI-2 (supersedes the old BUG #212 setMistLevel-skips-in-sleep behavior): a positive mist
    // command during sleep must no longer dead-end. Sup6000S firmware rejects setVirtualLevel in
    // sleep (inner -1), so the driver RESOLVES the blocker — exits sleep (manual) then writes the
    // level — rather than silently skipping. BP24 SHOULD-ON.
    // NON-VACUITY: reverting to the bare sleep-skip `return` fires neither setHumidityMode nor
    // setVirtualLevel, so both assertions go RED.
    def "WI-2: setMistLevel in sleep mode exits sleep (manual) then writes the mist level (BP24 SHOULD-ON)"() {
        given: "device is on and in sleep mode"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "mode", value: "sleep"])
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setMistLevel(5)

        then: "sleep is exited via a manual mode write FIRST"
        testParent.allRequests.any { it.method == "setHumidityMode" && it.data.workMode == "manual" }

        and: "the mist level is then written"
        testParent.allRequests.any { it.method == "setVirtualLevel" && it.data.virtualLevel == 5 }

        and: "no ERROR — the firmware-reject dead-end is resolved, not logged"
        testLog.errors.isEmpty()
    }

    def "BUG #212: setMistLevel proceeds normally when device is in auto mode (no false-positive)"() {
        given: "device mode is auto"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mode", value: "auto"])
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setMistLevel(5)

        then: "setVirtualLevel API call was sent"
        !testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // setMistLevel(0) power-off ordering vs sleep-mode guard.
    // Release-notes contract: setMistLevel(0) turns the device off for ALL humidifiers.
    // The lvl<=0 -> off() branch MUST evaluate BEFORE the sleep-mode short-circuit, so a
    // setMistLevel(0) issued while in sleep mode powers the device off instead of skipping.
    // Regression guard: this test FAILS if the sleep guard is moved back ahead of the
    // power-off branch (the off()/setSwitch power=0 call would never fire).
    // -------------------------------------------------------------------------

    def "setMistLevel(0) while in sleep mode powers the device off (off branch precedes sleep guard)"() {
        given: "device is in sleep mode and on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mode", value: "sleep"])
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setMistLevel(0)

        then: "a setSwitch power-off (powerSwitch=0) API call was made"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0

        and: "no setVirtualLevel mist-write call was made"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // WI-2 primary guard: setLevel from OFF + a retained "sleep" mode must exit sleep, power the
    // device on, and write the level — with the level event firing only after the write succeeds.
    // NON-VACUITY: reverting setMistLevel to the sleep-skip `return` fires no setHumidityMode /
    // setVirtualLevel and no level event, so the assertions go RED.
    // -------------------------------------------------------------------------

    def "WI-2: setLevel(50) from OFF + sleep-retained exits sleep, powers on, writes the level (BP24 SHOULD-ON)"() {
        given: "device is OFF but its mode is retained as 'sleep'"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])
        testDevice.events.add([name: "mode", value: "sleep"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.setLevel(50)

        then: "sleep is exited via a manual mode write"
        testParent.allRequests.any { it.method == "setHumidityMode" && it.data.workMode == "manual" }

        and: "the device is powered on (V2 setSwitch powerSwitch=1)"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.powerSwitch == 1 }

        and: "the mist level is written"
        testParent.allRequests.any { it.method == "setVirtualLevel" }

        and: "a level event fired (only after the successful write)"
        lastEventValue("level") != null
    }

    // -------------------------------------------------------------------------
    // WI-2 BP29 guard: a FAILED sleep-exit must NOT optimistically write the mist level nor emit a
    // level the device never took. The first cloud write (setHumidityMode manual) fails; setMistLevel
    // must stop before setVirtualLevel and emit no level.
    // NON-VACUITY: removing the `if (!setMode("manual")) return` gate lets setVirtualLevel fire and a
    // level event emit into a still-sleeping device -> both assertions go RED.
    // -------------------------------------------------------------------------

    def "WI-2: setLevel in sleep where the mode-exit FAILS writes no mist and emits no level (BP29)"() {
        given: "device on + in sleep mode; the mode-exit write will fail (inner -1)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mode", value: "sleep"])
        testDevice.events.add([name: "switch", value: "on"])
        // The first bypass call (setHumidityMode manual) fails; no later call should occur.
        testParent.requestResponses = [support.TestParent.innerErrorResponse()]
        testParent.allRequests.clear()

        when: "setLevel(60) maps to a positive mist level and attempts the sleep-exit first"
        driver.setLevel(60)

        then: "the mode-exit was attempted"
        testParent.allRequests.any { it.method == "setHumidityMode" }

        and: "no mist write followed — the still-sleeping device is not written"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()

        and: "no level event fired — nothing emitted for a write the device never took"
        lastEventValue("level") == null
    }

    // -------------------------------------------------------------------------
    // BUG #213: requireNonEmptyEnum — empty-string inputs silently rejected
    // These tests MUST FAIL on pre-fix code (setMode("") produced an INFO leak)
    // and PASS on post-fix code (silent early return, no API call, no log).
    // -------------------------------------------------------------------------

    @Unroll
    def "BUG #213: #setterMethod('') silently exits without API call (empty-string RM blank slot)"() {
        // Pre-fix: requireNotNull("") returned true; "" became the value; a logInfo leak was emitted.
        // Post-fix: requireNonEmptyEnum("") returns false silently; no processing occurs.
        given:
        settings.descriptionTextEnable = true
        testParent.allRequests.clear()
        int infosBefore = testLog.infos.size()

        when:
        driver."$setterMethod"("")

        then: "no API call"
        testParent.allRequests.findAll { it.method == apiMethod }.isEmpty()

        and: "no new INFO log emitted (empty-string path is silent)"
        testLog.infos.size() == infosBefore

        and: "no exception thrown"
        noExceptionThrown()

        where:
        setterMethod    | apiMethod
        "setMode"       | "setHumidityMode"
        "setChildLock"  | "setChildLock"
        "setDryingMode" | "setDryingMode"
    }

    def "BUG #213: setMode(null) still emits WARN (null path unchanged by fix)"() {
        // Null path must still warn — requireNonEmptyEnum delegates null handling to original requireNotNull WARN.
        given:
        testParent.allRequests.clear()

        when:
        driver.setMode(null)

        then: "WARN logged for null"
        testLog.warns.any { it.contains("setMode") && it.contains("null") }

        and: "no API call"
        testParent.allRequests.isEmpty()
    }

    // -------------------------------------------------------------------------
    // NIT 3: null-guard fires BEFORE sleep-mode check in setDisplay
    // Ordering guard: null input must be rejected (WARN) even when device is sleeping.
    // Pre-fix ordering: sleep check first → null passed to doSetDisplayScreenSwitch silently.
    // Post-fix ordering: requireNonEmptyEnum first → null produces WARN before sleep check runs.
    // -------------------------------------------------------------------------

    def "NIT 3: setDisplay(null) while in sleep mode logs WARN — null-guard fires before sleep check"() {
        // Pre-fix ordering: sleep-mode guard ran first; null + sleep-mode returned true silently.
        // Post-fix ordering: requireNonEmptyEnum runs first, logs WARN, returns false.
        given: "device mode is sleep"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "mode", value: "sleep"])
        testParent.allRequests.clear()

        when:
        driver.setDisplay(null)

        then: "no API call was made"
        testParent.allRequests.findAll { it.method == "setDisplay" }.isEmpty()

        and: "a WARN was logged (not silent return)"
        testLog.warns.any { it.toLowerCase().contains("setdisplay") }

        and: "no exception thrown"
        noExceptionThrown()
    }

    def "NIT 3: setDisplay('') while in sleep mode silently exits — empty-string rejected before sleep check"() {
        // Empty string is rejected by requireNonEmptyEnum before the sleep-mode check even runs.
        given: "device mode is sleep"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "mode", value: "sleep"])
        testParent.allRequests.clear()
        int infosBefore = testLog.infos.size()

        when:
        driver.setDisplay("")

        then: "no API call"
        testParent.allRequests.findAll { it.method == "setDisplay" }.isEmpty()

        and: "no INFO log about sleep mode (sleep check never reached)"
        testLog.infos.size() == infosBefore

        and: "no exception thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Humidity work mode
    // -------------------------------------------------------------------------

    private Map offStatus(Map overrides = [:]) {
        [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            mistLevel: 0, virtualLevel: 3, workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0, autoStopSwitch: 0, autoStopState: 0,
            screenState: 0, screenSwitch: 0, filterLifePercent: 80, childLockSwitch: 0,
            temperature: 700, timerRemain: 0,
            dryingMode: [dryingState: 0, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 0],
            waterPump: [cleanStatus: 0, remainTime: 0, totalTime: 3600]
        ] + overrides
    }

    def "setMode('humidity') from off-state powers on, then sends workMode 'humidity' and reports it (BP24 SHOULD-ON)"() {
        given: "device is off"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        driver.applyStatus(humidifierStatusEnvelope(offStatus()))
        testParent.allRequests.clear()

        when:
        def ok = driver.setMode("humidity")

        then: "auto-on fired first, then the mode write"
        ok == true
        def onIdx = testParent.allRequests.findIndexOf { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        def modeIdx = testParent.allRequests.findIndexOf { it.method == "setHumidityMode" }
        onIdx >= 0
        modeIdx > onIdx
        testParent.allRequests[modeIdx].data == [workMode: "humidity"]

        and: "the mode attribute reads humidity"
        lastEventValue("mode") == "humidity"
    }

    def "status workMode 'humidity' is reported as mode 'humidity'"() {
        when:
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1, workMode: "humidity"])))

        then:
        lastEventValue("mode") == "humidity"
        state.mode == "humidity"
    }

    // -------------------------------------------------------------------------
    // Drying cycle: startDrying / stopDrying (live-verified payloads, 2026-12-13)
    // -------------------------------------------------------------------------

    private List<Map> dryingWrites() {
        testParent.allRequests.findAll { it.method == "setDryingMode" }
    }

    @Unroll
    def "startDrying('#cycle') sends setDryingMode {dryingLevel: #level} and does not call on() first"() {
        given: "device is off"
        settings.descriptionTextEnable = true
        driver.applyStatus(humidifierStatusEnvelope(offStatus()))
        testParent.allRequests.clear()

        when:
        def ok = driver.startDrying(cycle)

        then: "exactly one drying write with only dryingLevel"
        ok == true
        dryingWrites().size() == 1
        dryingWrites()[0].data == [dryingLevel: level]

        and: "the driver did not power the unit on itself (the unit does that to dry)"
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()

        and: "the request is logged"
        testLog.infos.any { it.contains("Wick drying start requested") }

        where:
        cycle          | level
        "2 hours"      | 1
        "30 minutes"   | 2
        " 2 HOURS "    | 1   // tolerant parsing: trim + case
        "30  Minutes"  | 2   // tolerant parsing: inner whitespace
    }

    @Unroll
    def "startDrying(#blank) reuses the unit's last reported cycle length (#storedLevel -> #sent)"() {
        given: "a status reported dryingLevel #storedLevel"
        settings.descriptionTextEnable = false
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: storedLevel, dryingRemain: 0]])))
        assert state.dryingLevel == storedLevel
        testParent.allRequests.clear()

        when:
        driver.startDrying(blank)

        then:
        dryingWrites().size() == 1
        dryingWrites()[0].data == [dryingLevel: sent]

        where:
        blank | storedLevel | sent
        null  | 2           | 2
        ""    | 2           | 2
        "  "  | 1           | 1
        null  | 3           | 2   // the unit runs 3 as 2; 3 is not offered
    }

    def "a reported dryingLevel outside 1-3 is not stored; blank then falls back to 1 (unknown or 0)"() {
        given: "a status reports dryingLevel 0"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: 0, dryingRemain: 0]])))
        assert state.dryingLevel == null
        testParent.allRequests.clear()

        when:
        driver.startDrying(null)

        then:
        dryingWrites()[0].data == [dryingLevel: 1]
    }

    def "a reported dryingLevel outside 1-3 does not overwrite the last real one"() {
        given: "level 2 was reported, then a reply with level 0"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: 2, dryingRemain: 0]])))
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: 0, dryingRemain: 0]])))

        expect:
        state.dryingLevel == 2
    }

    def "startDrying('30 minutes') then a blank startDrying before any poll reuses 30 minutes"() {
        given: "the last status reported level 1"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 0]])))
        testParent.allRequests.clear()

        when:
        driver.startDrying("30 minutes")
        driver.startDrying("")

        then:
        dryingWrites()*.data == [[dryingLevel: 2], [dryingLevel: 2]]
    }

    def "a refused startDrying does not change the remembered cycle length"() {
        given:
        driver.applyStatus(humidifierStatusEnvelope(offStatus([dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 0]])))
        testParent.requestResponses = [TestParent.innerErrorResponse()]

        when:
        driver.startDrying("30 minutes")

        then:
        state.dryingLevel == 1
    }

    def "startDrying() with no argument and no status yet falls back to dryingLevel 1"() {
        given: "no status has been received"
        assert state.dryingLevel == null

        when:
        driver.startDrying()

        then:
        dryingWrites().size() == 1
        dryingWrites()[0].data == [dryingLevel: 1]
    }

    @Unroll
    def "startDrying('#bad') is rejected without sending anything"() {
        when:
        def ok = driver.startDrying(bad)

        then:
        noExceptionThrown()
        ok == false
        testParent.allRequests.isEmpty()
        testLog.errors.any { it.contains("Invalid drying cycle") }

        where:
        bad << ["1 hour", "3", "on", "2hours"]
    }

    def "stopDrying() sends setDryingMode {dryingLevel: 0, exitDryState: 1} and never calls on()"() {
        given: "a drying cycle is running"
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        testParent.allRequests.clear()

        when:
        def ok = driver.stopDrying()

        then:
        ok == true
        dryingWrites().size() == 1
        dryingWrites()[0].data == [dryingLevel: 0, exitDryState: 1]
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
        testLog.infos.any { it.contains("Wick drying stop requested") }
    }

    @Unroll
    def "#command refused by VeSync (inner code -1) reports a failure and claims no success (BP29)"() {
        given: "a drying cycle is running (so stopDrying sends) and the cloud refuses the write at the device level"
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        testParent.allRequests.clear()
        // stopDrying reads the status first; a reply with no device data leaves the decision to the
        // last poll (running), so the refusal reaches the stop write itself.
        testParent.requestResponses = (command == "stopDrying") ?
            [TestParent.successResponse([:]), TestParent.innerErrorResponse()] : [TestParent.innerErrorResponse()]

        when:
        def ok = command == "startDrying" ? driver.startDrying("2 hours") : driver.stopDrying()

        then: "the write was attempted"
        dryingWrites().size() == 1

        and: "it returned false, logged an error and recorded it"
        ok == false
        testLog.errors.any { it.contains(errorTag) }
        ((state.errorHistory ?: [:]) as Map).values().flatten().any { (it as Map).msg?.toString()?.contains(errorTag) }

        and: "no success line was logged"
        !testLog.infos.any { it.contains("requested") }

        where:
        command       | errorTag
        "startDrying" | "Start drying write failed"
        "stopDrying"  | "Stop drying write failed"
    }

    // -------------------------------------------------------------------------
    // Drying status transitions and their INFO logs
    // -------------------------------------------------------------------------

    private void applyDrying(int dState, int auto = 1, int remain = 0) {
        driver.applyStatus(humidifierStatusEnvelope(offStatus([
            powerSwitch: dState == 1 ? 1 : 0,
            dryingMode: [dryingState: dState, autoDryingSwitch: auto, dryingLevel: 1, dryingRemain: remain]])))
    }

    def "drying 0 -> 1 -> 0 logs started then complete"() {
        given:
        settings.descriptionTextEnable = true
        applyDrying(0)

        when: "a cycle starts"
        applyDrying(1, 1, 7200)

        then:
        lastEventValue("dryingMode") == "active"
        testLog.infos.count { it.contains("Wick drying cycle started") } == 1

        when: "it runs out"
        applyDrying(0, 1)

        then:
        lastEventValue("dryingMode") == "idle"
        testLog.infos.count { it.contains("Wick drying cycle complete") } == 1
    }

    def "drying 1 -> 2 logs paused and NOT complete; 2 -> 0 does not log complete"() {
        given:
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)

        when: "the cycle is stopped"
        applyDrying(2, 1, 5400)

        then:
        lastEventValue("dryingMode") == "paused"
        testLog.infos.count { it.contains("Wick drying paused") } == 1
        !testLog.infos.any { it.contains("Wick drying cycle complete") }

        when: "the paused cycle later clears"
        applyDrying(0, 0)

        then: "off, and still no complete line (it never ran out)"
        lastEventValue("dryingMode") == "off"
        !testLog.infos.any { it.contains("Wick drying cycle complete") }
    }

    def "an unchanged drying state logs nothing on the next poll"() {
        given:
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        int before = testLog.infos.count { it.contains("Wick drying") }

        when:
        applyDrying(1, 1, 7000)

        then:
        testLog.infos.count { it.contains("Wick drying") } == before
    }

    def "switch reports on while drying (VeSync reports powerSwitch 1)"() {
        when:
        driver.applyStatus(humidifierStatusEnvelope(loadYamlFixture("LEH-S601S.yaml").responses.device_drying_active as Map))

        then:
        lastEventValue("switch") == "on"
        lastEventValue("dryingMode") == "active"
    }

    @Unroll
    def "first poll sets dryingMode without logging started or paused (#dState)"() {
        given: "no previous drying state"
        settings.descriptionTextEnable = true
        assert state.lastDryingMode == null

        when:
        applyDrying(dState, 1, 3000)

        then:
        lastEventValue("dryingMode") == expected
        !testLog.infos.any { it.contains("Wick drying") }

        where:
        dState | expected
        1      | "active"
        2      | "paused"
    }

    def "a dryingMode map without dryingState leaves dryingMode, its history and the logs unchanged"() {
        given: "a cycle is running"
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        int eventsBefore = testDevice.events.count { it.name == "dryingMode" }

        when: "a reply carries dryingMode without dryingState"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1,
            dryingMode: [autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 7000]])))

        then: "no new dryingMode event, history kept, no false complete"
        testDevice.events.count { it.name == "dryingMode" } == eventsBefore
        lastEventValue("dryingMode") == "active"
        state.lastDryingMode == "active"
        !testLog.infos.any { it.contains("Wick drying cycle complete") }

        and: "the remain it did carry is still reported"
        lastEventValue("dryingTimeRemain") == 7000
    }

    def "while drying, mistLevel and the info tile read off; switch stays on and the level setpoint is kept (BP6)"() {
        when: "the unit is drying: powerSwitch 1, a retained mistLevel 3 and virtualLevel 3 reported"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1, mistLevel: 3, virtualLevel: 3,
            dryingMode: [dryingState: 1, autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 7000]])))

        then: "switch on, no active mist shown"
        lastEventValue("switch") == "on"
        lastEventValue("mistLevel") == 0
        (lastEventValue("info") as String).contains("Mist: off (drying wick)")
        !(lastEventValue("info") as String).contains("Mist: L3")

        and: "virtualLevel / level stay the setpoint, as they do while off (BP6 setpoint attributes)"
        lastEventValue("virtualLevel") == 3
        lastEventValue("level") == driver.percentFromLevel(3)
    }

    def "a reply without dryingState during an active cycle keeps the mist clamped (effective drying state)"() {
        given: "an active cycle is known"
        applyDrying(1, 1, 7200)
        assert state.lastDryingMode == "active"

        when: "a reply has no dryingState, powerSwitch 1 and a retained mistLevel 3"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1, mistLevel: 3, virtualLevel: 3,
            dryingMode: [autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 7000]])))

        then: "dryingMode stays active and the mist readouts stay off"
        lastEventValue("dryingMode") == "active"
        lastEventValue("mistLevel") == 0
        (lastEventValue("info") as String).contains("Mist: off (drying wick)")
    }

    def "a reply without dryingState and no active cycle shows the usual mist readouts"() {
        given: "the last known drying state is idle"
        applyDrying(0, 1)

        when:
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1, mistLevel: 3, virtualLevel: 3,
            dryingMode: [autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 0]])))

        then:
        lastEventValue("mistLevel") == 3
        (lastEventValue("info") as String).contains("Mist: L3")
    }

    def "a humidifying unit (no drying cycle) keeps the usual mist readouts"() {
        when: "humidifying, no cycle"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1, mistLevel: 3, virtualLevel: 3])))

        then:
        lastEventValue("mistLevel") == 3
        (lastEventValue("info") as String).contains("Mist: L3")
    }

    // -------------------------------------------------------------------------
    // Dry-cycle command behaviour (live-verified on an LEH-S601S, 2026-12-14):
    //   stop with a cycle running -> the cycle pauses and the unit ends OFF;
    //   stop with NO cycle running -> accepted, and it turns the unit OFF (so it is not sent);
    //   power-off / mode write during a cycle -> the cycle pauses;
    //   power-on / mist write during a cycle -> drying continues, nothing changes;
    //   a start can be refused with result.code 11017000 under top-level code 0.
    // -------------------------------------------------------------------------

    private int requestIndex(Closure match) {
        testParent.allRequests.findIndexOf(match)
    }

    def "stopDrying() success reports switch off, lastSwitchSet off and dryingMode paused"() {
        given: "a cycle is running (the unit reports powerSwitch 1)"
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        assert lastEventValue("switch") == "on"
        testParent.allRequests.clear()

        when:
        driver.stopDrying()

        then:
        lastEventValue("switch") == "off"
        state.lastSwitchSet == "off"
        lastEventValue("dryingMode") == "paused"
        state.lastDryingMode == "paused"
    }

    def "stopDrying() then setMistLevel(5) powers the unit on (setSwitch 1) before the mist write"() {
        given: "a cycle is running in manual mode"
        applyDrying(1, 1, 7200)
        driver.stopDrying()
        testParent.allRequests.clear()

        when:
        driver.setMistLevel(5)

        then: "a power-on is sent, and before the mist write"
        int powerOn = requestIndex { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        int mist    = requestIndex { it.method == "setVirtualLevel" && it.data.virtualLevel == 5 }
        powerOn >= 0
        mist > powerOn
    }

    def "stopDrying() then toggle() sends power on"() {
        given: "a cycle is running; the switch reads on"
        applyDrying(1, 1, 7200)
        driver.stopDrying()
        testParent.allRequests.clear()

        when:
        driver.toggle()

        then:
        testParent.allRequests.any { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        !testParent.allRequests.any { it.method == "setSwitch" && it.data.powerSwitch == 0 }
    }

    def "stopDrying() with no cycle running sends nothing, returns true and logs why"() {
        given: "the unit is on and the last poll reported a paused cycle (dryingState 2)"
        settings.descriptionTextEnable = true
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1,
            dryingMode: [dryingState: 2, autoDryingSwitch: 0, dryingLevel: 1, dryingRemain: 7200]])))
        testParent.allRequests.clear()

        when:
        def ok = driver.stopDrying()

        then: "only the status read: a stop now would turn the unit off"
        ok == true
        testParent.allRequests*.method == ["getHumidifierStatus"]

        and: "the switch is left as reported and the no-op is explained"
        lastEventValue("switch") == "on"
        testLog.infos.any { it.contains("the drying cycle is not running (paused or done)") }
    }

    def "stopDrying() right after an accepted startDrying (no poll yet) is sent"() {
        given: "the last poll reported no cycle; a start was then accepted"
        applyDrying(0, 1)
        driver.startDrying("2 hours")
        testParent.allRequests.clear()

        when:
        driver.stopDrying()

        then:
        dryingWrites().size() == 1
        dryingWrites()[0].data == [dryingLevel: 0, exitDryState: 1]
    }

    def "a poll that still reports the old (no-cycle) state right after a start keeps the start pending"() {
        given:
        applyDrying(0, 1)
        driver.startDrying("2 hours")
        assert state.dryingStartPendingAt == driver.now()

        when: "a stale poll reports no cycle, then Stop Drying"
        applyDrying(0, 1)
        testParent.allRequests.clear()
        driver.stopDrying()

        then: "the stop is still sent"
        dryingWrites()*.data == [[dryingLevel: 0, exitDryState: 1]]
    }

    def "a poll reporting the cycle running ends the pending start (the reported state decides from then on)"() {
        given:
        applyDrying(0, 1)
        driver.startDrying("2 hours")

        when:
        applyDrying(1, 1, 7200)

        then:
        state.dryingStartPendingAt == null
        state.lastDryingMode == "active"
    }

    def "a start no poll ever confirms stops counting as running after 3 minutes"() {
        given: "a start accepted 180 s ago; no poll has reported dryingState since"
        settings.descriptionTextEnable = true
        applyDrying(0, 1)
        state.dryingStartPendingAt = driver.now() - 180_000L
        testParent.allRequests.clear()

        when:
        driver.stopDrying()

        then: "nothing is sent after the status read"
        testParent.allRequests*.method == ["getHumidifierStatus"]
        testLog.infos.any { it.contains("the drying cycle is not running") }
    }

    // stopDrying reads the current status first (the poll's getHumidifierStatus) and decides on it:
    // a stop sent with no cycle running turns the unit off (live-verified), and the last poll can be
    // out of date (a cycle ended or paused in the VeSync app since).
    private Map dryingStatusReply(int dState) {
        [status: 200, data: humidifierStatusEnvelope(offStatus([powerSwitch: dState == 1 ? 1 : 0,
            dryingMode: [dryingState: dState, autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 3600]]))]
    }

    def "stopDrying(): last poll says drying, the current status says paused -> no stop is sent"() {
        given:
        settings.descriptionTextEnable = true
        applyDrying(1, 1, 7200)
        testParent.allRequests.clear()
        testParent.requestResponses = [dryingStatusReply(2)]

        when:
        def ok = driver.stopDrying()

        then: "the status read, then nothing"
        ok == true
        testParent.allRequests*.method == ["getHumidifierStatus"]
        lastEventValue("dryingMode") == "paused"
        testLog.infos.any { it.contains("the drying cycle is not running") }
    }

    def "stopDrying(): last poll says paused, the current status says drying -> the stop is sent"() {
        given:
        applyDrying(2, 1, 7200)
        testParent.allRequests.clear()
        testParent.requestResponses = [dryingStatusReply(1)]

        when:
        def ok = driver.stopDrying()

        then: "the status read, then the stop"
        ok == true
        testParent.allRequests*.method == ["getHumidifierStatus", "setDryingMode"]
        testParent.allRequests[1].data == [dryingLevel: 0, exitDryState: 1]
    }

    def "stopDrying(): the current status still says done right after an accepted start -> the stop is sent"() {
        given:
        applyDrying(0, 1)
        driver.startDrying("2 hours")
        testParent.allRequests.clear()
        testParent.requestResponses = [dryingStatusReply(0)]

        when:
        driver.stopDrying()

        then:
        testParent.allRequests*.method == ["getHumidifierStatus", "setDryingMode"]
        testParent.allRequests[1].data == [dryingLevel: 0, exitDryState: 1]
    }

    def "stopDrying(): the status read fails and the last poll says drying -> the stop is sent"() {
        given:
        settings.debugOutput = true
        applyDrying(1, 1, 7200)
        testParent.allRequests.clear()
        testParent.requestResponses = [TestParent.httpErrorResponse(500)]

        when:
        driver.stopDrying()

        then: "the status read, then the stop"
        testParent.allRequests*.method == ["getHumidifierStatus", "setDryingMode"]
        testParent.allRequests[1].data == [dryingLevel: 0, exitDryState: 1]
        testLog.debugs.any { it.contains("deciding on the last known state") }

        and: "no error beyond the failed read's own HTTP line"
        testLog.errors.every { it.contains("HTTP 500") }
    }

    def "stopDrying(): the status read fails and the last poll says paused -> nothing is sent"() {
        given:
        applyDrying(2, 1, 7200)
        testParent.allRequests.clear()
        testParent.requestResponses = [TestParent.httpErrorResponse(500)]

        when:
        def ok = driver.stopDrying()

        then:
        ok == true
        testParent.allRequests*.method == ["getHumidifierStatus"]
    }

    def "a start accepted 179 s ago still counts as running"() {
        given:
        applyDrying(0, 1)
        state.dryingStartPendingAt = driver.now() - 179_000L
        testParent.allRequests.clear()

        when:
        driver.stopDrying()

        then:
        dryingWrites().size() == 1
    }

    def "off() during a cycle reports dryingMode paused; off() with no cycle leaves dryingMode alone"() {
        given:
        settings.descriptionTextEnable = true
        if (drying) applyDrying(1, 1, 7200) else applyDrying(0, 1)
        int dryingEventsBefore = testDevice.allEvents("dryingMode").size()

        when:
        driver.off()

        then:
        lastEventValue("switch") == "off"
        lastEventValue("dryingMode") == expected
        testDevice.allEvents("dryingMode").size() == dryingEventsBefore + (drying ? 1 : 0)

        where:
        drying | expected
        true   | "paused"
        false  | "idle"
    }

    def "setMode('auto') during a cycle reports dryingMode paused and leaves the unit on"() {
        given:
        applyDrying(1, 1, 7200)
        testParent.allRequests.clear()

        when:
        def ok = driver.setMode("auto")

        then:
        ok == true
        lastEventValue("dryingMode") == "paused"
        lastEventValue("switch") == "on"
        !testParent.allRequests.any { it.method == "setSwitch" }
    }

    def "a refused setMode during a cycle leaves dryingMode active"() {
        given:
        applyDrying(1, 1, 7200)
        testParent.requestResponses = [TestParent.innerErrorResponse()]

        when:
        def ok = driver.setMode("auto")

        then:
        ok == false
        lastEventValue("dryingMode") == "active"
    }

    def "on() and setMistLevel during a cycle leave dryingMode active"() {
        given: "a cycle is running; the switch attribute reads off so on() really writes"
        applyDrying(1, 1, 7200)
        testDevice.events.add([name: "switch", value: "off"])
        state.lastSwitchSet = "off"
        int dryingEventsBefore = testDevice.allEvents("dryingMode").size()

        when:
        driver.on()
        driver.setMistLevel(4)

        then: "both writes went out"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        testParent.allRequests.any { it.method == "setVirtualLevel" && it.data.virtualLevel == 4 }

        and: "no drying-state change"
        testDevice.allEvents("dryingMode").size() == dryingEventsBefore
        state.lastDryingMode == "active"
    }

    def "startDrying refused with result code 11017000 under top-level code 0 is a failure with VeSync's code and msg"() {
        given: "the live refusal reply from the fixture"
        settings.descriptionTextEnable = true
        applyDrying(2, 0, 1659)
        def reply = loadYamlFixture("LEH-S601S.yaml").replies.start_drying_refused as Map
        testParent.requestResponses = [[status: 200, data: reply]]
        int eventsBefore = testDevice.events.size()

        when:
        def ok = driver.startDrying("30 minutes")

        then: "false, and the error carries VeSync's own code and message verbatim"
        ok == false
        testLog.errors.any { it.contains("Start drying write failed") && it.contains("11017000") && it.contains("request success") }

        and: "nothing was emitted or remembered as started"
        testDevice.events.size() == eventsBefore
        state.dryingStartPendingAt == null
        state.dryingLevel == 1
        !testLog.infos.any { it.contains("Wick drying start requested") }
    }

    def "temperature: a 0 reading is skipped like a missing one; a real reading is emitted"() {
        when:
        driver.applyStatus(humidifierStatusEnvelope(offStatus([temperature: raw])))

        then:
        testDevice.allEvents("temperature").size() == (emitted ? 1 : 0)

        where:
        raw  | emitted
        0    | false
        null | false
        683  | true
    }

    def "setMode returns true for a storm duplicate of a successful mode write, sending one request"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        def first = driver.setMode("manual")
        def second = driver.setMode("manual")

        then:
        first == true
        second == true
        testParent.allRequests.findAll { it.method == "setHumidityMode" }.size() == 1
    }

    def "setMistLevel's sleep exit proceeds when its manual write is a storm duplicate"() {
        given: "a manual write just succeeded, but the mode attribute still reads sleep"
        testDevice.events.add([name: "switch", value: "on"])
        driver.setMode("manual")
        testDevice.events.add([name: "mode", value: "sleep"])
        testParent.allRequests.clear()

        when:
        driver.setMistLevel(5)

        then: "the duplicate manual write is skipped and the mist write still goes out"
        !testParent.allRequests.any { it.method == "setHumidityMode" }
        testParent.allRequests.any { it.method == "setVirtualLevel" && it.data.virtualLevel == 5 }
        !testLog.warns.any { it.contains("could not exit sleep mode") }
    }

    def "setDisplay outside sleep returns true when the display already matches or the write succeeds, false when refused"() {
        given:
        testDevice.events.add([name: "mode", value: "manual"])
        testDevice.events.add([name: "displayOn", value: "on"])

        when:
        def same = driver.setDisplay("on")
        def changed = driver.setDisplay("off")
        testDevice.events.add([name: "displayOn", value: "off"])
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setDisplay("on")

        then:
        same == true
        changed == true
        refused == false
    }

    def "Save Preferences keeps the drying-cycle state stopDrying() and a blank startDrying() use, and clears the rest"() {
        given:
        state.dryingLevel = 2
        state.lastDryingMode = "active"
        state.dryingStartPendingAt = 12345L
        state.dupWriteVal_mode = "manual"

        when:
        driver.updated()

        then:
        state.dryingLevel == 2
        state.lastDryingMode == "active"
        state.dryingStartPendingAt == 12345L
        state.dupWriteVal_mode == null
    }

    // A poll reporting no cycle (dryingState 0) with the given cycle length (1 = 2 hours).
    private void applyNoCycleWithLength(int dryingLevel) {
        driver.applyStatus(humidifierStatusEnvelope(offStatus([
            dryingMode: [dryingState: 0, autoDryingSwitch: 1, dryingLevel: dryingLevel, dryingRemain: 0]])))
    }

    def "startDrying('30 minutes'), Save Preferences, then a blank startDrying() (no poll yet) asks for 30 minutes again"() {
        given: "the last poll reported a 2-hour cycle length"
        applyNoCycleWithLength(1)
        assert state.dryingLevel == 1
        driver.startDrying("30 minutes")
        driver.updated()
        testParent.allRequests.clear()

        when:
        driver.startDrying()

        then:
        dryingWrites()*.data == [[dryingLevel: 2]]
    }

    def "while a start is pending, a reply still showing no cycle does not overwrite the remembered cycle length"() {
        given: "the last poll reported a 2-hour length; a 30-minute start was then accepted"
        applyNoCycleWithLength(1)
        driver.startDrying("30 minutes")
        assert state.dryingLevel == 2

        when: "a stale reply (dryingState 0, the old length 1) arrives, then a blank startDrying()"
        applyNoCycleWithLength(1)
        testParent.allRequests.clear()
        driver.startDrying()

        then:
        state.dryingLevel == 2
        dryingWrites()*.data == [[dryingLevel: 2]]
    }

    def "while a start is pending, a reply showing the cycle running does set the cycle length"() {
        given: "a 30-minute start was accepted"
        applyDrying(0, 1)
        driver.startDrying("30 minutes")

        when: "a reply reports the cycle running with dryingLevel 1"
        driver.applyStatus(humidifierStatusEnvelope(offStatus([powerSwitch: 1,
            dryingMode: [dryingState: 1, autoDryingSwitch: 1, dryingLevel: 1, dryingRemain: 7200]])))

        then:
        state.dryingLevel == 1
        state.dryingStartPendingAt == null
    }

    def "setMode('manual'), startDrying(), then setMode('manual') within the dedup window sends the second mode write and pauses the cycle"() {
        given: "the unit is on and reports no cycle"
        applyDrying(0, 1)
        testDevice.events.add([name: "switch", value: "on"])
        // Must read on: otherwise ensureSwitchOn() calls on(), whose open power-on window skips the
        // dedup and the second mode write goes out with or without the fix.
        assert testDevice.currentValue("switch") == "on"
        testParent.allRequests.clear()

        when:
        driver.setMode("manual")
        driver.startDrying("2 hours")
        def ok = driver.setMode("manual")

        then: "both mode writes went out: the second one pauses the cycle the start began"
        ok == true
        testParent.allRequests.findAll { it.method == "setHumidityMode" }.size() == 2
        lastEventValue("dryingMode") == "paused"
    }

    def "stopDrying() after startDrying() and Save Preferences (no poll yet) is sent"() {
        given: "the last poll reported no cycle; a start was then accepted; then the user saved preferences"
        applyDrying(0, 1)
        driver.startDrying("2 hours")
        driver.updated()
        testParent.allRequests.clear()

        when:
        def ok = driver.stopDrying()

        then:
        ok == true
        dryingWrites()*.data == [[dryingLevel: 0, exitDryState: 1]]
    }

    def "stopDrying() on a running cycle after Save Preferences (no poll yet) is sent"() {
        given: "the last poll reported the cycle running; then the user saved preferences"
        applyDrying(1, 1)
        assert state.lastDryingMode == "active"
        driver.updated()
        testParent.allRequests.clear()

        when:
        def ok = driver.stopDrying()

        then:
        ok == true
        dryingWrites()*.data == [[dryingLevel: 0, exitDryState: 1]]
    }

    // -------------------------------------------------------------------------
    // Dry Mode: Water Shortage (waterShortageDryingSwitch / setWaterShortageDrying)
    // A setting of its own, separate from Dry Mode: Power Off (dryingMode.autoDryingSwitch).
    // -------------------------------------------------------------------------

    private List<Map> waterShortageWrites() {
        testParent.allRequests.findAll { it.method == "setWaterShortageDrying" }
    }

    @Unroll
    def "status waterShortageDryingSwitch #raw reports waterShortageDrying '#expected'"() {
        when:
        driver.applyStatus(humidifierStatusEnvelope(offStatus([waterShortageDryingSwitch: raw])))

        then:
        lastEventValue("waterShortageDrying") == expected

        where:
        raw   | expected
        0     | "off"
        1     | "on"
        true  | "on"
        false | "off"
    }

    def "a status without waterShortageDryingSwitch emits no waterShortageDrying event"() {
        when:
        driver.applyStatus(humidifierStatusEnvelope(offStatus()))

        then:
        testDevice.allEvents("waterShortageDrying").isEmpty()
    }

    def "the virtual parent's first status for a fresh LEH-S601S reports waterShortageDrying 'off'"() {
        given: "the virtual test parent, which hands a spawned child synthesizeStatusResponse(...) on spawn"
        def vp = loadDriverClass("Drivers/Levoit/VeSyncIntegrationVirtual.groovy").getDeclaredConstructor().newInstance()
        Map vpState = [:]
        vp.metaClass.getState = { -> vpState }
        vp.metaClass.getSettings = { -> [:] }
        vp.metaClass.getLog = { -> testLog }
        Map firstStatus = vp.synthesizeStatusResponse("VirtualVeSync-LEH-S601S-Fresh", "LEH-S601S")

        when: "the child's first poll, the way the virtual parent delivers it"
        driver.update(firstStatus, null)

        then:
        lastEventValue("waterShortageDrying") == "off"
    }

    def "live capture: Water Shortage off reads 'off' even though Dry Mode: Power Off is on"() {
        given: "the live status: waterShortageDryingSwitch 0, dryingMode.autoDryingSwitch 1, a paused cycle"
        def deviceData = loadYamlFixture("LEH-S601S.yaml").responses.device_off_live_2026_12_20 as Map

        when:
        driver.applyStatus(humidifierStatusEnvelope(deviceData))

        then: "the two drying settings are read from their own fields"
        lastEventValue("waterShortageDrying") == "off"
        lastEventValue("dryingMode") == "paused"

        and: "the rest of the capture still parses"
        lastEventValue("switch") == "off"
        lastEventValue("water") == "empty"
        lastEventValue("humidity") == 30
    }

    @Unroll
    def "setWaterShortageDrying('#input') sends {waterShortageDryingSwitch: #expected} (boolean), emits '#canon', never calls on()"() {
        given: "the device is off and the setting is not yet known"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        def ok = driver.setWaterShortageDrying(input)

        then: "exactly one write, with a boolean body"
        ok == true
        waterShortageWrites().size() == 1
        waterShortageWrites()[0].data == [waterShortageDryingSwitch: expected]
        waterShortageWrites()[0].data.waterShortageDryingSwitch instanceof Boolean

        and: "the attribute carries the canonical value"
        lastEventValue("waterShortageDrying") == canon
        testLog.infos.any { it.contains("Dry Mode: Water Shortage set: ${canon}") }

        and: "BP24 NO-ON: the device was not powered on"
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()

        where:
        input    | expected | canon
        "on"     | true     | "on"
        "ON"     | true     | "on"
        " true " | true     | "on"
        "1"      | true     | "on"
        "yes"    | true     | "on"
        "off"    | false    | "off"
        "OFF"    | false    | "off"
        "false"  | false    | "off"
        "0"      | false    | "off"
        "no"     | false    | "off"
    }

    def "setWaterShortageDrying(null) logs a WARN, sends nothing and returns false (BP18)"() {
        given:
        testParent.allRequests.clear()

        when:
        def ok = driver.setWaterShortageDrying(null)

        then:
        ok == false
        waterShortageWrites().isEmpty()
        testLog.warns.any { it.contains("setWaterShortageDrying") && it.contains("null") }
        testDevice.allEvents("waterShortageDrying").isEmpty()
    }

    @Unroll
    def "setWaterShortageDrying('#blank') is a silent no-op (blank Rule Machine slot)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.allRequests.clear()
        int infosBefore = testLog.infos.size()

        when:
        def ok = driver.setWaterShortageDrying(blank)

        then:
        ok == false
        waterShortageWrites().isEmpty()
        testLog.infos.size() == infosBefore
        testDevice.allEvents("waterShortageDrying").isEmpty()

        where:
        blank << ["", "   "]
    }

    @Unroll
    def "setWaterShortageDrying('#input') is suppressed when waterShortageDrying already reads '#current' (C3)"() {
        given:
        testDevice.events.add([name: "waterShortageDrying", value: current])
        testParent.allRequests.clear()

        when:
        def ok = driver.setWaterShortageDrying(input)

        then:
        ok == true
        waterShortageWrites().isEmpty()

        where:
        current | input
        "on"    | "on"
        "on"    | "true"
        "off"   | "OFF"
        "off"   | "0"
    }

    def "setWaterShortageDrying('on') when it reads 'off' is sent (C3 passes a real change)"() {
        given:
        testDevice.events.add([name: "waterShortageDrying", value: "off"])
        testParent.allRequests.clear()

        when:
        driver.setWaterShortageDrying("on")

        then:
        waterShortageWrites()*.data == [[waterShortageDryingSwitch: true]]
        lastEventValue("waterShortageDrying") == "on"
    }

    @Unroll
    def "a failed setWaterShortageDrying (#why) returns false, leaves the attribute unchanged and records the error"() {
        given: "the setting reads off"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "waterShortageDrying", value: "off"])
        testParent.requestResponses = [reply]
        testParent.allRequests.clear()
        int eventsBefore = testDevice.allEvents("waterShortageDrying").size()

        when:
        def ok = driver.setWaterShortageDrying("on")

        then: "the write was attempted"
        waterShortageWrites().size() == 1

        and: "it failed without flipping the attribute"
        ok == false
        testDevice.allEvents("waterShortageDrying").size() == eventsBefore
        lastEventValue("waterShortageDrying") == "off"
        !testLog.infos.any { it.contains("Dry Mode: Water Shortage set") }

        and: "exactly these errors were logged: httpOk's cause (when it reports one), then the failure line with VeSync's refusal detail only when VeSync replied"
        testLog.errors == expectedErrors

        and: "the failure line was recorded"
        ((state.errorHistory ?: [:]) as Map).values().flatten().any { (it as Map).msg?.toString() == expectedErrors.last() }

        where:
        why                     | reply                                                                                      | expectedErrors
        // httpOk logs an inner refusal at DEBUG only, so the failure line is the only error.
        "VeSync result code -1" | TestParent.innerErrorResponse()                                                            | ["Water shortage drying write failed (VeSync result code -1)"]
        "top-level refusal"     | [status: 200, data: [code: 11000000, msg: "request refused", result: null, traceId: "t"]]  | ["HTTP 200, outer code 11000000",
                                                                                                                                  "Water shortage drying write failed (VeSync top-level code 11000000, msg: request refused)"]
        // No VeSync reply: nothing is appended to the failure line.
        "HTTP 500"              | TestParent.httpErrorResponse(500)                                                          | ["HTTP 500", "Water shortage drying write failed"]
    }

    def "setWaterShortageDrying refused because the device is off (BP29) logs one WARN, no ERROR, records nothing"() {
        given: "the setting reads off; VeSync replies BYPASS_DEVICE_IS_OFF (inner 11005000)"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "waterShortageDrying", value: "off"])
        testParent.requestResponses = [[status: 200, data: [code: 0, msg: "request success",
                                                            result: [code: 11005000, traceId: "t"], traceId: "t"]]]
        testParent.allRequests.clear()

        when:
        def ok = driver.setWaterShortageDrying("on")

        then: "the write was attempted and failed"
        waterShortageWrites().size() == 1
        ok == false

        and: "one WARN, no ERROR, nothing recorded"
        testLog.warns.findAll { it.contains("Water shortage drying write failed") && it.contains("device is off") }.size() == 1
        testLog.errors.isEmpty()
        ((state.errorHistory ?: [:]) as Map).values().flatten().isEmpty()

        and: "the attribute is unchanged"
        lastEventValue("waterShortageDrying") == "off"
    }
}
