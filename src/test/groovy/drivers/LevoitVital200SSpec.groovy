package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitVital200S.groovy (Levoit Vital 200S Air Purifier).
 *
 * Covers:
 *   Bug Pattern #1  — 2-arg update(status, nightLight) signature exists and is callable
 *   Envelope        — defensive peel-loop in applyStatus handles both single-wrap and double-wrap
 *   Bug Pattern #3  — double-wrapped envelope is correctly peeled; device fields reached via loop
 *   Bug Pattern #4  — setLevel uses {levelIdx, levelType, manualSpeedLevel}, NOT {level, id, type}
 *   Bug Pattern #5  — manual mode is set via setLevel, NOT via setPurifierMode(workMode:"manual")
 *   Bug Pattern #6  — speed reports "off" when powerSwitch=0, even if manualSpeedLevel != 255
 *   Bug Pattern #7  — info HTML uses local variables, not device.currentValue()
 *   Bug Pattern #12 — pref-seed fires when descriptionTextEnable is null, preserves false
 *   Happy path      — full applyStatus from LAP-V201S.yaml emits expected events (canonical values)
 *   Bug Pattern #25 — setChildLock/setDisplay('ON') uppercase sends correct payload (1 not 0),
 *                      C3 gate works correctly with uppercase input, emitted event is lowercase;
 *                      truthy inputs ('true','1') canonicalized to 'on' (not stored verbatim)
 */
class LevoitVital200SSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitVital200S.groovy"
    }

    @Override
    Map defaultSettings() {
        // descriptionTextEnable null simulates first-install-before-Save state
        // that triggers the pref-seed path.
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // FanControl coherence (v2.10): supportedFanSpeeds published once on initialize()
    // (Vital line emits a uniform list from LevoitVitalPurifierLib). NON-VACUITY:
    // removing the emit from the Vital lib's initialize() makes this RED.
    // -------------------------------------------------------------------------

    def "initialize() emits supportedFanSpeeds matching the Vital setSpeed enum"() {
        when:
        driver.initialize()

        then: "supportedFanSpeeds emitted as a JSON list of the Vital line's speeds"
        def raw = lastEventValue("supportedFanSpeeds")
        raw != null
        new groovy.json.JsonSlurper().parseText(raw as String) == ["off", "sleep", "low", "medium", "high", "max"]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "a single-wrapped purifier status response (device on, manual, speed 2)"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        def status = v2StatusEnvelope(deviceData)

        when: "parent calls update(status, nightLight) with null nightLight"
        def result = driver.update(status, null)

        then: "method exists and returns without throwing MissingMethodException"
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is also callable"() {
        given: "a single-wrapped purifier status response"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        def result = driver.update(status)

        then:
        result == true
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Envelope dereference (single-wrap for Vital 200S purifier)
    // -------------------------------------------------------------------------

    def "applyStatus dereferences status.result to reach device fields"() {
        given: "a status map as the parent passes it: {code:0, result:{<device fields>}}"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        // Parent passes resp.data.result to child.update().
        // For purifiers, resp.data.result = { code:0, result:{device fields}, traceId:... }
        def status = v2StatusEnvelope(deviceData)

        when: "applyStatus is called with the single-wrapped envelope"
        driver.applyStatus(status)

        then: "device fields were reached and events emitted (switch=on confirms dereference succeeded)"
        lastEventValue("switch") == "on"
        // PM2.5 is a device-field — reaching it proves the dereference worked (canonical value is 3)
        lastEventValue("pm25") == 3
    }

    def "applyStatus envelope peel handles double-wrapped responses (Bug Pattern #3)"() {
        // LevoitVital200S.groovy has a defensive while-loop peel matching LevoitSuperior6000S.groovy.
        // This test passes a double-wrapped envelope (humidifier shape applied to purifier data)
        // and asserts that the driver correctly reaches the device fields via the peel loop.
        //
        // Double-wrap shape: status = {code, result: {code, result: {device fields}, traceId}}
        // Before the fix, r = status?.result yielded {code, result:{device fields}} — the inner
        // envelope — so powerSwitch was not found and switch stayed "off".
        // After the fix, the peel loop unwraps one more level and device fields ARE reached.
        given: "a double-wrapped envelope (humidifier shape applied to purifier data)"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        // humidifierStatusEnvelope wraps as: {code:0, result:{code:0, result:{device fields}}}
        def doubleWrapped = humidifierStatusEnvelope(deviceData)

        when: "applyStatus receives a double-wrapped envelope"
        driver.applyStatus(doubleWrapped)

        then: "device fields ARE correctly reached via peel loop -- switch=on, pm25 reached"
        lastEventValue("switch") == "on"
        // PM2.5 is a device-level field; reaching it confirms the peel worked (canonical value is 3)
        lastEventValue("pm25") == 3
    }

    def "applyStatus mirrors the fan level to the SwitchLevel level attribute, agreeing with the speed attribute"() {
        // Previously applyStatus never emitted `level`, so the dimmer tile drifted from the real fan
        // level after mode changes / external adjustments. It now mirrors the fan level each poll.
        // applyStatus derives sp from fanSpeedLevel — the SAME source as the speed attribute — so level
        // and speed always agree. The fixture's device_on_manual_speed2 has fanSpeedLevel:1; override to
        // 2 so the level is an unambiguous mid-band value.
        given: "a manual-mode status at fan speed level 2"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = (fixture.responses.device_on_manual_speed2 as Map) + [fanSpeedLevel: 2]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "level mirrors the fan level (band 2 -> 50%) AND agrees with the speed attribute (band 2 -> 'low')"
        lastEventValue("level") == 50
        lastEventValue("speed") == "low"
    }

    def "applyStatus syncs state.lastSwitchSet so toggle honors an external power change"() {
        given: "stale lastSwitchSet 'on'; the poll now reports the device off (external change)"
        state.lastSwitchSet = "on"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = (fixture.responses.device_on_manual_speed2 as Map) + [powerSwitch: 0]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch reads off AND the toggle mirror is synced off"
        lastEventValue("switch") == "off"
        state.lastSwitchSet == "off"
    }

    def "setLevel emits the speed attribute on success (was updated only by setSpeed/setMode)"() {
        // setLevel updated state.speed + mode/petMode but never emitted the FanControl `speed` event,
        // so the named-speed tile lagged the slider until the next poll. It now emits on success.
        given: "device already on so setLevel proceeds without an on() side-trip"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(50)

        then: "the fan-speed tile is updated immediately (ceiling bands: 50 -> band 2 'low')"
        lastEventValue("speed") == "low"
    }

    def "setLevel emits the BANDED level so command and poll agree (no raw-pct 30->50 snap)"() {
        // A 4-speed device has only discrete levels; applyStatus mirrors speedToLevel(sp). setLevel must
        // emit the same banded value, not the raw requested pct — else setLevel(30) showed 30 then the
        // next poll snapped it to 50. Discriminating: pre-fix (raw pct) level==30.
        given: "device already on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setLevel(30) maps to fan band 2"
        driver.setLevel(30)

        then: "level is the banded value (band 2 -> 50%), identical to what a poll at speed 2 emits"
        lastEventValue("level") == 50
    }

    @Unroll
    def "setLevel banding is a fixed point: re-applying emitted level #v stays at #v (round-trip, no escalation)"() {
        // Bands must be CEILINGS aligned to speedToLevel (1->25,2->50,3->75,4->100) so re-applying an
        // emitted level does not walk the speed up a step. Pre-fix open-interval bands (<20/<40/<60)
        // escalated: setLevel(25)->lvl2->emits 50; setLevel(50)->lvl3->emits 75; etc.
        // NON-VACUITY: reverting to the open-interval bands makes setLevel(25) emit 50 (RED at v=25),
        // setLevel(50) emit 75 (RED at v=50), setLevel(75) emit 100 (RED at v=75).
        given: "device already on so setLevel proceeds without an on() side-trip"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "an emitted level value is re-applied"
        driver.setLevel(v)

        then: "the emitted level equals the input — no band drift on round-trip"
        lastEventValue("level") == v

        where:
        v << [25, 50, 75, 100]
    }

    // -------------------------------------------------------------------------
    // BP6 off-edge: off() clears the active FanControl/SwitchLevel mirrors so the
    // dashboard reads off/0 immediately (matches sibling EverestAir/SproutAir off()).
    // NON-VACUITY: deleting the two sendEvent lines in Vital off() makes speed/level
    // stay at their last-set values -> both assertions go RED.
    // -------------------------------------------------------------------------

    def "off() emits speed='off' and level=0 on the off edge (BP6)"() {
        given: "device is on at a known speed"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        driver.setSpeed("high")
        testParent.allRequests.clear()
        // A successful power-off so off()'s success branch runs.
        testParent.cannedResponse = support.TestParent.successResponse([powerSwitch: 0])

        when: "the device is turned off"
        driver.off()

        then: "the fan-speed and level tiles read off/0 immediately (not the retained value)"
        lastEventValue("speed") == "off"
        lastEventValue("level") == 0
    }

    def "applyStatus handles null status gracefully without throwing"() {
        when: "applyStatus is called with null"
        driver.applyStatus(null)

        then: "no exception thrown -- Elvis-with-safe-navigate guards null status arg"
        noExceptionThrown()
        // switch still gets emitted as "off" because powerSwitch defaults to 0 (null)
        lastEventValue("switch") == "off"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #4: setLevel uses correct V201S field names
    // -------------------------------------------------------------------------

    def "setLevel sends {levelIdx, levelType, manualSpeedLevel} field names (Bug Pattern #4)"() {
        given: "device is on (needed for setSpeedLevel to proceed)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setLevel(50) is called — ceiling bands map 50 to fan level 2"
        driver.setLevel(50)

        then: "sendBypassRequest was called with correct V201S field names"
        // The last setLevel call (not the potential setMode call) should have levelIdx
        def setLevelReq = testParent.allRequests.find { it.method == "setLevel" }
        setLevelReq != null
        setLevelReq.data.containsKey("levelIdx")
        setLevelReq.data.containsKey("levelType")
        setLevelReq.data.containsKey("manualSpeedLevel")
        // Verify field name ABSENCE as well — no legacy Core-line names
        !setLevelReq.data.containsKey("id")
        !setLevelReq.data.containsKey("type")
        !setLevelReq.data.containsKey("level")
    }

    def "setSpeed sends {levelIdx, levelType, manualSpeedLevel} for manual speeds (Bug Pattern #4)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        // Set mode to manual so setSpeed goes through the setSpeedLevel path
        driver.state.mode = "manual"

        when: "setSpeed('high') is called"
        driver.setSpeed("high")

        then: "setLevel request uses V201S canonical field names"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.levelIdx == 0
        req.data.levelType == "wind"
        req.data.manualSpeedLevel instanceof Integer
        req.data.manualSpeedLevel >= 1
        req.data.manualSpeedLevel <= 4
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #5: manual mode via setLevel, not setPurifierMode
    // -------------------------------------------------------------------------

    def "setMode('manual') sends a setLevel call, NOT setPurifierMode (Bug Pattern #5)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        driver.state.speed = "low"

        when: "setMode('manual') is called"
        driver.setMode("manual")

        then: "only setLevel was sent, not setPurifierMode with workMode=manual"
        def setPurifierCalls = testParent.allRequests.findAll { it.method == "setPurifierMode" }
        def setLevelCalls    = testParent.allRequests.findAll { it.method == "setLevel" }
        setLevelCalls.size() >= 1
        // No setPurifierMode with workMode:manual — that call returns inner code -1 on V201S
        def badCall = setPurifierCalls.find { it.data?.workMode == "manual" }
        badCall == null
    }

    def "setLevel(50, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setLevel is called with two args (level=50, duration=30)"
        driver.setLevel(50, 30)

        then: "same API call as setLevel(50) — setLevel request sent with manualSpeedLevel"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.containsKey("manualSpeedLevel")
    }

    def "setMode('auto') sends setPurifierMode with workMode='auto' (Bug Pattern #5 complement)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setMode('auto') is called"
        driver.setMode("auto")

        then: "setPurifierMode with workMode=auto was sent"
        def req = testParent.allRequests.find { it.method == "setPurifierMode" }
        req != null
        req.data.workMode == "auto"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #6: speed=off when powerSwitch=0
    // -------------------------------------------------------------------------

    def "applyStatus emits speed='off' when powerSwitch=0 even if manualSpeedLevel != 255 (Bug Pattern #6)"() {
        given: "device is off but last manual speed was 3 (not 255)"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_off as Map
        // device_off fixture: powerSwitch=0, fanSpeedLevel=255, manualSpeedLevel=3
        assert deviceData.powerSwitch == 0
        assert deviceData.manualSpeedLevel == 3 : "fixture must have non-255 manualSpeedLevel to test #6"
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "speed is 'off', NOT the last manual speed value"
        lastEventValue("speed") == "off"
        lastEventValue("switch") == "off"
    }

    def "applyStatus emits actual speed string when powerSwitch=1 and mode=manual (Bug Pattern #6 complement)"() {
        given: "device is on, manual, speed level 2"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        assert deviceData.powerSwitch == 1
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "speed is a non-off string"
        lastEventValue("switch") == "on"
        lastEventValue("speed") != "off"
        lastEventValue("speed") != null
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #7: info HTML uses local variables, not device.currentValue()
    // -------------------------------------------------------------------------

    def "info HTML is built from local variables not device.currentValue() race (Bug Pattern #7)"() {
        given: "fresh device with no prior events"
        // Verify no events pre-exist for 'airQuality' or 'pm25'
        assert testDevice.events.isEmpty()
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        def status = v2StatusEnvelope(deviceData)

        when: "applyStatus is called — sendEvent fires and info HTML is built"
        driver.applyStatus(status)

        then: "info HTML contains filter and PM2.5 values (proves local-var path, not currentValue)"
        def infoVal = lastEventValue("info") as String
        infoVal != null
        infoVal.contains("Filter:")
        // PM2.5 value from canonical fixture is 3
        infoVal.contains("3")
        // Air quality label computed locally — canonical AQLevel=2 maps to "moderate"
        infoVal.contains("moderate") || infoVal.contains("Air Quality")
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires when descriptionTextEnable is null and sets it to true (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null (first install before Save)"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        when: "applyStatus is called (pref-seed is at the top of applyStatus)"
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.device_on_manual_speed2 as Map))

        then: "updateSetting was called to seed descriptionTextEnable=true"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite descriptionTextEnable when user has set it to false (Bug Pattern #12)"() {
        given: "user has explicitly set descriptionTextEnable=false"
        settings.descriptionTextEnable = false
        assert !state.prefsSeeded

        when:
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.device_on_manual_speed2 as Map))

        then: "updateSetting NOT called for descriptionTextEnable (user setting preserved)"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        // But state.prefsSeeded is still set (seed ran, just didn't overwrite)
        state.prefsSeeded == true
    }

    def "pref-seed only fires once even across multiple applyStatus calls (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_manual_speed2 as Map)

        when: "applyStatus is called twice"
        driver.applyStatus(status)
        driver.applyStatus(status)

        then: "updateSetting for descriptionTextEnable was called exactly once"
        def seedCalls = testDevice.settingsUpdates.findAll { it.name == "descriptionTextEnable" }
        seedCalls.size() == 1
    }

    // -------------------------------------------------------------------------
    // Happy path: full applyStatus from fixture
    // -------------------------------------------------------------------------

    def "applyStatus happy path from device_on_manual_speed2 fixture emits expected events"() {
        given: "canonical device-on, manual mode, speed 2 fixture"
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "mode is manual"
        lastEventValue("mode") == "manual"

        and: "petMode is off"
        lastEventValue("petMode") == "off"

        and: "speed is sleep (canonical fanSpeedLevel=1 maps to 'sleep' via mapIntegerToSpeed)"
        lastEventValue("speed") == "sleep"

        and: "filter life is 80 (canonical PurifierDefaults.filter_life=80)"
        lastEventValue("filter") == 80

        and: "PM2.5 is 3 (canonical PurifierDefaults.air_quality_value_pm25=3)"
        lastEventValue("pm25") == 3

        and: "airQualityIndex is 2 (canonical PurifierDefaults.air_quality_enum=AirQualityLevel.GOOD=2)"
        lastEventValue("airQualityIndex") == 2

        and: "lightDetection is off (canonical lightDetectionSwitch=0)"
        lastEventValue("lightDetection") == "off"

        and: "display is on (screenSwitch=1)"
        lastEventValue("display") == "on"

        and: "childLock is on (canonical childLockSwitch=1)"
        lastEventValue("childLock") == "on"

        and: "errorCode is 0"
        lastEventValue("errorCode") == 0

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "applyStatus happy path from device_on_auto_mode fixture emits auto-specific events"() {
        given: "canonical device-on, auto mode fixture"
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_auto_mode as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode is auto"
        lastEventValue("mode") == "auto"

        and: "speed is 'auto' (device in auto mode)"
        lastEventValue("speed") == "auto"

        and: "petMode is off"
        lastEventValue("petMode") == "off"

        and: "switch is on"
        lastEventValue("switch") == "on"
    }

    def "applyStatus with pet mode fixture sets petMode=on"() {
        given: "canonical pet mode fixture"
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_pet_mode as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("mode") == "pet"
        lastEventValue("petMode") == "on"
    }

    def "filter life critically low (<10%) logs INFO when transitioning below threshold"() {
        given: "prior filter life was 15% (above critical)"
        settings.descriptionTextEnable = true
        state.lastFilterLife = 15

        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_filter_low as Map  // filterLifePercent=8
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "INFO log was emitted about critically low filter"
        testLog.infos.any { it.contains("critically low") || it.contains("Filter") }
    }

    def "autoPreference fields are populated from nested autoPreference map"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LAP-V201S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "autoPreference attribute is set to fixture value 'default'"
        lastEventValue("autoPreference") == "default"
        lastEventValue("roomSize") == 0
    }

    // -------------------------------------------------------------------------
    // Theme C parity: state.lastSwitchSet consistency (matches Classic 300S / V100S pattern)
    // -------------------------------------------------------------------------

    @Unroll
    def "#switchMethod seeds state.lastSwitchSet='#expected' (Theme C parity)"() {
        when: "#switchMethod is called"
        driver."$switchMethod"()

        then: "lastSwitchSet is '#expected'"
        state.lastSwitchSet == expected

        where:
        switchMethod | expected
        "on"         | "on"
        "off"        | "off"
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

    // -------------------------------------------------------------------------
    // Bug Pattern #21: online attribute declared in metadata
    // -------------------------------------------------------------------------

    def "metadata declares 'online' attribute (BP21 — parent writes it; no child setter needed)"() {
        // BP21: the parent marks the child offline/online via sendEvent(name:"online", ...).
        // For this to work without Hubitat rejecting the event, the attribute must be
        // declared in the driver's metadata. This test asserts it is present by verifying
        // that sendEvent with name:"online" is accepted (no exception) and is retrievable.
        when: "parent marks device offline via sendEvent"
        testDevice.sendEvent(name: "online", value: "false",
            descriptionText: "Test offline mark")

        then: "event was captured and value is retrievable"
        testDevice.currentValue("online") == "false"

        when: "parent marks device back online"
        testDevice.sendEvent(name: "online", value: "true",
            descriptionText: "Test recovery")

        then:
        testDevice.currentValue("online") == "true"
        noExceptionThrown()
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

        when: "setLevel(50) is called on an off device"
        driver.setLevel(50)

        then: "on() was called — setSwitch with powerSwitch=1 was sent"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP23: setLevel(0) calls off() and does not send a speed command"() {
        given: "default state"

        when: "setLevel(0) is called"
        driver.setLevel(0)

        then: "setSwitch with powerSwitch=0 was sent (off() was called)"
        def req = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 }
        req != null

        and: "no setLevel API call was made"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP24-C: cycleSpeed() from off-state turns the device on
    // -------------------------------------------------------------------------

    def "BP24-C: cycleSpeed() from off-state turns the device on before sending speed command"() {
        // BP24-C fix: cycleSpeed() previously had `if (device.currentValue("switch") != "on") on()`
        // which lacked the `!state.turningOn` re-entrance flag — risk of recursive on() chain
        // under concurrent calls. Now uses ensureSwitchOn() (from LevoitChildBase) which has
        // the correct guard: `!state.turningOn && device.currentValue("switch") != "on" → on()`.
        // (Distinct from BP24-A's `state.switch` dead-branch shape on the Core line.)
        given: "device is off and turningOn flag is clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove('turningOn')

        when: "cycleSpeed is invoked on an off device"
        driver.cycleSpeed()

        then: "setSwitch with powerSwitch=1 was sent (the on() call fired)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "no errors were logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP24: invalid speed from off-state must NOT auto-power the device on
    // -------------------------------------------------------------------------

    def "BP24: setSpeed('turbo') on an off device does NOT turn it on and sends no speed command"() {
        // Regression guard: the invalid-speed reject must run BEFORE ensureSwitchOn().
        // Pre-fix, ensureSwitchOn() ran first, so an unrecognized speed powered the device
        // on and then mapSpeedToInteger's default→low (return 2) sent a real low-speed command.
        // NON-VACUITY: this assertion goes RED if the reject is moved back after
        // ensureSwitchOn() (the pre-fix ordering) — the off device would then receive a
        // setSwitch powerSwitch=1 AND a setLevel command, failing both `then` blocks.
        given: "device is off and turningOn flag is clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove('turningOn')

        when: "setSpeed('turbo') is called on an off device"
        driver.setSpeed("turbo")

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no setLevel speed command was sent"
        testParent.allRequests.find { it.method == "setLevel" } == null

        and: "a warn was logged naming the method"
        testLog.warns.any { it.contains("setSpeed") }
    }

    def "setSpeed('sleep') does NOT emit speed 'on' when the sleep-mode write fails (BP29 write-gated)"() {
        // The sleep branch delegates to setMode('sleep') and previously emitted speed:'on'
        // UNCONDITIONALLY -- a failed mode write reported the device in sleep when it never got
        // there. Now the emit is gated on setMode's success (same as the manual branch + the V2-Air lib).
        given: "device on; the cloud rejects the sleep-mode write (inner -1)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when: "setSpeed('sleep') is called but the setPurifierMode write fails"
        driver.setSpeed("sleep")

        then: "the mode write was attempted"
        testParent.allRequests.find { it.method == "setPurifierMode" } != null

        and: "speed was NOT optimistically emitted as 'on' for a device that never entered sleep"
        lastEventValue("speed") != "on"
    }

    // -------------------------------------------------------------------------
    // C3: state-change gate — setChildLock and setDisplay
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
    // BP18: null-guard on Vital lib setters
    // -------------------------------------------------------------------------

    @Unroll
    def "BP18: #driverMethod(null) returns silently with logWarn (no API call)"() {
        when:
        driver."$driverMethod"(null)

        then: "no #apiMethod API call was made"
        testParent.allRequests.find { it.method == apiMethod } == null

        and: "logWarn fired with the method name"
        testLog.warns.any { it.contains(driverMethod) }

        where:
        driverMethod        | apiMethod
        "setMode"           | "setPurifierMode"
        "setSpeed"          | "setLevel"
        "setDisplay"        | "setDisplay"
        "setChildLock"      | "setChildLock"
        "setAutoPreference" | "setAutoPreference"
        "setPetMode"        | "setPurifierMode"
        "setRoomSize"       | "setAutoPreference"
    }

    // -------------------------------------------------------------------------
    // Fix 1 regression guard: setAutoPreference field name (autoPreference, not autoPreferenceType)
    // -------------------------------------------------------------------------

    def "setAutoPreference('default') sends payload with field 'autoPreference' NOT 'autoPreferenceType'"() {
        // Regression guard: before this fix, the driver sent {autoPreferenceType: pref, ...}
        // which the VeSync cloud silently accepted but applied no preference change.
        // pyvesync VeSyncAirBaseV2.set_auto_preference() sends {'autoPreference': preference, ...}.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setAutoPreference("default")

        then: "setAutoPreference API call was made"
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req != null

        and: "payload contains 'autoPreference' (correct pyvesync field name)"
        req.data.containsKey("autoPreference")
        req.data.autoPreference == "default"

        and: "payload does NOT contain 'autoPreferenceType' (wrong field name from before fix)"
        !req.data.containsKey("autoPreferenceType")
    }

    def "setRoomSize(400) sends payload with field 'autoPreference' NOT 'autoPreferenceType'"() {
        // Same regression guard as above — setRoomSize calls setAutoPreference endpoint with
        // the current preference type and new room size. Must use 'autoPreference', not 'autoPreferenceType'.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.autoPreference = "efficient"

        when:
        driver.setRoomSize(400)

        then: "setAutoPreference API call was made (setRoomSize uses the same endpoint)"
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req != null

        and: "payload contains 'autoPreference' (not 'autoPreferenceType')"
        req.data.containsKey("autoPreference")
        req.data.autoPreference == "efficient"   // reads from state.autoPreference
        req.data.roomSize == 400

        and: "payload does NOT contain 'autoPreferenceType'"
        !req.data.containsKey("autoPreferenceType")
    }

    // -------------------------------------------------------------------------
    // BP18 regression guard: setLevel(null) does not throw NPE
    // -------------------------------------------------------------------------

    def "BP18/BP28: setLevel(null) does not throw and sends no speed command (null ignored)"() {
        // Regression guard: before BP18, null < 20 threw NPE (Groovy null arithmetic),
        // swallowed silently by the sandbox. Under BP28, parseLevelOrNull(null) -> null ->
        // ignore (device unchanged) — no off(), no speed command.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(null)

        then: "no NPE thrown"
        noExceptionThrown()

        and: "no setLevel (speed) API call and no off() — null is ignored"
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #25: C3 gate case-sensitivity — uppercase "ON"/"OFF" input
    // These specs MUST FAIL on pre-fix code (raw param compared) and
    // PASS on post-fix code (toLowerCase() normalization added).
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25: #driverMethod('ON') uppercase makes the API call and sends #payloadField:1 (not 0)"() {
        // Pre-fix: ("ON" == "on") is false → payloadField:0 sent (inverted).
        // Post-fix: toLowerCase() normalizes "ON" → "on" → payloadField:1 (correct).
        given: "#attr is currently 'off' so the C3 gate does not block"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])

        when: "#driverMethod is called with uppercase 'ON'"
        driver."$driverMethod"("ON")

        then: "API call was made (gate correctly passed — 'off' != 'on')"
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null

        and: "payload carries #payloadField:1, NOT 0"
        req.data[payloadField] == 1

        and: "emitted event value is lowercase 'on'"
        lastEventValue(attr) == "on"

        where:
        driverMethod   | apiMethod      | payloadField      | attr
        "setChildLock" | "setChildLock" | "childLockSwitch" | "childLock"
        "setDisplay"   | "setDisplay"   | "screenSwitch"    | "display"
    }

    @Unroll
    def "BP25: #driverMethod('ON') when #attr is already 'on' is a no-op (C3 gate works with uppercase)"() {
        // Pre-fix: ("on" == "ON") is false → gate bypassed, redundant API call made.
        // Post-fix: toLowerCase() yields "on" == "on" → gate fires, no API call.
        given: "#attr is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "on"])

        when: "#driverMethod called with uppercase 'ON' (idempotent call)"
        driver."$driverMethod"("ON")

        then: "no API call was made (C3 gate worked correctly)"
        testParent.allRequests.find { it.method == apiMethod } == null

        where:
        driverMethod   | apiMethod      | attr
        "setChildLock" | "setChildLock" | "childLock"
        "setDisplay"   | "setDisplay"   | "display"
    }

    // -------------------------------------------------------------------------
    // Cross-driver consistency (v2.10): Vital setChildLock/setDisplay write-fail
    // feedback. Pre-fix these NO-ON setters had `if (httpOk(resp)) {...}` with NO
    // else, so a failed write produced ZERO user feedback (the sibling Superior
    // 6000S already reported failures). Post-fix they route the failure branch
    // through reportWriteFailure(tag, resp, ctx).
    //
    // Both-ways: deleting the new `else { reportWriteFailure(...) }` branch makes
    // these go RED (no ERROR logged on a genuine -1 failure).
    // -------------------------------------------------------------------------

    @Unroll
    def "#driverMethod genuine write failure (inner -1) is reported, not swallowed silently"() {
        given: "#attr currently 'off' so the C3 gate passes, and the cloud returns a genuine failure"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver."$driverMethod"("on")

        then: "the write was attempted"
        testParent.allRequests.find { it.method == apiMethod } != null

        and: "the failure is surfaced (ERROR via reportWriteFailure for a genuine -1), not silently dropped"
        testLog.errors.any { it.contains(tag) }

        and: "the attribute is NOT advanced to 'on' on a failed write"
        lastEventValue(attr) != "on"

        where:
        driverMethod   | apiMethod      | attr        | tag
        "setChildLock" | "setChildLock" | "childLock" | "Child lock write failed"
        "setDisplay"   | "setDisplay"   | "display"   | "Display write failed"
    }

    @Unroll
    def "#driverMethod device-off rejection (11005000) logs one WARN, no ERROR (BP29 via reportWriteFailure)"() {
        given: "#attr 'off' so C3 passes; cloud rejects with BYPASS_DEVICE_IS_OFF (device powered off)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver."$driverMethod"("on")

        then: "device-off is an EXPECTED condition: WARN only, no ERROR spam"
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains(tag) }

        where:
        driverMethod   | apiMethod      | attr        | tag
        "setChildLock" | "setChildLock" | "childLock" | "Child lock write failed"
        "setDisplay"   | "setDisplay"   | "display"   | "Display write failed"
    }

    // -------------------------------------------------------------------------
    // Cross-driver consistency: the remaining Vital NO-ON preference
    // setters — setAutoPreference + setRoomSize — now report write failures via
    // reportWriteFailure, matching setChildLock/setDisplay. Both route to the same
    // setAutoPreference cloud method. Both-ways: deleting the new else branch makes
    // the genuine-fail leg go RED (no ERROR) and the device-off leg go RED (no WARN).
    // -------------------------------------------------------------------------

    @Unroll
    def "#driverMethod genuine write failure (inner -1) is reported, not swallowed (NO-ON preference setter)"() {
        given: "cloud returns a genuine failure (inner -1)"
        settings.descriptionTextEnable = false
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver."$driverMethod"(input)

        then: "the write was attempted (setAutoPreference cloud method)"
        testParent.allRequests.find { it.method == "setAutoPreference" } != null

        and: "the failure is surfaced (ERROR via reportWriteFailure), not silently dropped"
        testLog.errors.any { it.contains(tag) }

        and: "the attribute is NOT advanced on a failed write"
        lastEventValue(attr) == null

        where:
        driverMethod        | input       | attr             | tag
        "setAutoPreference" | "efficient" | "autoPreference" | "Auto preference write failed"
        "setRoomSize"       | 500         | "roomSize"       | "Room size write failed"
    }

    @Unroll
    def "#driverMethod device-off rejection (11005000) logs one WARN, no ERROR (BP29, NO-ON preference setter)"() {
        given: "cloud rejects with BYPASS_DEVICE_IS_OFF (device powered off)"
        settings.descriptionTextEnable = false
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver."$driverMethod"(input)

        then: "device-off is an EXPECTED condition: WARN only, no ERROR spam"
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains(tag) }

        where:
        driverMethod        | input       | tag
        "setAutoPreference" | "efficient" | "Auto preference write failed"
        "setRoomSize"       | 500         | "Room size write failed"
    }

    // -------------------------------------------------------------------------
    // BP29 class-completion: the LAST remaining Vital NO-ON setter —
    // setLightDetection (V200S-only) — previously had `if (httpOk(resp))` with NO else
    // at all, silently swallowing a genuine cloud failure AND a device-off rejection.
    // The BP29 catalog had explicitly left it out ("never spammed"), but that predates
    // reportWriteFailure (which downgrades device-off to a single WARN), and the sibling
    // setLightDetection on EverestAir already reports — so leaving Vital's silent was a
    // real cross-driver inconsistency. Now routes through reportWriteFailure.
    //
    // Both-ways: deleting the new `else { reportWriteFailure(...) }` branch makes the
    // genuine-fail leg go RED (no ERROR logged) and the device-off leg go RED (no WARN).
    // -------------------------------------------------------------------------

    def "setLightDetection genuine write failure (inner -1) is reported, not swallowed silently (BP29)"() {
        given: "lightDetection 'off' so the C3 gate passes, and the cloud returns a genuine failure"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "lightDetection", value: "off"])
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver.setLightDetection("on")

        then: "the write was attempted"
        testParent.allRequests.find { it.method == "setLightDetection" } != null

        and: "the failure is surfaced (ERROR via reportWriteFailure for a genuine -1), not silently dropped"
        testLog.errors.any { it.contains("Light detection write failed") }

        and: "the attribute is NOT advanced to 'on' on a failed write"
        lastEventValue("lightDetection") != "on"
    }

    def "setLightDetection device-off rejection (11005000) logs one WARN, no ERROR (BP29 via reportWriteFailure)"() {
        given: "lightDetection 'off' so C3 passes; cloud rejects with BYPASS_DEVICE_IS_OFF (device powered off)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "lightDetection", value: "off"])
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver.setLightDetection("on")

        then: "device-off is an EXPECTED condition: WARN only, no ERROR spam"
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains("Light detection write failed") }
    }

    // -------------------------------------------------------------------------
    // BP22 network-outage suppression for migrated Vital NO-ON setters (v2.10).
    // reportWriteFailure() routes the genuine-fault leg through
    //   `if (networkOutageKnown()) { logDebug; return }`
    // BEFORE the logError/recordError path. The "genuine -1 is reported" specs above
    // pass only because TestParent.networkUnreachable defaults false; this guard
    // exercises the suppression leg with the parent's outage flag set TRUE.
    //
    // Both-ways: with networkUnreachable=true, an inner -1 (a genuine non-device-off
    // failure) must be DEBUG-suppressed (parent already surfaced the outage), NOT
    // logged at ERROR nor written to the diagnostics ring-buffer (state.errorHistory).
    // If the networkOutageKnown() gate in reportWriteFailure() is removed, this goes RED
    // (the failure would hit logError + recordError despite the known outage).
    // -------------------------------------------------------------------------

    def "setChildLock genuine -1 during a known network outage is DEBUG-suppressed, not ERROR/recorded (BP22)"() {
        given: "childLock 'off' so C3 passes; parent reports a known network outage; cloud returns inner -1"
        settings.descriptionTextEnable = false
        settings.debugOutput = true   // logDebug is debugOutput-gated; enable so the suppression DEBUG is captured
        testDevice.events.add([name: "childLock", value: "off"])
        testParent.networkUnreachable = true                      // parent.isNetworkUnreachable() -> true
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1 (genuine, non-device-off)

        when:
        driver.setChildLock("on")

        then: "the write was attempted"
        testParent.allRequests.find { it.method == "setChildLock" } != null

        and: "the failure is DEBUG-suppressed (parent already surfaced the outage), not ERROR spam"
        testLog.debugs.any { it.contains("Child lock write failed") && it.contains("BP22") }
        !testLog.errors.any { it.contains("Child lock write failed") }

        and: "no diagnostics ring-buffer record was written (recordError skipped)"
        (state.errorHistory == null) || (state.errorHistory.isEmpty())

        and: "the attribute is NOT advanced to 'on' on a failed write"
        lastEventValue("childLock") != "on"
    }

    // -------------------------------------------------------------------------
    // Cross-driver consistency (class-wide): the remaining Vital NO-ON
    // action/scheduling setters — resetFilter, setTimer, cancelTimer — now report
    // write failures via reportWriteFailure, matching the EverestAir precedent.
    // Preconditions: setTimer needs a positive value (n<=0 routes to cancelTimer and
    // never hits the cloud); cancelTimer needs state.timerId seeded (else early-exits).
    // -------------------------------------------------------------------------

    def "resetFilter genuine write failure (inner -1) is reported, not swallowed"() {
        given:
        settings.descriptionTextEnable = false
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver.resetFilter()

        then:
        testParent.allRequests.find { it.method == "resetFilter" } != null
        testLog.errors.any { it.contains("Filter reset failed") }
    }

    def "resetFilter device-off rejection (11005000) logs one WARN, no ERROR"() {
        given:
        settings.descriptionTextEnable = false
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver.resetFilter()

        then:
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains("Filter reset failed") }
    }

    def "setTimer genuine write failure (inner -1) is reported, not swallowed"() {
        given: "a positive value so setTimer reaches the cloud (n<=0 would route to cancelTimer)"
        settings.descriptionTextEnable = false
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver.setTimer(30)

        then:
        testParent.allRequests.find { it.method == "addTimerV2" } != null
        testLog.errors.any { it.contains("Timer set failed") }
    }

    def "setTimer device-off rejection (11005000) logs one WARN, no ERROR"() {
        given:
        settings.descriptionTextEnable = false
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver.setTimer(30)

        then:
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains("Timer set failed") }
    }

    def "cancelTimer genuine write failure (inner -1) is reported, not swallowed"() {
        given: "state.timerId seeded so cancelTimer passes the no-active-timer early-exit"
        settings.descriptionTextEnable = false
        state.timerId = "t1"
        testParent.cannedResponse = TestParent.innerErrorResponse()  // inner code -1

        when:
        driver.cancelTimer()

        then:
        testParent.allRequests.find { it.method == "delTimerV2" } != null
        testLog.errors.any { it.contains("Timer cancel failed") }
    }

    def "cancelTimer device-off rejection (11005000) logs one WARN, no ERROR"() {
        given:
        settings.descriptionTextEnable = false
        state.timerId = "t1"
        testParent.cannedResponse = [
            status: 200,
            data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]
        ]

        when:
        driver.cancelTimer()

        then:
        testLog.warns.any { it.contains("BYPASS_DEVICE_IS_OFF") }
        !testLog.errors.any { it.contains("Timer cancel failed") }
    }

    // -------------------------------------------------------------------------
    // F4: updated() (Save Preferences) must preserve state.timerId across state.clear().
    // The Vital line wiped it, so cancelTimer became a silent no-op after a preferences save.
    // NON-VACUITY: removing the savedTimerId preservation in the Vital lib's updated() clears
    // state.timerId, so cancelTimer() early-exits (no delTimerV2 call), and the assertion RED.
    // -------------------------------------------------------------------------

    def "updated() preserves state.timerId so cancelTimer still fires the delTimerV2 call (F4)"() {
        given: "an active timer id is stored"
        settings.descriptionTextEnable = false
        state.timerId = "t42"

        when: "the user saves preferences, then cancels the timer"
        driver.updated()
        testParent.allRequests.clear()
        driver.cancelTimer()

        then: "the delTimerV2 cloud call was made -- the id survived the state.clear()"
        def req = testParent.allRequests.find { it.method == "delTimerV2" }
        req != null
        req.data.id == "t42"
    }

    // ---- BP25: setLightDetection (Vital200S-only setter) ----

    @Unroll
    def "BP25: setLightDetection('#input') sends lightDetectionSwitch:#expectedSwitch and emits '#expectedEvt' (BP25 regression guard)"() {
        // Pre-fix: (onOff=="on") where onOff="ON" evaluates false → wrong switch value.
        // Post-fix: toLowerCase() normalizes case → correct switch value.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setLightDetection(input)

        then: "setLightDetection sent with lightDetectionSwitch:#expectedSwitch"
        def req = testParent.allRequests.find { it.method == "setLightDetection" }
        req != null
        req.data.lightDetectionSwitch == expectedSwitch

        and: "emitted event value is lowercase '#expectedEvt'"
        lastEventValue("lightDetection") == expectedEvt

        where:
        input  | expectedSwitch | expectedEvt
        "ON"   | 1              | "on"
        "OFF"  | 0              | "off"
    }

    def "BP18: setLightDetection(null) returns silently with no API call (BP18 null-guard)"() {
        when:
        driver.setLightDetection(null)

        then:
        noExceptionThrown()
        testParent.allRequests.find { it.method == "setLightDetection" } == null
        testLog.warns.any { it.contains("setLightDetection") }
    }

    // -------------------------------------------------------------------------
    // C3 idempotency gate — setLightDetection must not re-call API when the value
    // already matches the current lightDetection attribute (Vital 200S)
    // -------------------------------------------------------------------------

    def "C3: setLightDetection with already-current value makes no hubBypass call (Vital 200S)"() {
        // Regression guard: before this fix, setLightDetection had no C3 gate, so calling
        // setLightDetection("on") when light detection was already on fired a redundant cloud
        // call on every Rule Machine evaluation.
        // This test FAILS on pre-fix code (gate absent → allRequests is non-empty)
        // and PASSES with the gate present.
        given: "lightDetection attribute is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "lightDetection", value: "on"])

        when: "setLightDetection called with the same value"
        driver.setLightDetection("on")

        then: "no setLightDetection API call was made (C3 gate suppressed it)"
        testParent.allRequests.findAll { it.method == "setLightDetection" }.isEmpty()
        noExceptionThrown()
    }

    def "C3: setLightDetection with different value does make a hubBypass call (Vital 200S)"() {
        // Confirm the gate is a state-change guard, not a complete no-op.
        given: "lightDetection attribute is 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "lightDetection", value: "off"])

        when: "setLightDetection called with 'on' (different from current)"
        driver.setLightDetection("on")

        then: "setLightDetection API call was made"
        testParent.allRequests.any { it.method == "setLightDetection" }
    }

    // -----------------------------------------------------------------------
    // BP26 + BP18: setTimer (VitalPurifierLib) — numeric coercion + null-guard
    // -----------------------------------------------------------------------

    def "BP18+BP26: setTimer(null) returns silently with no API call"() {
        // VitalPurifierLib.setTimer previously had neither requireNotNull nor safeIntArg.
        // Post-fix: requireNotNull rejects null; safeIntArg handles non-numeric strings.
        when:
        driver.setTimer(null)

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "addTimerV2" }.isEmpty()
    }

    def "BP26: setTimer('#badInput') does not throw and does not make an addTimerV2 API call (fallback=0 → cancelTimer)"() {
        // safeIntArg maps "abc" and "" to 0; true maps to 0 ("true" is not numeric).
        // 0 → n<=0 guard → cancelTimer() path; no addTimerV2 call.
        when:
        driver.setTimer(badInput)

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "addTimerV2" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setTimer('5.7') does not throw and makes an addTimerV2 API call with truncated value (5 minutes)"() {
        // safeIntArg("5.7") → 5 (truncation). 5 > 0 → addTimerV2 called with clkSec=300 (5×60).
        when:
        driver.setTimer("5.7")

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "addTimerV2" }
        req != null
        req.data.tmgEvt?.clkSec == 300
    }

    // -----------------------------------------------------------------------
    // BP25-truthy: truthy-input assertions — regression guards for canon ternary.
    // "ON" tests above prove toLowerCase() normalization.  These prove the canon
    // ternary: reverting sendEvent(canon) → sendEvent(val) would store "true" or
    // "1" verbatim, failing these assertions.
    // -----------------------------------------------------------------------

    @Unroll
    def "BP25-truthy: #driverMethod('#input') sends #payloadField:1 and emits #attr='on' (Vital 200S)"() {
        // Pre-canon: v="true"/"1"; sendEvent(value verbatim). Post-canon: canon="on"; sendEvent(value:"on").
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: attr, value: "off"])

        when:
        driver."$driverMethod"(input)

        then:
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null
        req.data[payloadField] == 1
        lastEventValue(attr) == "on"

        where:
        driverMethod   | input  | apiMethod      | payloadField        | attr
        "setChildLock" | "true" | "setChildLock" | "childLockSwitch"   | "childLock"
        "setChildLock" | "1"    | "setChildLock" | "childLockSwitch"   | "childLock"
        "setDisplay"   | "true" | "setDisplay"   | "screenSwitch"      | "display"
        "setDisplay"   | "1"    | "setDisplay"   | "screenSwitch"      | "display"
    }

    @Unroll
    def "BP25-truthy: setLightDetection('#input') sends lightDetectionSwitch:1 and emits lightDetection='on' (Vital 200S)"() {
        // setLightDetection is a Vital200S per-driver method, not in VitalPurifierLib.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setLightDetection(input)

        then:
        def req = testParent.allRequests.find { it.method == "setLightDetection" }
        req != null
        req.data.lightDetectionSwitch == 1
        lastEventValue("lightDetection") == "on"

        where:
        input << ["true", "1"]
    }

    // -------------------------------------------------------------------------
    // B1 regression guard: resetFilter() uses method name "resetFilter" (not "resetFilterLife")
    // -------------------------------------------------------------------------

    def "resetFilter() sends bypass method 'resetFilter' (B1 regression guard)"() {
        // Regression guard: pyvesync VeSyncAirBaseV2.reset_filter() sends {"method":"resetFilter"}.
        // An earlier draft of LevoitVitalPurifierLib used "resetFilterLife" (wrong name) which
        // VeSync silently rejects — the filter life counter was never actually reset.
        // This test FAILS on pre-fix code (method name is "resetFilterLife")
        // and PASSES on the corrected implementation ("resetFilter").
        // Both-ways proof: orchestrator-owned.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.resetFilter()

        then: "the bypass request was sent with method 'resetFilter' (not 'resetFilterLife')"
        def req = testParent.allRequests.find { it.method == "resetFilter" }
        req != null

        and: "no 'resetFilterLife' request was sent (wrong method name rejected by VeSync)"
        testParent.allRequests.find { it.method == "resetFilterLife" } == null

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // NIT 4: setAutoPreference string-enum guard upgraded to requireNonEmptyEnum
    // setAutoPreference(pref): the `pref` param is a user-callable string enum.
    // Empty "" slipped past the former requireNotNull guard and reached the cloud.
    // -------------------------------------------------------------------------

    def "NIT 4: setAutoPreference('') silently exits without API call (empty-string RM blank slot) (Vital 200S/VitalPurifierLib)"() {
        // Pre-fix: requireNotNull("") returned true; "" was sent as autoPreference to the cloud.
        // Post-fix: requireNonEmptyEnum("") returns false silently; no API call.
        given:
        testParent.allRequests.clear()
        int warnsBefore = testLog.warns.size()

        when:
        driver.setAutoPreference("")

        then: "no API call"
        testParent.allRequests.find { it.method == "setAutoPreference" } == null

        and: "no WARN logged (empty string is the RM blank-slot path — silent)"
        testLog.warns.size() == warnsBefore

        and: "no exception thrown"
        noExceptionThrown()
    }

    def "NIT 4: setAutoPreference(null) still warns (null path unchanged) (Vital 200S/VitalPurifierLib)"() {
        // Null path must still warn — regression guard on the existing BP18 behavior.
        given:
        testParent.allRequests.clear()

        when:
        driver.setAutoPreference(null)

        then: "WARN logged for null"
        testLog.warns.any { it.toLowerCase().contains("setautopreference") }

        and: "no API call"
        testParent.allRequests.find { it.method == "setAutoPreference" } == null
    }

    // -------------------------------------------------------------------------
    // BP24: setMode SHOULD-ON — mode change from off-state turns the device on
    // (v2.9: Vital line previously skipped-when-off; pyvesync VeSyncAirBaseV2.set_mode
    //  has no power gate, so the skip was a deviation. Now auto-on like speed setters.)
    // -------------------------------------------------------------------------

    @Unroll
    def "BP24: setMode('#mode') from off-state turns the device on and sends the mode command (Vital)"() {
        // NON-VACUITY: pre-fix setMode short-circuited (`return false`) when the device was off,
        // so NO setSwitch powerSwitch=1 was sent. Reverting to the skip-when-off body makes the
        // first assertion go RED (no on() call fires).
        given: "device is off, turningOn flag clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove('turningOn')
        state.speed = "low"
        testParent.allRequests.clear()

        when: "setMode('#mode') is called on an off device"
        driver.setMode(mode)

        then: "on() fired — setSwitch with powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the mode command was sent (#apiMethod)"
        testParent.allRequests.find { it.method == apiMethod } != null

        where:
        mode     | apiMethod
        "auto"   | "setPurifierMode"
        "sleep"  | "setPurifierMode"
        "pet"    | "setPurifierMode"
        "manual" | "setLevel"
    }

    def "BP24: invalid setMode('badvalue') from off-state does NOT auto-on (validate-before-on, Vital)"() {
        // NON-VACUITY: setMode validates the mode BEFORE calling ensureSwitchOn(). If the
        // validate/auto-on order were inverted (ensureSwitchOn before the enum check), an
        // invalid mode from Rule Machine would wake an off device — making the first
        // assertion go RED (a setSwitch powerSwitch=1 would fire).
        given: "device is off, turningOn flag clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove('turningOn')
        testParent.allRequests.clear()

        when: "setMode is called with an invalid mode value on an off device"
        driver.setMode("badvalue")

        then: "no on() fired — no setSwitch powerSwitch=1 was sent (validation rejected before auto-on)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no mode command was sent"
        testParent.allRequests.find { it.method == "setPurifierMode" } == null
        testParent.allRequests.find { it.method == "setLevel" } == null
    }

    // -------------------------------------------------------------------------
    // BP25: setMode is case-insensitive (uppercase must not silently no-op)
    // -------------------------------------------------------------------------

    def "BP25: setMode('AUTO') is normalized and sends setPurifierMode workMode='auto' (Vital)"() {
        // NON-VACUITY: pre-fix `mode in ["auto","sleep","pet"]` compared raw "AUTO" → no match →
        // fell through to the unknown-mode error and sent nothing. Removing the toLowerCase()
        // normalization makes the setPurifierMode assertion go RED.
        given: "device is on so on() noise is isolated out"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.remove('turningOn')
        testParent.allRequests.clear()

        when: "setMode('AUTO') is called (uppercase)"
        driver.setMode("AUTO")

        then: "setPurifierMode sent with normalized workMode='auto'"
        def req = testParent.allRequests.find { it.method == "setPurifierMode" }
        req != null
        req.data.workMode == "auto"

        and: "no unknown-mode error was logged"
        !testLog.errors.any { it.toLowerCase().contains("unknown mode") }
    }

    // -------------------------------------------------------------------------
    // A refusal carried only in the outer bypassV2 code (data.code non-zero, result null) on the
    // self-fetch status read. The read has no else branch after httpOk, so httpOk itself must
    // report it: exactly one ERROR + one record from httpOk, and no "No status returned" line
    // (httpOk returns false, so the status-parse branch never runs).
    // -------------------------------------------------------------------------

    def "update() self-fetch refused in the outer code (result null) logs exactly one ERROR and one record"() {
        given:
        state.remove("errorHistory")
        testParent.requestResponses = [[status: 200, data: [code: -11300030, msg: "device offline", result: null, traceId: "t"]]]

        when:
        driver.update()

        then: "the status read was attempted"
        testParent.allRequests*.method == ["getPurifierStatus"]

        and: "one ERROR naming the outer code; no msg text, no 'No status returned' second line"
        testLog.errors*.toString() == ["HTTP 200, outer code -11300030"]

        and: "one diagnostics record from httpOk"
        def recs = ((state.errorHistory ?: [:]) as Map).values().flatten()
        recs.size() == 1
        recs[0].msg.toString() == "HTTP 200, outer code -11300030"
        recs[0].ctx?.method == "httpOk"
    }

    def "update() self-fetch outer-code refusal during a known network outage is DEBUG only (BP22)"() {
        given:
        settings.debugOutput = true
        state.remove("errorHistory")
        testParent.networkUnreachable = true
        testParent.requestResponses = [[status: 200, data: [code: -11300030, result: null, traceId: "t"]]]

        when:
        driver.update()

        then:
        testLog.errors.isEmpty()
        ((state.errorHistory ?: [:]) as Map).values().flatten().isEmpty()
        testLog.debugs.any { it.contains("outer code -11300030") && it.contains("known network outage") }
    }

    // BP30 cross-slot (shared LevoitVitalPurifier lib): a speed write also sets manual mode and a
    // mode change sets the speed the purifier runs at, so within the 2 s dedup window a command
    // repeated after a different one in between is a change, not a duplicate.
    private List<String> vitalWrites() {
        testParent.allRequests.findAll { it.method in ["setLevel", "setPurifierMode"] }.collect {
            it.method == "setLevel" ? "speed:${it.data.manualSpeedLevel}" : "mode:${it.data.workMode}"
        }
    }

    def "#seq within the dedup window sends #expected"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.speed = "low"; state.mode = "manual"
        testParent.allRequests.clear()

        when:
        seq.each { cmd ->
            if (cmd.startsWith("level")) driver.setLevel(cmd.substring(5) as Integer)
            else if (cmd in ["low", "medium", "high", "max"]) driver.setSpeed(cmd)
            else driver.setMode(cmd)
        }

        then:
        vitalWrites() == expected

        where: "Vital 200S fan levels: low 2, high 4 (level 1 is the setLevel(25) band)"
        seq                              | expected
        ["low", "auto", "low"]           | ["speed:2", "mode:auto", "speed:2"]
        ["auto", "low", "auto"]          | ["mode:auto", "speed:2", "mode:auto"]
        ["level25", "auto", "level25"]   | ["speed:1", "mode:auto", "speed:1"]
        ["high", "level25", "high"]      | ["speed:4", "speed:1", "speed:4"]
        ["low", "low"]                   | ["speed:2"]
        ["auto", "auto"]                 | ["mode:auto"]
    }

    // A poll in sleep mode leaves state.speed "sleep", which is not a manual speed: a manual mode
    // write must not keep the "speed" slot on it, or a setSpeed("sleep") right after is dropped.
    def "setSpeed('sleep') -> (poll: speed sleep) -> setMode('manual') -> setSpeed('sleep') sends the second sleep write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        testParent.allRequests.clear()

        when:
        driver.setSpeed("sleep")
        state.speed = "sleep"
        driver.setMode("manual")
        driver.setSpeed("sleep")

        then:
        testParent.allRequests.findAll { it.method == "setPurifierMode" }*.data*.workMode == ["sleep", "sleep"]
        lastEventValue("mode") == "sleep"
    }

    def "setMode('sleep') then setSpeed('sleep') reports speed on although the mode write is a storm duplicate"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        driver.setMode("sleep")
        testParent.allRequests.clear()
        int speedEventsBefore = testDevice.allEvents("speed").size()

        when:
        driver.setSpeed("sleep")

        then:
        !testParent.allRequests.any { it.method == "setPurifierMode" }
        testDevice.allEvents("speed").size() == speedEventsBefore + 1
        lastEventValue("speed") == "on"
    }

    def "setSpeed returns true on success and for a repeated identical write, false for a refused write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setSpeed("medium")
        def dup = driver.setSpeed("medium")
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setSpeed("high")

        then:
        first == true
        dup == true
        refused == false
    }

    def "setMode returns true for a storm duplicate and false for a refused write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setMode("auto")
        def dup = driver.setMode("auto")
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setMode("sleep")

        then:
        first == true
        dup == true
        refused == false
    }
}
