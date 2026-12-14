package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitEverestAir.groovy (Levoit EverestAir Air Purifier).
 *
 * Covers:
 *   Bug Pattern #1  -- 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  -- envelope peel handles single-wrap and double-wrap (defensive)
 *   Bug Pattern #6  -- fan speed 0 when device off (fanSpeedLevel=255 mapped to 0)
 *   Bug Pattern #12 -- pref-seed fires on null, preserves false, fires once
 *   Happy path      -- full applyStatus from canonical fixture emits expected events
 *
 *   Switch payload    -- on() produces setSwitch {powerSwitch:1, switchIdx:0}
 *                     -- NOT {switch:'on', id:0} (VeSyncAirBypass Core line difference)
 *   Mode write-path   -- setMode("auto")  sends setPurifierMode {workMode:'auto'}
 *                     -- setMode("sleep") sends setPurifierMode {workMode:'sleep'}
 *                     -- setMode("turbo") sends setPurifierMode {workMode:'turbo'}
 *                     -- setMode("manual") delegates to setLevel NOT setPurifierMode
 *                     -- field name is 'workMode' NOT 'mode' (Core line)
 *   TURBO mode        -- first-of-kind: handled via setPurifierMode (not separate toggle)
 *                     -- wire value "turbo" passes through 1:1 to attribute
 *   Fan speed         -- setFanSpeed(N) sends setLevel {levelIdx:0, manualSpeedLevel:N, levelType:'wind'}
 *                     -- NOT setLevel {level, id, type} (Core line VeSyncAirBypass)
 *                     -- range 1-3 (fan_levels=[1,2,3]); clamp enforced; sets mode=manual
 *   Fan speed off     -- fanSpeedLevel=255 in response maps to 0 (device off)
 *   AQ sensors        -- AQLevel, PM25, PM1, PM10, AQPercent parsed
 *   Filter life       -- filterLifePercent parsed
 *   Display           -- setDisplay sends {screenSwitch:1/0}
 *   Child lock        -- setChildLock sends {childLockSwitch:1/0}
 *   Light detection   -- setLightDetection sends {lightDetectionSwitch:1/0}
 *                     -- lightDetection attr = feature enabled/disabled
 *                     -- lightDetected attr = ambient light currently sensed
 *   Vent angle        -- fanRotateAngle passive read -> ventAngle attribute
 *                     -- no setVentAngle command (no write path in pyvesync)
 *   Reset filter      -- resetFilter() sends resetFilter {}
 *   Timer set/cancel  -- setTimer(3600,"off") sends addTimerV2 with V2 payload shape
 *                        {enabled, startAct:[{type:"powerSwitch", act:0}], tmgEvt:{clkSec:N}};
 *                        action "on" → act:1; secs<=0 routes to cancelTimer;
 *                        null seconds rejected (BP18); cancelTimer sends delTimerV2
 *                        with {id, subDeviceNo:0}; no-op when no timerId in state.
 *                        Regression guard: Tower Fan API names (setTimer/clearTimer) must NOT appear.
 *   BP18              -- setDisplay/setChildLock/setLightDetection(null) rejected with logWarn
 *                        (requireNotNull added as part of BP25 fix sweep)
 *   Bug Pattern #25   -- setDisplay/setChildLock/setLightDetection('ON') uppercase sends correct
 *                        integer payload (1 not 0) and emits lowercase event value;
 *                        truthy inputs ('true','1') canonicalized to 'on' (not stored verbatim)
 */
class LevoitEverestAirSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitEverestAir.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature (REQUIRED for all children)
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_canonical as Map
        def status = [code: 0, result: deviceData]

        when:
        def result = driver.update(status, null)

        then:
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is also callable"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_canonical as Map
        def status = [code: 0, result: deviceData]

        when:
        def result = driver.update(status)

        then:
        result == true
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #3: envelope peel
    // -------------------------------------------------------------------------

    def "applyStatus handles single-wrapped response (Bug Pattern #3)"() {
        given:
        def deviceData = [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                          manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 1,
                          PM25: 5, screenState: 1, fanRotateAngle: 90]
        def status = [code: 0, result: deviceData]

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch")    == "on"
        lastEventValue("mode")      == "auto"
        lastEventValue("fanSpeed")  == 2
        lastEventValue("ventAngle") == 90
        noExceptionThrown()
    }

    def "applyStatus syncs state.lastSwitchSet so toggle honors an external power change"() {
        // toggle() prefers state.lastSwitchSet (read-after-write mirror). A device turned off
        // externally (VeSync app / physical button / Alexa) is seen only by the poll; without
        // syncing the mirror on poll, toggle() keeps preferring the stale "on" and inverts the wrong
        // way. Discriminating: pre-fix (raw ternary emit) state.lastSwitchSet stays "on".
        given: "state.lastSwitchSet is a stale 'on' from a prior local write; device now off externally"
        state.lastSwitchSet = "on"
        def status = [code: 0, result: [powerSwitch: 0, workMode: "manual", fanSpeedLevel: 255]]

        when: "a poll reflects the external off"
        driver.applyStatus(status)

        then: "the switch attribute reads off AND the toggle mirror is synced off"
        lastEventValue("switch") == "off"
        state.lastSwitchSet == "off"
    }

    def "applyStatus handles double-wrapped response defensively (Bug Pattern #3)"() {
        given:
        def deviceData = [powerSwitch: 1, workMode: "turbo", fanSpeedLevel: 3,
                          manualSpeedLevel: 3, childLockSwitch: 0, AQLevel: 4,
                          PM25: 78, screenState: 1, fanRotateAngle: 0]
        def status = [code: 0, result: [code: 0, result: deviceData]]

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "on"
        lastEventValue("mode")   == "turbo"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #6: fan speed 0 when device off (fanSpeedLevel=255 maps to 0)
    // -------------------------------------------------------------------------

    def "applyStatus maps fanSpeedLevel=255 to 0 when device off (Bug Pattern #6)"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_off as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")   == "off"
        (fixture.responses.device_off as Map).fanSpeedLevel == 255  // confirm fixture has 255
        lastEventValue("fanSpeed") == 0                              // driver maps 255 -> 0
    }

    def "applyStatus off-state with manualSpeedLevel fallback clamps fanSpeed to 0 (Bug Pattern #6)"() {
        given: "device off, fanSpeedLevel ABSENT (not the 255 sentinel) + retained manualSpeedLevel=3"
        // NON-VACUOUS clampOffLevel guard: the 255-sentinel test above maps 255->0 BEFORE the clamp,
        // so it passes with or without clampOffLevel. This exercises the manualSpeedLevel fallback
        // branch (fanSpeedLevel absent), where fanSpeedRaw=3 and ONLY clampOffLevel forces it to 0.
        // Goes RED if clampOffLevel is reverted (would emit fanSpeed=3 on an off device).
        def deviceData = [powerSwitch: 0, workMode: "manual", manualSpeedLevel: 3,
                          childLockSwitch: 0, AQLevel: 1, PM25: 5, screenState: 0, fanRotateAngle: 0]

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")   == "off"
        lastEventValue("fanSpeed") == 0    // depends on clampOffLevel, NOT the 255 mapping
        lastEventValue("info")?.contains("Fan: 0")
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires once when descriptionTextEnable is null (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = null
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 1,
                                        PM25: 5, screenState: 1, fanRotateAngle: 90]]
        when:
        driver.applyStatus(status)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does not overwrite descriptionTextEnable=false (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = false
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 1,
                                        PM25: 5, screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" } == null
        state.prefsSeeded == true
    }

    def "pref-seed fires only once (state.prefsSeeded gate)"() {
        given:
        state.prefsSeeded = true
        settings.descriptionTextEnable = null
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 1,
                                        PM25: 5, screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" } == null
    }

    // -------------------------------------------------------------------------
    // Happy path: canonical fixture
    // -------------------------------------------------------------------------

    def "applyStatus canonical fixture emits all expected events"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")          == "on"
        lastEventValue("mode")            == "auto"
        lastEventValue("fanSpeed")        == 2
        lastEventValue("airQualityIndex") == 1
        lastEventValue("pm25")            == 5
        lastEventValue("pm1")             == 3
        lastEventValue("pm10")            == 8
        lastEventValue("aqPercent")       == 95
        lastEventValue("filterLife")      == 87
        lastEventValue("displayOn")       == "on"
        lastEventValue("childLock")       == "off"
        lastEventValue("lightDetection")  == "on"
        lastEventValue("lightDetected")   == "no"
        lastEventValue("ventAngle")       == 90
    }

    // -------------------------------------------------------------------------
    // AirQuality capability coherence (v2.10): the standard `airQuality` attribute
    // must be EMITTED as a US-AQI (0-500) DERIVED FROM PM2.5 via the shared
    // LevoitChildBase.usAqiFromPm25 helper — same semantics as the Core purifiers.
    // (Was declared-but-dead — only the Levoit 1-4 airQualityIndex was emitted.)
    // NON-VACUITY: deleting the `device.sendEvent(name:"airQuality", ...)` line in
    // applyStatus makes airQuality null and these assertions go RED.
    // Expected value: PM2.5=40 -> EPA band 35.5-55.4 -> US-AQI 112 (computed via the ladder).
    // -------------------------------------------------------------------------

    def "applyStatus emits airQuality as a US-AQI derived from PM2.5 (dead-capability fix, v2.10)"() {
        given: "a response carrying PM2.5=40 (US-AQI 112) and a separate AQLevel=3"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 3,
                                        PM25: 40, screenState: 1, fanRotateAngle: 0]]

        when:
        driver.applyStatus(status)

        then: "airQuality is the PM2.5-derived US-AQI (NOT the 1-4 AQLevel), matching the Core line"
        lastEventValue("airQuality") != null
        (lastEventValue("airQuality") as BigDecimal) == 112

        and: "airQualityIndex remains the Levoit 1-4 categorical level (separate attribute)"
        lastEventValue("airQualityIndex") == 3
    }

    def "applyStatus emits no airQuality event when PM2.5 absent from response"() {
        given: "response without PM25 (airQuality is gated on PM2.5, like the Core line)"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 3,
                                        screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        testDevice.events.findAll { it.name == "airQuality" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // TURBO mode — first-of-kind in this codebase
    // -------------------------------------------------------------------------

    def "applyStatus turbo fixture emits mode=turbo (Bug Pattern #9 guard: attribute value 1:1)"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_on_turbo_mode as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("mode")    == "turbo"
        lastEventValue("switch")  == "on"
        lastEventValue("fanSpeed") == 3
    }

    def "setMode('turbo') sends setPurifierMode {workMode:'turbo'} (first-of-kind convention)"() {
        when:
        driver.setMode("turbo")

        then:
        def call = testParent.allRequests.find { it.method == "setPurifierMode" }
        call != null
        call.data.workMode == "turbo"
        // turbo is handled via setPurifierMode (same path as auto/sleep), NOT a separate toggle
        testParent.allRequests.findAll { it.method == "setPurifierMode" }.size() == 1
    }

    def "setMode('turbo') does NOT use a separate toggle method"() {
        // Confirms the convention: turbo-as-mode uses setPurifierMode, not a hypothetical
        // setTurbo / turn_on_turbo command. This test documents the deliberate design choice.
        when:
        driver.setMode("turbo")

        then:
        testParent.allRequests.find { it.method == "setTurbo" }       == null
        testParent.allRequests.find { it.method == "turnOnTurbo" }    == null
        testParent.allRequests.find { it.method == "setPurifierMode" } != null
    }

    // -------------------------------------------------------------------------
    // Switch payload: {powerSwitch, switchIdx} NOT {switch:'on', id}
    // -------------------------------------------------------------------------

    def "on() sends setSwitch {powerSwitch:1, switchIdx:0} (NOT Core line {switch:'on', id:0})"() {
        when:
        driver.on()

        then:
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call != null
        call.data.powerSwitch == 1
        call.data.switchIdx   == 0
        !call.data.containsKey("switch")
        !call.data.containsKey("id")
    }

    def "off() sends setSwitch {powerSwitch:0, switchIdx:0}"() {
        when:
        driver.off()

        then:
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call.data.powerSwitch == 0
        call.data.switchIdx   == 0
    }

    // -------------------------------------------------------------------------
    // on()/off() power-write failures now route through
    // reportWriteError so they participate in the BP22 child-side network-outage
    // dedup instead of a bare logError + recordError. Discriminating both-ways:
    //   - known outage  => a single DEBUG, no ERROR, no diagnostics record.
    //     Pre-fix (raw logError "Power on failed" + recordError) this goes RED —
    //     the write-fail branch logged an ERROR despite the known outage.
    //   - no outage     => genuine failure still surfaces as ERROR (proves the fix
    //     did not simply silence the branch).
    // -------------------------------------------------------------------------

    def "on() power-write failure during a known outage is DEBUG-suppressed, not ERROR/recorded (BP22)"() {
        given: "parent reports a known outage; cloud returns an inner -1 (genuine write failure)"
        settings.descriptionTextEnable = false
        settings.debugOutput = true   // logDebug is debugOutput-gated; enable so the suppression DEBUG is captured
        testParent.networkUnreachable = true
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.on()

        then: "the setSwitch power-on write was attempted"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the failure is DEBUG-suppressed (BP22), not ERROR spam"
        testLog.debugs.any { it.contains("Power on failed") && it.contains("BP22") }
        !testLog.errors.any { it.contains("Power on failed") }

        and: "no diagnostics ring-buffer record was written (recordError skipped)"
        (state.errorHistory == null) || (state.errorHistory.isEmpty())
    }

    def "on() power-write failure with NO outage still logs ERROR (BP22 negative / both-ways)"() {
        given: "no outage; cloud returns an inner -1 (genuine write failure)"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        testParent.networkUnreachable = false
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.on()

        then: "the genuine failure surfaces as an ERROR (not suppressed)"
        testLog.errors.any { it.contains("Power on failed") }
    }

    // -------------------------------------------------------------------------
    // Mode write-path: setPurifierMode {workMode: str}
    // -------------------------------------------------------------------------

    def "setMode('auto') sends setPurifierMode {workMode:'auto'}"() {
        when:
        driver.setMode("auto")

        then:
        def call = testParent.allRequests.find { it.method == "setPurifierMode" }
        call != null
        call.data.workMode == "auto"
        !call.data.containsKey("mode")  // NOT Core line 'mode' field
    }

    def "setMode('sleep') sends setPurifierMode {workMode:'sleep'}"() {
        when:
        driver.setMode("sleep")

        then:
        def call = testParent.allRequests.find { it.method == "setPurifierMode" }
        call != null
        call.data.workMode == "sleep"
    }

    def "setMode('manual') delegates to setLevel (NOT setPurifierMode) per pyvesync behavior"() {
        when:
        driver.setMode("manual")

        then:
        // Manual mode is established via setLevel (fan speed), NOT setPurifierMode
        testParent.allRequests.find { it.method == "setPurifierMode" } == null
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.levelType == "wind"
    }

    def "setMode with invalid mode logs error and does not call API"() {
        when:
        driver.setMode("pet")  // not in EverestAir modes (Vital line only)

        then:
        testParent.allRequests.find { it.method == "setPurifierMode" } == null
        testParent.allRequests.find { it.method == "setLevel" }         == null
    }

    // -------------------------------------------------------------------------
    // BP24 SHOULD-ON: setMode from off-state turns the device on (v2.9).
    // NON-VACUITY: deleting the ensureSwitchOn() line in setMode makes the
    // on() assertion go RED for the non-manual path. (The manual path's auto-on
    // comes from setFanSpeed's own ensureSwitchOn, so this guards the auto path.)
    // -------------------------------------------------------------------------

    @Unroll
    def "BP24: setMode('#mode') from off-state turns the device on (EverestAir)"() {
        given: "device is off, turningOn flag clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        state.lastFanSpeed = 1
        testParent.allRequests.clear()

        when: "setMode('#mode') is called on an off device"
        driver.setMode(mode)

        then: "on() fired — setSwitch with powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the expected command was sent (#apiMethod)"
        testParent.allRequests.find { it.method == apiMethod } != null

        where:
        mode     | apiMethod
        "auto"   | "setPurifierMode"
        "sleep"  | "setPurifierMode"
        "turbo"  | "setPurifierMode"
        "manual" | "setLevel"
    }

    def "BP24: invalid mode on an off device does NOT auto-power it on (validate-before-on)"() {
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when: "an invalid mode is sent"
        driver.setMode("pet")

        then: "no on() fired (validation rejected before ensureSwitchOn)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null
    }

    // -------------------------------------------------------------------------
    // Fan speed: setLevel {levelIdx:0, manualSpeedLevel:N, levelType:'wind'}
    // Range 1-3; sets mode=manual
    // -------------------------------------------------------------------------

    def "setFanSpeed(2) sends setLevel {levelIdx:0, manualSpeedLevel:2, levelType:'wind'}"() {
        when:
        driver.setFanSpeed(2)

        then:
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.levelIdx         == 0
        call.data.manualSpeedLevel == 2
        call.data.levelType        == "wind"
        !call.data.containsKey("level")  // NOT Core line 'level' field
        !call.data.containsKey("id")     // NOT Core line 'id' field
        !call.data.containsKey("type")   // NOT Core line 'type' field
    }

    def "setFanSpeed(2) emits fanSpeed=2 and mode=manual events"() {
        when:
        driver.setFanSpeed(2)

        then:
        lastEventValue("fanSpeed") == 2
        lastEventValue("mode")     == "manual"
    }

    def "setFanSpeed clamps to 1-3 range (fan_levels=[1,2,3] per device_map.py)"() {
        when:
        driver.setFanSpeed(0)   // below min -> 1
        driver.setFanSpeed(9)   // above max -> 3

        then:
        def calls = testParent.allRequests.findAll { it.method == "setLevel" }
        calls[0].data.manualSpeedLevel == 1
        calls[1].data.manualSpeedLevel == 3
    }

    // -------------------------------------------------------------------------
    // Display and child lock
    // -------------------------------------------------------------------------

    def "setDisplay('on') sends setDisplay {screenSwitch:1}"() {
        when:
        driver.setDisplay("on")

        then:
        def call = testParent.allRequests.find { it.method == "setDisplay" }
        call != null
        call.data.screenSwitch == 1
    }

    def "setDisplay('off') sends setDisplay {screenSwitch:0}"() {
        when:
        driver.setDisplay("off")

        then:
        def call = testParent.allRequests.find { it.method == "setDisplay" }
        call != null
        call.data.screenSwitch == 0
    }

    def "setChildLock('on') sends setChildLock {childLockSwitch:1}"() {
        when:
        driver.setChildLock("on")

        then:
        def call = testParent.allRequests.find { it.method == "setChildLock" }
        call != null
        call.data.childLockSwitch == 1
    }

    // -------------------------------------------------------------------------
    // Light detection (LIGHT_DETECT feature — first-of-kind in V2 purifier drivers)
    // -------------------------------------------------------------------------

    def "setLightDetection('on') sends setLightDetection {lightDetectionSwitch:1}"() {
        when:
        driver.setLightDetection("on")

        then:
        def call = testParent.allRequests.find { it.method == "setLightDetection" }
        call != null
        call.data.lightDetectionSwitch == 1
    }

    def "setLightDetection('off') sends setLightDetection {lightDetectionSwitch:0}"() {
        when:
        driver.setLightDetection("off")

        then:
        def call = testParent.allRequests.find { it.method == "setLightDetection" }
        call != null
        call.data.lightDetectionSwitch == 0
    }

    def "applyStatus lightDetectionSwitch=1 emits lightDetection=on"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 1,
                                        manualSpeedLevel: 1, AQLevel: 1, PM25: 3,
                                        screenState: 0, fanRotateAngle: 0,
                                        lightDetectionSwitch: 1, environmentLightState: 0]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("lightDetection") == "on"
        lastEventValue("lightDetected")  == "no"
    }

    def "applyStatus environmentLightState=1 emits lightDetected=yes"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_light_detect_active as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("lightDetection") == "on"
        lastEventValue("lightDetected")  == "yes"
    }

    def "applyStatus lightDetectionSwitch=0 emits lightDetection=off"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, AQLevel: 1, PM25: 5,
                                        screenState: 1, fanRotateAngle: 90,
                                        lightDetectionSwitch: 0, environmentLightState: 0]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("lightDetection") == "off"
    }

    def "applyStatus emits no lightDetection event when lightDetectionSwitch absent"() {
        given: "response without lightDetectionSwitch field"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, AQLevel: 1, PM25: 5,
                                        screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        testDevice.events.findAll { it.name == "lightDetection" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Vent angle (VENT_ANGLE feature — passive read, no write path in pyvesync)
    // -------------------------------------------------------------------------

    def "applyStatus fanRotateAngle=90 emits ventAngle=90"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("ventAngle") == 90
    }

    def "applyStatus fanRotateAngle=135 emits ventAngle=135 (varied angle fixture)"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_vent_angle_varied as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("ventAngle") == 135
    }

    def "applyStatus emits no ventAngle event when fanRotateAngle absent from response"() {
        given: "response without fanRotateAngle field"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, AQLevel: 1, PM25: 5,
                                        screenState: 1]]
        when:
        driver.applyStatus(status)

        then:
        testDevice.events.findAll { it.name == "ventAngle" }.isEmpty()
    }

    def "driver has no setVentAngle command (vent angle is passive read-only in pyvesync)"() {
        // Confirms the design decision: no write path for fan rotation exists in pyvesync.
        // If firmware adds a setter, add setVentAngle in a patch release.
        when:
        driver.setVentAngle(90)

        then:
        thrown(MissingMethodException)
    }

    // -------------------------------------------------------------------------
    // Reset filter
    // -------------------------------------------------------------------------

    def "resetFilter() sends resetFilter {} and emits filterLife=100"() {
        when:
        driver.resetFilter()

        then:
        def call = testParent.allRequests.find { it.method == "resetFilter" }
        call != null
        lastEventValue("filterLife") == 100
    }

    // -------------------------------------------------------------------------
    // No nightlight (EverestAir has no nightlight feature in pyvesync device_map.py)
    // -------------------------------------------------------------------------

    def "driver has no setNightlightMode command (EverestAir lacks NIGHTLIGHT feature flag)"() {
        when:
        driver.setNightlightMode("on")

        then:
        thrown(MissingMethodException)
    }

    // -------------------------------------------------------------------------
    // Poor AQ path
    // -------------------------------------------------------------------------

    def "applyStatus poor AQ fixture emits AQLevel=4 and PM25=95"() {
        given:
        def fixture = loadYamlFixture("LAP-EL551S-WUS.yaml")
        def deviceData = fixture.responses.device_poor_aq as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("airQualityIndex") == 4
        lastEventValue("pm25")            == 95
        lastEventValue("mode")            == "turbo"
    }

    // -------------------------------------------------------------------------
    // Filter life and timer
    // -------------------------------------------------------------------------

    def "applyStatus emits filterLife from filterLifePercent field"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, AQLevel: 1, PM25: 5,
                                        screenState: 1, fanRotateAngle: 0,
                                        filterLifePercent: 72]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("filterLife") == 72
    }

    // -------------------------------------------------------------------------
    // Timer set and cancel — EverestAir is VeSyncAirBaseV2, uses addTimerV2 / delTimerV2
    // NOT setTimer / clearTimer (Tower Fan / Core line shape).
    // Payload shape (set): {enabled:true, startAct:[{type:"powerSwitch", act:0|1}], tmgEvt:{clkSec:<seconds>}}
    // Payload shape (cancel): {id: <timerId>, subDeviceNo: 0}
    // -------------------------------------------------------------------------

    def "setTimer(3600, 'off') sends addTimerV2 with V2 payload shape (NOT Tower Fan setTimer)"() {
        // Regression guard: before this fix, setTimer sent 'setTimer' + {action, total} — Tower Fan
        // shape — which VeSyncAirBaseV2 firmware silently rejects. Must now be addTimerV2.
        when:
        driver.setTimer(3600, "off")

        then: "addTimerV2 request was sent (not the old Tower Fan 'setTimer' API name)"
        def req = testParent.allRequests.find { it.method == "addTimerV2" }
        req != null

        and: "payload matches PurifierV2TimerPayloadData shape"
        req.data.enabled == true
        req.data.startAct instanceof List
        req.data.startAct[0].type == "powerSwitch"
        req.data.startAct[0].act == 0             // "off" action → act:0
        req.data.tmgEvt instanceof Map
        req.data.tmgEvt.clkSec == 3600

        and: "Tower Fan payload fields are absent"
        !req.data.containsKey("action")
        !req.data.containsKey("total")

        and: "Tower Fan API name was NOT used"
        testParent.allRequests.find { it.method == "setTimer" } == null
    }

    def "setTimer(60, 'on') sends addTimerV2 with act:1 (power-on action)"() {
        when:
        driver.setTimer(60, "on")

        then:
        def req = testParent.allRequests.find { it.method == "addTimerV2" }
        req != null
        req.data.startAct[0].act == 1             // "on" action → act:1
        req.data.tmgEvt.clkSec == 60
    }

    def "setTimer(0, 'off') routes to cancelTimer (secs <= 0 short-circuit)"() {
        given: "a timer id is stored in state so cancelTimer can be observed"
        state.timerId = 99

        when:
        driver.setTimer(0, "off")

        then: "delTimerV2 API call was made (not addTimerV2)"
        testParent.allRequests.find { it.method == "delTimerV2" } != null
        testParent.allRequests.find { it.method == "addTimerV2" } == null
    }

    def "setTimer(null, 'off') is rejected with logWarn and no API call (BP18)"() {
        when:
        driver.setTimer(null, "off")

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "addTimerV2" }.isEmpty()
        testParent.allRequests.findAll { it.method == "setTimer" }.isEmpty()   // guard: old API name also absent
    }

    def "cancelTimer with state.timerId set sends delTimerV2 with {id, subDeviceNo:0} and removes state.timerId"() {
        // Regression guard: before fix, cancelTimer sent 'clearTimer' + {id} — Tower Fan shape.
        // Must now be delTimerV2 + {id, subDeviceNo: 0}.
        given: "a timer id is stored in state"
        state.timerId = 42

        when:
        driver.cancelTimer()

        then: "delTimerV2 was called (not the old Tower Fan 'clearTimer' API name)"
        def req = testParent.allRequests.find { it.method == "delTimerV2" }
        req != null

        and: "payload contains id and subDeviceNo:0"
        req.data.id == 42
        req.data.subDeviceNo == 0

        and: "Tower Fan API name was NOT used"
        testParent.allRequests.find { it.method == "clearTimer" } == null
    }

    // -------------------------------------------------------------------------
    // F4: updated() (Save Preferences) must preserve state.timerId across state.clear().
    // EverestAir wiped it, so cancelTimer became a silent no-op after a preferences save.
    // NON-VACUITY: removing the savedTimerId preservation in updated() clears state.timerId,
    // so cancelTimer() early-exits (no delTimerV2 call), and the assertion goes RED.
    // -------------------------------------------------------------------------

    def "updated() preserves state.timerId so cancelTimer still fires the delTimerV2 call (F4)"() {
        given: "an active timer id is stored"
        settings.descriptionTextEnable = false
        state.timerId = 42

        when: "the user saves preferences, then cancels the timer"
        driver.updated()
        testParent.allRequests.clear()
        driver.cancelTimer()

        then: "the delTimerV2 cloud call was made -- the id survived the state.clear()"
        def req = testParent.allRequests.find { it.method == "delTimerV2" }
        req != null
        req.data.id == 42
    }

    def "cancelTimer with no state.timerId is a no-op (no API call)"() {
        given: "no timer id in state"
        assert state.timerId == null

        when:
        driver.cancelTimer()

        then: "no delTimerV2 API call was made"
        testParent.allRequests.findAll { it.method == "delTimerV2" }.isEmpty()
        testParent.allRequests.findAll { it.method == "clearTimer" }.isEmpty()
        noExceptionThrown()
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

    @Unroll
    def "#setter(null) does not throw and emits a WARN log (BP18 — EverestAir requireNotNull added)"() {
        // Before the BP25 fix, EverestAir's setDisplay lacked requireNotNull entirely.
        // The BP25 fix adds requireNotNull as the first guard (before the BP25 toLowerCase fix).
        when:
        driver."$setter"(null)
        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == apiMethod }.isEmpty()
        testLog.warns.any { it.contains(setter) || it.contains("null") }

        where:
        setter              | apiMethod
        "setDisplay"        | "setDisplay"
        "setChildLock"      | "setChildLock"
        "setLightDetection" | "setLightDetection"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #25: case-sensitivity — uppercase "ON"/"OFF" input inverts payload
    // setDisplay and setChildLock have a C3 gate (added below); setLightDetection also
    // has a C3 gate. Test shape: seed current attribute != input so the gate does not
    // suppress; then verify payload carries the correct integer value and event is lowercase.
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25: #setter('#input') sends #field:#payloadVal and emits #attr='#expectedVal'"() {
        // Pre-fix: ("ON" == "on") is false → wrong integer payload (inverted value).
        // Post-fix: toLowerCase() normalizes uppercase → correct integer payload.
        when:
        driver."$setter"(input)

        then: "API call was made"
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null

        and: "payload carries the correct integer value (not inverted)"
        req.data[field] == payloadVal

        and: "emitted event value is lowercase"
        lastEventValue(attr) == expectedVal

        where:
        setter              | apiMethod           | input | field                  | payloadVal | attr             | expectedVal
        "setDisplay"        | "setDisplay"        | "ON"  | "screenSwitch"         | 1          | "displayOn"      | "on"
        "setDisplay"        | "setDisplay"        | "OFF" | "screenSwitch"         | 0          | "displayOn"      | "off"
        "setChildLock"      | "setChildLock"      | "ON"  | "childLockSwitch"      | 1          | "childLock"      | "on"
        "setLightDetection" | "setLightDetection" | "ON"  | "lightDetectionSwitch" | 1          | "lightDetection" | "on"
        "setLightDetection" | "setLightDetection" | "OFF" | "lightDetectionSwitch" | 0          | "lightDetection" | "off"
    }

    // -------------------------------------------------------------------------
    // BP25-truthy: truthy-input assertions — regression guards for canon ternary.
    // "ON" uppercase tests above prove toLowerCase() normalization. These prove
    // the canon ternary: reverting sendEvent(canon) → sendEvent(val) would store
    // "true" or "1" verbatim in the attribute, failing these assertions.
    // -------------------------------------------------------------------------

    @Unroll
    def "BP25-truthy: #setter('#input') sends #field:1 and emits #attr='on' (truthy-canon)"() {
        // Pre-canon: v="true"/"1"; sendEvent(value:v) stored truthy variant verbatim — consumers fail.
        // Post-canon: canon = (v in [...]) ? "on" : "off" = "on"; sendEvent(value:"on").
        when:
        driver."$setter"(input)

        then:
        def req = testParent.allRequests.find { it.method == apiMethod }
        req != null
        req.data[field] == 1

        and: "emitted attribute is canonical 'on', not raw truthy variant"
        lastEventValue(attr) == "on"

        where:
        setter              | apiMethod           | input  | field                  | attr
        "setDisplay"        | "setDisplay"        | "true" | "screenSwitch"         | "displayOn"
        "setDisplay"        | "setDisplay"        | "1"    | "screenSwitch"         | "displayOn"
        "setChildLock"      | "setChildLock"      | "true" | "childLockSwitch"      | "childLock"
        "setChildLock"      | "setChildLock"      | "1"    | "childLockSwitch"      | "childLock"
        "setLightDetection" | "setLightDetection" | "true" | "lightDetectionSwitch" | "lightDetection"
        "setLightDetection" | "setLightDetection" | "1"    | "lightDetectionSwitch" | "lightDetection"
    }

    // -------------------------------------------------------------------------
    // Regression guards — v2.5 null-input and coercion fixes
    // -------------------------------------------------------------------------

    def "on() re-entrance guard: second call while turningOn=true is a no-op (Fix 1)"() {
        // Regression guard: BP24-B fix adds state.turningOn guard to on().
        // If ensureSwitchOn() calls on() recursively, the second call must short-circuit.
        given:
        state.turningOn = true

        when:
        driver.on()

        then: "no setSwitch API call because re-entrance was blocked"
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
        noExceptionThrown()
    }

    def "off() re-entrance guard: second call while turningOff=true is a no-op"() {
        // Regression guard: off() symmetric re-entrance guard (state.turningOff).
        // Defensive symmetry with on(); a re-entrant off() must short-circuit.
        given:
        state.turningOff = true

        when:
        driver.off()

        then: "no setSwitch API call because re-entrance was blocked"
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
        noExceptionThrown()
    }

    def "setFanSpeed(null) is rejected with logWarn and no API call (BP18 Fix 2)"() {
        // Pre-fix: (null as Integer) -> NPE in sandbox or ?: 1 silently set speed to 1.
        // Post-fix: requireNotNull rejects null before any coercion.
        when:
        driver.setFanSpeed(null)

        then:
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
        testLog.warns.any { it.contains("setFanSpeed") || it.contains("null") }
    }

    def "setFanSpeed(2) calls ensureSwitchOn() (BP24-B Fix 2)"() {
        // Pre-fix: setFanSpeed had no ensureSwitchOn() call — device stayed off.
        // Post-fix: ensureSwitchOn() fires before the API write.
        // We verify by seeding switch=off and confirming on() was called (setSwitch fired).
        given: "device is off"
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.setFanSpeed(2)

        then: "setSwitch (on) AND setLevel (fan speed) both sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null
        testParent.allRequests.find { it.method == "setLevel" && it.data.manualSpeedLevel == 2 } != null
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setFanSpeed with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setFanSpeed('#badInput') does not throw (safeIntArg coerces to fallback speed 1)"() {
        // safeIntArg(speed, 1) maps non-numeric / non-integer inputs to fallback 1 (min-floor),
        // which is a valid EverestAir speed — so a setLevel cloud call IS made for every input
        // in this table.  The critical guarantee is that no NumberFormatException is thrown.
        //   "abc" → "abc" not numeric → fallback 1 → speed 1 call (manualSpeedLevel=1)
        //   ""    → empty → fallback 1 → speed 1 call (manualSpeedLevel=1)
        //   true  → "true" not numeric → fallback 1 → speed 1 call (manualSpeedLevel=1)
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when: "setFanSpeed is called with a non-numeric input"
        driver.setFanSpeed(badInput)

        then: "no exception thrown — pre-fix would have thrown NFE/GroovyCastException"
        noExceptionThrown()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setFanSpeed('5.7') does not throw and makes a setLevel API call with truncated value (5 clamped to 3)"() {
        // safeIntArg("5.7") → BigDecimal("5.7").intValue() = 5.
        // Math.max(1, Math.min(3, 5)) = 3 (clamped to EverestAir maximum speed).
        // manualSpeedLevel=3 sent to cloud — correct post-fix truncation behaviour.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setFanSpeed("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setLevel API call was made with manualSpeedLevel=3 (5 clamped to max speed)"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.manualSpeedLevel == 3
    }

    def "BP26: setFanSpeed(null) is rejected with a warning and does not make a setLevel API call"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setFanSpeed(null)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setLevel API call was made"
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // C3 idempotency gate — setDisplay / setChildLock must not re-call API when
    // the value already matches the current attribute (EverestAir D1 fix)
    // -------------------------------------------------------------------------

    // C3 gate is a state-change guard: when the current attribute already matches the
    // requested value, the cloud call is suppressed; when it differs, the call fires.
    // FAILS on pre-D1-fix code (gate absent → call always fires).

    @Unroll
    def "C3: #setter with already-current value makes no hubBypass call (EverestAir)"() {
        given: "#attr attribute is already 'on'"
        testDevice.events.add([name: attr, value: "on"])

        when: "#setter called with the same value"
        driver."$setter"("on")

        then: "no #apiMethod API call was made (C3 gate suppressed it)"
        testParent.allRequests.findAll { it.method == apiMethod }.isEmpty()
        noExceptionThrown()

        where:
        setter              | apiMethod           | attr
        "setDisplay"        | "setDisplay"        | "displayOn"
        "setChildLock"      | "setChildLock"      | "childLock"
        "setLightDetection" | "setLightDetection" | "lightDetection"
    }

    @Unroll
    def "C3: #setter with different value does make a hubBypass call (EverestAir)"() {
        given: "#attr attribute is 'off'"
        testDevice.events.add([name: attr, value: "off"])

        when: "#setter called with 'on' (different from current)"
        driver."$setter"("on")

        then: "#apiMethod API call was made"
        testParent.allRequests.any { it.method == apiMethod }

        where:
        setter              | apiMethod           | attr
        "setDisplay"        | "setDisplay"        | "displayOn"
        "setChildLock"      | "setChildLock"      | "childLock"
        "setLightDetection" | "setLightDetection" | "lightDetection"
    }

    // -------------------------------------------------------------------------
    // BP26: safeIntArg regression — setTimer non-numeric RM inputs must not throw
    // -------------------------------------------------------------------------

    @Unroll
    def "BP26: setTimer('#badInput') does not throw on non-numeric input from Rule Machine (EverestAir)"() {
        // safeIntArg(badInput, 0) returns 0; secs<=0 routes to cancelTimer(), no addTimerV2 call.
        // Pre-fix: (seconds as Integer) on non-numeric threw NumberFormatException (sandbox swallowed).
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setTimer(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no addTimerV2 API call"
        testParent.allRequests.findAll { it.method == "addTimerV2" }.isEmpty()

        where:
        badInput << ["", "abc"]
    }

    // -------------------------------------------------------------------------
    // FanControl (setSpeed enum) + SwitchLevel (setLevel) — v2.10 capability add.
    // setSpeed/setLevel resolve to a 1-3 speed and route through the SINGLE shared
    // setFanSpeed cloud-write path (one "fanSpeed" dedup slot). sleep/auto delegate
    // to setMode; off/on -> off()/on(); turbo is NOT a fan speed (setMode only).
    // -------------------------------------------------------------------------

    @Unroll
    def "FanControl: setSpeed('#input') maps to setLevel manualSpeedLevel=#level (via setFanSpeed)"() {
        // NON-VACUITY: reverting setSpeed (or its low/medium/high -> setFanSpeed routing) makes
        // the setLevel cloud call absent / wrong, so manualSpeedLevel assertion goes RED.
        given: "device already on so ensureSwitchOn is a no-op"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed(input)

        then: "a single setLevel (fan-speed) cloud write with the mapped manualSpeedLevel"
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.manualSpeedLevel == level
        call.data.levelType == "wind"

        where:
        input    | level
        "low"    | 1
        "medium" | 2
        "high"   | 3
    }

    @Unroll
    def "FanControl: setSpeed('#input') delegates to setMode (setPurifierMode workMode='#input'), no fan write"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed(input)

        then: "setPurifierMode with the mode, and NO setLevel fan-speed write"
        def call = testParent.allRequests.find { it.method == "setPurifierMode" }
        call != null
        call.data.workMode == input
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()

        where:
        input << ["sleep", "auto"]
    }

    def "FanControl: setSpeed('off') turns the device off (no fan write, no auto-on)"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed("off")

        then: "setSwitch powerSwitch=0 sent; no fan-speed write; no power-on"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 } != null
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    def "FanControl: setSpeed('turbo') is rejected (turbo is a mode, not a fan speed) — no cloud call"() {
        given: "device off, so a wrongful auto-on would also be observable"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.setSpeed("turbo")

        then: "no fan write, no mode write, no auto-on (validate-before-on)"
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
        testParent.allRequests.findAll { it.method == "setPurifierMode" }.isEmpty()
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null
    }

    def "FanControl: setSpeed(null) is rejected with a warning, no cloud call (BP18)"() {
        when:
        driver.setSpeed(null)

        then:
        noExceptionThrown()
        testParent.allRequests.isEmpty()
        testLog.warns.any { it.contains("setSpeed") && it.contains("null") }
    }

    def "BP24: setSpeed('low') from off-state turns the device on then sets the speed"() {
        // NON-VACUITY: setFanSpeed's ensureSwitchOn is the auto-on; if setSpeed stops routing
        // through setFanSpeed, the setSwitch powerSwitch=1 assertion goes RED.
        given: "device off, flags clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.setSpeed("low")

        then: "on() fired AND the fan-speed write was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null
        testParent.allRequests.find { it.method == "setLevel" && it.data.manualSpeedLevel == 1 } != null
    }

    @Unroll
    def "SwitchLevel: setLevel(#pct) maps to fan level #lvl and reconciles level to band #banded"() {
        // NON-VACUITY: reverting setLevel (or its band math) breaks the manualSpeedLevel mapping,
        // going RED. The final `level` reconciles to the banded value (setFanSpeed's optimistic
        // emit, same mapping as applyStatus) — so the dashboard slider does not flip again at poll.
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(pct)

        then: "the banded fan-speed write sent, and level settled on the banded value"
        lastEventValue("level") == banded
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.manualSpeedLevel == lvl

        where:
        pct | lvl | banded
        1   | 1   | 33
        33  | 1   | 33
        34  | 2   | 66
        66  | 2   | 66
        67  | 3   | 100
        100 | 3   | 100
    }

    def "SwitchLevel: setLevel(0) turns the device off (no fan write)"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(0)

        then: "off() sent; no fan-speed write"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 } != null
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    def "SwitchLevel: setLevel('abc') is ignored (BP28 — non-numeric != 0), device unchanged"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel("abc")

        then: "no off(), no fan write — left as-is with a warning"
        noExceptionThrown()
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    def "BP24: setLevel(50) from off-state turns the device on"() {
        given: "device off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.setLevel(50)

        then: "on() fired AND the banded fan-speed write sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null
        testParent.allRequests.find { it.method == "setLevel" && it.data.manualSpeedLevel == 2 } != null
    }

    def "setLevel(val, duration) 2-arg overload delegates to setLevel(val) (BP1)"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(67, 5)

        then: "same banded write as the 1-arg form (duration ignored)"
        noExceptionThrown()
        testParent.allRequests.find { it.method == "setLevel" && it.data.manualSpeedLevel == 3 } != null
    }

    def "FanControl: initialize() publishes supportedFanSpeeds picker list exactly (RULE47, NIT3)"() {
        // NON-VACUITY: reverting the initialize() emit makes supportedFanSpeeds null, RED.
        // Exact-list equality (not `contains`) also catches a dropped off/on or a leaked turbo
        // in the picker — a `contains` check would pass on a wrong list as long as the probed
        // tokens are present.
        when:
        driver.initialize()

        then:
        def v = lastEventValue("supportedFanSpeeds")
        v != null
        new groovy.json.JsonSlurper().parseText(v as String) == ["off","low","medium","high","sleep","auto","on"]
    }

    @Unroll
    def "applyStatus emits speed='#expectedSpeed' for mode=#mode (on) — FanControl mirror"() {
        // NON-VACUITY: reverting the speed emit block makes speed null/stale, RED.
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: mode, fanSpeedLevel: 2,
                                        manualSpeedLevel: 2, childLockSwitch: 0, AQLevel: 1,
                                        PM25: 5, screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("speed") == expectedSpeed

        where:
        mode     | expectedSpeed
        "manual" | "medium"     // fanSpeedLevel 2 -> "medium"
        "auto"   | "auto"
        "sleep"  | "sleep"
        "turbo"  | "high"
    }

    def "applyStatus emits level mirroring active fan level (on)"() {
        given: "device on, fan level 3"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", fanSpeedLevel: 3,
                                        manualSpeedLevel: 3, childLockSwitch: 0, AQLevel: 1,
                                        PM25: 5, screenState: 1, fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("level") == 100
    }

    def "BP6: applyStatus emits speed='off' and level=0 when device off with retained manualSpeedLevel"() {
        // NON-VACUITY for level: fanSpeedLevel ABSENT + retained manualSpeedLevel=3; only clampOffLevel
        // forces fanSpeedRaw -> 0 -> level 0. Reverting clampOffLevel makes level=100, RED.
        // NON-VACUITY for speed: the !powerOn branch forces "off"; reverting it reports the mode speed.
        given: "device off, fanSpeedLevel absent, retained manualSpeedLevel=3"
        def status = [code: 0, result: [powerSwitch: 0, workMode: "manual", manualSpeedLevel: 3,
                                        childLockSwitch: 0, AQLevel: 1, PM25: 5, screenState: 0,
                                        fanRotateAngle: 0]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "off"
        lastEventValue("speed")  == "off"
        lastEventValue("level")  == 0
    }

    def "BP30: a burst of identical setSpeed('low') coalesces via the shared fanSpeed dedup slot"() {
        // NON-VACUITY: setSpeed routes through setFanSpeed, which dedups on the "fanSpeed" slot.
        // Two identical setSpeed('low') within the window => ONE cloud write. Reverting setFanSpeed's
        // dedup (or routing setSpeed around it) makes this 2 writes, RED.
        given: "device on, flags clear so dedup is active (not bypassed by an in-flight power-on)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.remove("turningOn")
        state.remove("powerOnPending")
        testParent.allRequests.clear()

        when: "two identical setSpeed calls in a burst"
        driver.setSpeed("low")
        driver.setSpeed("low")

        then: "only ONE setLevel cloud write (the 2nd is deduped)"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 1
    }

    // -------------------------------------------------------------------------
    // Optimistic emit of the standard FanControl/SwitchLevel attrs on the COMMAND
    // path (no applyStatus call) so dashboard/voice tiles reflect the command
    // immediately. NON-VACUITY: reverting the setFanSpeed/setSpeed optimistic emits
    // makes these go RED (speed/level stay null or un-reconciled).
    // -------------------------------------------------------------------------

    def "optimistic: setSpeed('low') emits speed/level immediately (no poll)"() {
        given: "device on so the fan write succeeds"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed("low")

        then: "standard attrs update from the command path alone"
        lastEventValue("speed") == "low"
        lastEventValue("level") == 33
    }

    def "optimistic: setLevel(50) reconciles level to the band and emits speed immediately (no poll)"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(50)

        then: "setLevel emits 50, then setFanSpeed's optimistic emit reconciles to band 66 + medium"
        lastEventValue("level") == 66
        lastEventValue("speed") == "medium"
    }

    def "optimistic: setFanSpeed(3) (legacy command) also updates speed/level"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setFanSpeed(3)

        then:
        lastEventValue("speed") == "high"
        lastEventValue("level") == 100
    }

    @Unroll
    def "optimistic: setSpeed('#input') emits speed='#expected' immediately"() {
        given: "device on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed(input)

        then:
        lastEventValue("speed") == expected

        where:
        input   | expected
        "off"   | "off"
        "sleep" | "sleep"
        "auto"  | "auto"
    }

    // -------------------------------------------------------------------------
    // FanControl: cycleSpeed (v2.10) — required by the FanControl capability
    // alongside setSpeed. Advances 1 -> 2 -> 3 -> 1 via the shared setFanSpeed path.
    // Was absent pre-fix → a dashboard/RM cycleSpeed threw MissingMethodException.
    // -------------------------------------------------------------------------

    @Unroll
    def "FanControl: cycleSpeed advances fan level #from -> #to (wraps 3 -> 1)"() {
        // NON-VACUITY: reverting the wrap math (or routing around setFanSpeed) makes the
        // manualSpeedLevel write wrong/absent, RED.
        given: "device on, lastFanSpeed = #from"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.lastFanSpeed = from
        testParent.allRequests.clear()

        when:
        driver.cycleSpeed()

        then: "a single setLevel (fan-speed) cloud write at the next level"
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.manualSpeedLevel == to

        where:
        from | to
        1    | 2
        2    | 3
        3    | 1
    }

    def "FanControl: cycleSpeed with null state.lastFanSpeed cycles to level 1"() {
        given: "device on, no lastFanSpeed seeded"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        state.remove("lastFanSpeed")
        testParent.allRequests.clear()

        when:
        driver.cycleSpeed()

        then:
        def call = testParent.allRequests.find { it.method == "setLevel" }
        call != null
        call.data.manualSpeedLevel == 1
    }

    def "BP24-A: cycleSpeed from off-state turns the device on then sets a speed"() {
        // NON-VACUITY: cycleSpeed's ensureSwitchOn (and setFanSpeed's) is the auto-on; deleting it
        // makes the setSwitch powerSwitch=1 assertion go RED.
        given: "device off, flags clear, lastFanSpeed = 1"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        state.lastFanSpeed = 1
        testParent.allRequests.clear()

        when:
        driver.cycleSpeed()

        then: "on() fired AND a fan-speed write was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null
        testParent.allRequests.find { it.method == "setLevel" } != null
    }

    // -------------------------------------------------------------------------
    // NIT1: setSpeed('on') with no prior fan speed emits the valid ENUM 'on'
    // (not null) so the FanControl tile is not left stale. NON-VACUITY: reverting
    // to the `if (state.lastFanSpeed) ...` form leaves speed unset here, RED.
    // -------------------------------------------------------------------------

    def "NIT1: setSpeed('on') with null lastFanSpeed emits speed='on'"() {
        given: "device off so on() runs, no lastFanSpeed seeded"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("lastFanSpeed")
        testParent.allRequests.clear()

        when:
        driver.setSpeed("on")

        then:
        lastEventValue("speed") == "on"
    }

    def "setSpeed('on') with a prior fan speed emits that named speed"() {
        given: "device off, lastFanSpeed = 2 (medium)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.lastFanSpeed = 2
        testParent.allRequests.clear()

        when:
        driver.setSpeed("on")

        then:
        lastEventValue("speed") == "medium"
    }

    // -------------------------------------------------------------------------
    // NIT2: the off edge clears the SwitchLevel/FanControl tiles optimistically
    // (level=0, speed='off') so a dimmer/fan tile does not lag one poll behind.
    // NON-VACUITY: removing the off() level:0/speed:"off" emits leaves the tiles
    // at their retained value, RED.
    // -------------------------------------------------------------------------

    def "NIT2: setLevel(0) emits level=0 and speed='off' on the off edge"() {
        given: "device on with a running level"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "level", value: 100])
        testParent.allRequests.clear()

        when:
        driver.setLevel(0)

        then: "off() fired and the dimmer/fan tiles read 0/off immediately"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 0 } != null
        lastEventValue("level") == 0
        lastEventValue("speed") == "off"
    }

    def "NIT2: off() directly emits level=0 and speed='off'"() {
        given: "device on with a running level"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "level", value: 66])

        when:
        driver.off()

        then:
        lastEventValue("switch") == "off"
        lastEventValue("level")  == 0
        lastEventValue("speed")  == "off"
    }

    // -------------------------------------------------------------------------
    // FAILED-WRITE guard (adversarial): the GATED command paths must NOT advance speed/level when
    // the cloud write fails (inner code -1 -> httpOk false). DISCRIMINATING: moving a gated emit
    // back outside its if(ok)/httpOk block changes the sentinel, RED. As of v2.11 (BP29) this
    // covers ALL setSpeed branches: off -> off(), low/medium/high + setLevel -> setFanSpeed, AND
    // on/sleep/auto -> on()/setMode (now write-gated on the underlying success boolean — see the
    // BP29 write-gated block below).
    // -------------------------------------------------------------------------

    def "FAILED-WRITE: setSpeed('off') does not emit speed/level when the power-off write fails"() {
        given: "device on, sentinel speed+level, next write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "speed",  value: "high"])  // sentinel
        testDevice.events.add([name: "level",  value: 99])      // sentinel
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.setSpeed("off")

        then: "off() failed -> off mirrors NOT emitted; sentinels unchanged"
        lastEventValue("speed") == "high"
        lastEventValue("level") == 99
    }

    def "FAILED-WRITE: setLevel(50) does not emit speed/level when the fan write fails"() {
        given: "device on, sentinel speed+level, next write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "speed",  value: "low"])   // sentinel
        testDevice.events.add([name: "level",  value: 99])      // sentinel
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.setLevel(50)

        then: "setFanSpeed's if(ok) gates the emit; no pre-emit of level either -> sentinels unchanged"
        lastEventValue("level") == 99
        lastEventValue("speed") == "low"
    }

    def "FAILED-WRITE: off() does not emit speed='off'/level=0 when the power-off write fails"() {
        // Direct regression proof for off()'s success-gating: the speed:"off"+level:0 mirrors live
        // inside off()'s if(httpOk) success branch. Moving them outside it makes the sentinels
        // change -> RED. (setSpeed('off') delegates here; this asserts the off() method itself.)
        given: "device on, sentinel speed+level, the setSwitch(powerSwitch=0) write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "speed",  value: "high"])  // sentinel
        testDevice.events.add([name: "level",  value: 99])      // sentinel
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.off()

        then: "the off-edge mirrors were NOT emitted; sentinels unchanged"
        lastEventValue("speed") == "high"
        lastEventValue("level") == 99
    }

    // -------------------------------------------------------------------------
    // BP29 write-gated optimistic emit (v2.11): setSpeed's on/sleep/auto branches now emit the
    // `speed` mirror ONLY when the underlying on()/setMode write succeeds. on() and setMode()
    // return a reliable success boolean; a failed power-on / mode write must NOT report a speed the
    // device never reached (mirrors the low/medium/high -> setFanSpeed and off -> off() gating).
    // Both-ways: the FAILING-write tests assert NO emit; the SUCCEEDING test asserts the emit fires
    // (the existing "optimistic:" tests above also cover the success direction with a live device).
    // -------------------------------------------------------------------------

    def "BP29: setSpeed('sleep') does not emit speed when the setMode write fails (write-gated)"() {
        given: "device on, sentinel speed, next write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "speed",  value: "high"])  // sentinel
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.setSpeed("sleep")

        then: "setMode failed -> speed NOT emitted; sentinel unchanged"
        lastEventValue("speed") == "high"
    }

    def "BP29: setSpeed('auto') does not emit speed when the setMode write fails (write-gated)"() {
        given: "device on, sentinel speed, next write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testDevice.events.add([name: "speed",  value: "high"])  // sentinel
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.setSpeed("auto")

        then: "setMode failed -> speed NOT emitted; sentinel unchanged"
        lastEventValue("speed") == "high"
    }

    def "BP29: setSpeed('on') does not emit speed when the power-on write fails (write-gated)"() {
        // on() returns false on a failed setSwitch; setSpeed must NOT emit the optimistic speed.
        given: "device off, sentinel speed, the power-on write rigged to fail"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        testDevice.events.add([name: "speed",  value: "high"])  // sentinel
        state.remove("turningOn")
        state.remove("powerOnPending")
        testParent.cannedResponse = TestParent.innerErrorResponse()
        testParent.allRequests.clear()

        when:
        driver.setSpeed("on")

        then: "on() failed -> speed NOT emitted; sentinel unchanged"
        lastEventValue("speed") == "high"
    }

    def "BP29: setSpeed('sleep') DOES emit speed='sleep' when the setMode write succeeds (both-ways)"() {
        given: "device on, default (success) canned response"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setSpeed("sleep")

        then: "setMode succeeded -> speed emitted"
        lastEventValue("speed") == "sleep"
    }

    // -------------------------------------------------------------------------
    // BP30 Layer 3: the "mode" and "fanSpeed" dedup slots stay consistent. A fan-speed write also
    // sets manual mode, so within the 2 s window low -> auto -> low (and auto -> low -> auto) must
    // send all three writes; the last command used to be dropped as a duplicate of the first.
    // -------------------------------------------------------------------------

    private List<String> v2AirWrites() {
        testParent.allRequests.findAll { it.method in ["setLevel", "setPurifierMode"] }.collect {
            it.method == "setLevel" ? "speed:${it.data.manualSpeedLevel}" : "mode:${it.data.workMode}"
        }
    }

    def "setSpeed('low') -> setMode('auto') -> setSpeed('low') sends all three writes and ends manual"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setSpeed("low")
        driver.setMode("auto")
        driver.setSpeed("low")

        then:
        v2AirWrites() == ["speed:1", "mode:auto", "speed:1"]
        lastEventValue("mode") == "manual"
    }

    def "setMode('auto') -> setSpeed('low') -> setMode('auto') sends all three writes and ends auto"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setMode("auto")
        driver.setSpeed("low")
        driver.setMode("auto")

        then:
        v2AirWrites() == ["mode:auto", "speed:1", "mode:auto"]
        lastEventValue("mode") == "auto"
    }

    def "identical writes inside the window still coalesce (mode and fan speed)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setMode("auto"); driver.setMode("auto")
        driver.setSpeed("low"); driver.setSpeed("low")

        then:
        v2AirWrites() == ["mode:auto", "speed:1"]
    }

    // A storm duplicate counts as success for setSpeed's sleep/auto emit (the identical write was
    // sent within the window: succeeded, or is still in flight; a failed one clears the slot), as
    // Core setSpeed does.
    def "setMode('#m') then setSpeed('#m') emits speed '#m' although the mode write is a storm duplicate"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        driver.setMode(m)
        testParent.allRequests.clear()
        int speedEventsBefore = testDevice.allEvents("speed").size()

        when:
        driver.setSpeed(m)

        then: "no second mode write, but the speed is reported"
        !testParent.allRequests.any { it.method == "setPurifierMode" }
        testDevice.allEvents("speed").size() == speedEventsBefore + 1
        lastEventValue("speed") == m

        where:
        m << ["sleep", "auto"]
    }

    def "setMode returns true for a storm duplicate and false for a refused write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setMode("sleep")
        def dup = driver.setMode("sleep")
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setMode("auto")

        then:
        first == true
        dup == true
        refused == false
    }

    def "setSpeed('on') during an open power-on window still reports the speed"() {
        given: "a power-on just succeeded (window open); the switch attribute still reads off"
        testDevice.events.add([name: "switch", value: "off"])
        state.lastFanSpeed = 2
        state.powerOnPending = true
        state.powerOnWindowAt = driver.now() - 1000L   // opened 1 s ago: inside the 4 s window
        testParent.allRequests.clear()

        when:
        driver.setSpeed("on")

        then: "no second power write, and the speed is reported"
        !testParent.allRequests.any { it.method == "setSwitch" }
        lastEventValue("speed") == "medium"
    }

    def "a repeated setMode('manual') within the window returns true without a second write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.lastFanSpeed = 2
        testParent.allRequests.clear()

        when:
        def first = driver.setMode("manual")
        def dup = driver.setMode("manual")

        then:
        first == true
        dup == true
        v2AirWrites() == ["speed:2"]
    }

    def "setSpeed('low') then setMode('manual') returns true: the delegated fan-speed write is a repeat"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setSpeed("low")
        def ok = driver.setMode("manual")

        then:
        ok == true
        v2AirWrites() == ["speed:1"]
    }

    def "setFanSpeed returns true for a repeated identical write and false for a refused one"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setFanSpeed(2)
        def dup = driver.setFanSpeed(2)
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setFanSpeed(3)

        then:
        first == true
        dup == true
        refused == false
    }
}
