package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitOasisMist1000S.groovy (Levoit OasisMist 1000S Humidifier).
 *
 * Covers:
 *   Bug Pattern #1  -- 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  -- envelope peel handles single-wrap and double-wrap (defensive)
 *   Bug Pattern #6  -- mist level clamped to 0 when device is off (virtualLevel retained by API)
 *   Bug Pattern #12 -- pref-seed fires on null, preserves false, fires once
 *   Happy path      -- full applyStatus from canonical fixture emits expected events
 *
 *   Switch payload  -- on() produces setSwitch with {powerSwitch:1, switchIdx:0}
 *                   -- NOT {enabled:true, id:0} (VeSyncHumid200300S class difference)
 *   Mode write-path -- setMode("auto") sends {workMode:'auto'} (NOT 'humidity' -- contrast A603S)
 *                   -- setMode("sleep") sends {workMode:'sleep'}
 *                   -- setMode("manual") sends {workMode:'manual'}
 *                   -- field name is 'workMode' NOT 'mode' (VeSyncHumid200300S class difference)
 *   Mode read-path  -- 'auto' passes through; 'humidity'/'autoPro' normalize to 'auto'
 *   Mist API method -- setMistLevel(5) sends API method 'setVirtualLevel' NOT 'virtualLevel'
 *                   -- (pyvesync <=3.4.2 used 'virtualLevel', which the cloud rejects)
 *   Mist payload    -- payload is {levelIdx:0, virtualLevel:5, levelType:'mist'}
 *                   -- NOT {id:0, level:5, type:'mist'} (VeSyncHumid200300S difference)
 *   Target humidity -- setHumidity(55) sends {targetHumidity:55} camelCase top-level
 *                   -- NOT {target_humidity} or nested {configuration.auto_target_humidity}
 *   Display command -- setDisplay('on') sends {screenSwitch:1} integer
 *                   -- NOT {state:bool} (VeSyncHumid200300S) or {enabled, id}
 *   Display read    -- from screenState (preferred) or screenSwitch fallback
 *   Auto-stop write -- setAutoStop('on') sends setAutoStopSwitch {autoStopSwitch:1}
 *                   -- NOT setAutomaticStop {enabled:bool} (VeSyncHumid200300S)
 *   Auto-stop read  -- autoStopSwitch + autoStopState from response (both camelCase int)
 *   Water lacks     -- from waterLacksState (int 0|1) NOT water_lacks bool
 *   Water tank      -- waterTankLifted=1 also triggers waterLacks='yes'
 *   Nightlight read -- nightLight.nightLightSwitch + nightLight.brightness parsed from response
 *   Nightlight cmd  -- setNightlight gates on state.deviceType == 'LUH-M101S-WEUR'
 *   Nightlight US   -- non-WEUR setNightlight no-ops with INFO log (runtime gate)
 *   Nightlight split-- setNightlight(onOff) with no brightness → setNightLightStatus (toggle path)
 *                   -- setNightlight(onOff, N) with brightness → setLightStatus (brightness path)
 *   No warm mist    -- no setWarmMistLevel command (1000S has no warm mist hardware)
 *   No 200300S API  -- no {enabled, id} switch payload; no {mode:} mode field;
 *                   -- no setAutomaticStop; no configuration.auto_target_humidity
 */
class LevoitOasisMist1000SSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitOasisMist1000S.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature (REQUIRED for all children)
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "single-wrapped 1000S canonical status"
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map
        def status = v2StatusEnvelope(deviceData)

        when: "parent calls update(status, nightLight) with null nightLight"
        def result = driver.update(status, null)

        then:
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is also callable"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map
        def status = v2StatusEnvelope(deviceData)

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
        given: "the device data wrapped once in {code:0, result:{...}} (typical 1000S response)"
        def deviceData = [powerSwitch: 1, workMode: "manual", humidity: 42, targetHumidity: 55,
                          mistLevel: 5, virtualLevel: 5, waterLacksState: 0, waterTankLifted: 0,
                          autoStopSwitch: 1, autoStopState: 0, screenSwitch: 1, screenState: 1]
        def status = [code: 0, result: deviceData]   // single-wrapped

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch")   == "on"
        lastEventValue("mode")     == "manual"
        lastEventValue("mistLevel") == 5
        noExceptionThrown()
    }

    def "applyStatus handles double-wrapped response defensively (Bug Pattern #3)"() {
        given: "double-wrapped {code:0, result:{code:0, result:{device data}}}"
        def deviceData = [powerSwitch: 1, workMode: "auto", humidity: 60, targetHumidity: 65,
                          mistLevel: 4, virtualLevel: 4, waterLacksState: 0, waterTankLifted: 0,
                          autoStopSwitch: 1, autoStopState: 0, screenSwitch: 1, screenState: 1]
        def status = [code: 0, result: [code: 0, result: deviceData]]   // double-wrapped

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "on"
        lastEventValue("mode")   == "auto"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #6: mist level 0 when device is off
    // -------------------------------------------------------------------------

    def "applyStatus clamps mistLevel to 0 when switch is off (Bug Pattern #6)"() {
        given: "device off but virtualLevel still holds last-set value (5)"
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_off as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then: "switch is off and API retained virtualLevel=5, but driver should report 0"
        lastEventValue("switch")    == "off"
        (fixture.responses.device_off as Map).virtualLevel == 5   // confirm fixture has retained value
        lastEventValue("mistLevel") == 0                           // driver must clamp to 0
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires once when descriptionTextEnable is null (Bug Pattern #12)"() {
        given: "descriptionTextEnable is null (not yet set)"
        settings.descriptionTextEnable = null
        def deviceData = [powerSwitch: 1, workMode: "manual", humidity: 42, targetHumidity: 55,
                          virtualLevel: 3, waterLacksState: 0, waterTankLifted: 0,
                          autoStopSwitch: 1, autoStopState: 0, screenState: 1]
        def status = [code: 0, result: deviceData]

        when: "first applyStatus call"
        driver.applyStatus(status)

        then: "pref was seeded and state.prefsSeeded is true"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does not overwrite descriptionTextEnable=false (Bug Pattern #12)"() {
        given: "user explicitly set descriptionTextEnable to false"
        settings.descriptionTextEnable = false
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 42,
                                        targetHumidity: 55, virtualLevel: 3,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0, screenState: 1]]

        when:
        driver.applyStatus(status)

        then: "user choice preserved — not overwritten by pref-seed"
        testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" } == null
        state.prefsSeeded == true
    }

    def "pref-seed fires only once (state.prefsSeeded gate)"() {
        given: "pref-seed already ran"
        state.prefsSeeded = true
        settings.descriptionTextEnable = null
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 42,
                                        targetHumidity: 55, virtualLevel: 3,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0, screenState: 1]]

        when:
        driver.applyStatus(status)

        then: "no updateSetting called — gate prevents repeat seed"
        testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" } == null
    }

    // -------------------------------------------------------------------------
    // Happy path: full applyStatus from canonical fixture
    // -------------------------------------------------------------------------

    def "applyStatus canonical fixture emits all expected events"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")          == "on"
        lastEventValue("mode")            == "manual"
        lastEventValue("humidity")        == 42
        lastEventValue("targetHumidity")  == 55
        lastEventValue("mistLevel")       == 5
        lastEventValue("waterLacks")      == "no"
        lastEventValue("displayOn")       == "on"
        lastEventValue("autoStopEnabled") == "on"
        lastEventValue("autoStopReached") == "no"
    }

    def "applyStatus auto mode fixture sets mode=auto"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_mode as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("mode")   == "auto"
        lastEventValue("switch") == "on"
    }

    def "applyStatus sleep mode fixture sets mode=sleep"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_sleep_mode as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("mode")      == "sleep"
        lastEventValue("displayOn") == "off"
    }

    def "applyStatus water_lacks fixture emits waterLacks=yes"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_water_lacks as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("waterLacks") == "yes"
    }

    def "applyStatus waterTankLifted=1 also emits waterLacks=yes"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_tank_lifted as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("waterLacks") == "yes"
        lastEventValue("switch")     == "off"
    }

    def "applyStatus auto-stop-reached fixture emits autoStopReached=yes"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_auto_stop_reached as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("autoStopReached") == "yes"
        lastEventValue("autoStopEnabled") == "on"
        lastEventValue("switch")          == "off"
    }

    // -------------------------------------------------------------------------
    // Switch payload: {powerSwitch, switchIdx} NOT {enabled, id}
    // -------------------------------------------------------------------------

    def "on() sends setSwitch with powerSwitch=1 and switchIdx=0"() {
        when:
        driver.on()

        then: "payload uses V2-style camelCase fields (NOT VeSyncHumid200300S style)"
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call != null
        call.data.powerSwitch == 1
        call.data.switchIdx   == 0
        !call.data.containsKey("enabled")  // NOT {enabled: bool}
        !call.data.containsKey("id")       // NOT {id: 0}
    }

    def "off() sends setSwitch with powerSwitch=0 and switchIdx=0"() {
        when:
        driver.off()

        then:
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call != null
        call.data.powerSwitch == 0
        call.data.switchIdx   == 0
    }

    // -------------------------------------------------------------------------
    // Mode write-path: {workMode: value} NOT {mode: value}
    // -------------------------------------------------------------------------

    def "setMode('auto') sends workMode='auto' (NOT 'humidity' -- contrast A603S)"() {
        when:
        driver.setMode("auto")

        then:
        def call = testParent.allRequests.find { it.method == "setHumidityMode" }
        call != null
        call.data.workMode == "auto"   // 1000S canonical: mist_modes[AUTO] = 'auto'
        !call.data.containsKey("mode") // NOT {mode: 'auto'} (VeSyncHumid200300S style)
    }

    @Unroll
    def "setMode('#mode') sends workMode='#mode'"() {
        when:
        driver.setMode(mode)

        then:
        def call = testParent.allRequests.find { it.method == "setHumidityMode" }
        call != null
        call.data.workMode == mode

        where:
        mode << ["sleep", "manual"]
    }

    def "setMode with invalid mode logs error and does not call API"() {
        when:
        driver.setMode("turbo")

        then:
        testParent.allRequests.find { it.method == "setHumidityMode" } == null
    }

    // -------------------------------------------------------------------------
    // Mode read-path normalization
    // -------------------------------------------------------------------------

    @Unroll
    def "applyStatus workMode='#rawMode' normalizes to user-facing 'auto'"() {
        given: "some firmware reports '#rawMode' for auto mode"
        def status = [code: 0, result: [powerSwitch: 1, workMode: rawMode, humidity: 55,
                                        targetHumidity: 60, virtualLevel: 4,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0, screenState: 1]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("mode") == "auto"

        where:
        rawMode << ["humidity", "autoPro"]
    }

    // -------------------------------------------------------------------------
    // Mist level: API method 'setVirtualLevel', payload {levelIdx, virtualLevel, levelType}.
    // pyvesync <=3.4.2 sent method 'virtualLevel', which the VeSync cloud rejects (every
    // mist-level write failed); fixed upstream in pyvesync 3.5.1. 'virtualLevel' remains the
    // correct payload FIELD name.
    // NON-VACUITY (proved both ways): reverting the hubBypass method in setMistLevel to
    // "virtualLevel" turns this test RED at `allRequests[0].method == "setVirtualLevel"`
    // (actual: 'virtualLevel'). The exact-payload map equality goes RED if any payload
    // key/value changes.
    // -------------------------------------------------------------------------

    def "setMistLevel sends API method 'setVirtualLevel' (NOT 'virtualLevel') with the unchanged payload"() {
        given: "device is on so ensureSwitchOn is a no-op and the mist write is the only request"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(5)

        then: "exactly one request, method setVirtualLevel, exact payload"
        testParent.allRequests.size() == 1
        testParent.allRequests[0].method == "setVirtualLevel"
        testParent.allRequests[0].data == [levelIdx: 0, virtualLevel: 5, levelType: "mist"]

        and: "the cloud-rejected method name 'virtualLevel' is never sent"
        testParent.allRequests.every { it.method != "virtualLevel" }
    }

    def "setMistLevel(5) sends {levelIdx:0, virtualLevel:5, levelType:'mist'}"() {
        when:
        driver.setMistLevel(5)

        then:
        def call = testParent.allRequests.find { it.method == "setVirtualLevel" }
        call != null
        call.data.levelIdx     == 0
        call.data.virtualLevel == 5
        call.data.levelType    == "mist"
        !call.data.containsKey("id")    // NOT {id: 0} (VeSyncHumid200300S style)
        !call.data.containsKey("level") // NOT {level: N}
        !call.data.containsKey("type")  // NOT {type: 'mist'}
    }

    def "setMistLevel(0) routes to off() (SwitchLevel setLevel(0) convention)"() {
        when:
        driver.setMistLevel(0)

        then: "off() sent the power-off write (powerPayload(false) = {powerSwitch:0, switchIdx:0})"
        testParent.allRequests.any { it.method == "setSwitch" && it.data == [powerSwitch: 0, switchIdx: 0] }

        and: "no setVirtualLevel call"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()

        and: "no mist write under ANY method name (method-agnostic: no request carries the mist payload)"
        testParent.allRequests.every { !(it.data instanceof Map && it.data.containsKey("virtualLevel")) }
    }

    def "setMistLevel(1) passes through as the minimum valid level (OasisMist 1000S floor)"() {
        given: "device is on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(1)

        then:
        def calls = testParent.allRequests.findAll { it.method == "setVirtualLevel" }
        calls.size() == 1
        calls[0].data.virtualLevel == 1
    }

    def "setMistLevel(10) clamps to 9 (OasisMist 1000S ceiling)"() {
        given: "device is on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(10)   // above max → 9

        then:
        def calls = testParent.allRequests.findAll { it.method == "setVirtualLevel" }
        calls.size() == 1
        calls[0].data.virtualLevel == 9
    }

    // -------------------------------------------------------------------------
    // Target humidity: {targetHumidity: N} camelCase top-level
    // -------------------------------------------------------------------------

    def "setHumidity(55) sends {targetHumidity:55} top-level camelCase"() {
        when:
        driver.setHumidity(55)

        then:
        def call = testParent.allRequests.find { it.method == "setTargetHumidity" }
        call != null
        call.data.targetHumidity == 55
        !call.data.containsKey("target_humidity")  // NOT snake_case (VeSyncHumid200300S)
    }

    def "applyStatus reads targetHumidity from top-level camelCase field"() {
        given: "response has top-level targetHumidity, no configuration sub-object"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 42,
                                        targetHumidity: 65, virtualLevel: 3,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0, screenState: 1]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("targetHumidity") == 65
    }

    def "setHumidity clamps to 30-80 range"() {
        when:
        driver.setHumidity(20)   // below min → 30
        driver.setHumidity(90)   // above max → 80

        then:
        def calls = testParent.allRequests.findAll { it.method == "setTargetHumidity" }
        calls[0].data.targetHumidity == 30
        calls[1].data.targetHumidity == 80
    }

    // -------------------------------------------------------------------------
    // Display: {screenSwitch: int} NOT {state: bool}
    // -------------------------------------------------------------------------

    def "setDisplay('on') sends {screenSwitch:1} integer (NOT {state:bool})"() {
        when:
        driver.setDisplay("on")

        then:
        def call = testParent.allRequests.find { it.method == "setDisplay" }
        call != null
        call.data.screenSwitch == 1
        !call.data.containsKey("state")   // NOT {state: bool} (VeSyncHumid200300S style)
    }

    def "setDisplay('off') sends {screenSwitch:0}"() {
        when:
        driver.setDisplay("off")

        then:
        def call = testParent.allRequests.find { it.method == "setDisplay" }
        call.data.screenSwitch == 0
    }

    def "applyStatus reads display from screenState (preferred over screenSwitch)"() {
        given: "response has both screenState and screenSwitch; screenState=0 wins"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 42,
                                        targetHumidity: 55, virtualLevel: 3,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0,
                                        screenState: 0, screenSwitch: 1]]  // state=off, switch=on
        when:
        driver.applyStatus(status)

        then: "screenState wins over screenSwitch"
        lastEventValue("displayOn") == "off"
    }

    def "applyStatus falls back to screenSwitch when screenState absent"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 42,
                                        targetHumidity: 55, virtualLevel: 3,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0,
                                        screenSwitch: 1]]  // no screenState key
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("displayOn") == "on"
    }

    // -------------------------------------------------------------------------
    // Auto-stop: setAutoStopSwitch {autoStopSwitch: int}
    // -------------------------------------------------------------------------

    def "setAutoStop('on') sends setAutoStopSwitch {autoStopSwitch:1} (NOT setAutomaticStop)"() {
        when:
        driver.setAutoStop("on")

        then:
        def call = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        call != null
        call.data.autoStopSwitch == 1
        // Must NOT use the VeSyncHumid200300S method
        testParent.allRequests.find { it.method == "setAutomaticStop" } == null
    }

    def "setAutoStop('off') sends {autoStopSwitch:0}"() {
        when:
        driver.setAutoStop("off")

        then:
        def call = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        call.data.autoStopSwitch == 0
    }

    // -------------------------------------------------------------------------
    // Nightlight read-path
    // -------------------------------------------------------------------------

    def "applyStatus parses nightLight sub-object when present (WEUR fixture)"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_weur_nightlight_on as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("nightlightOn")         == "on"
        lastEventValue("nightlightBrightness") == 70
    }

    def "applyStatus nightlight off (brightness=0) emits nightlightOn=off"() {
        given:
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_weur_nightlight_off as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("nightlightOn")         == "off"
        lastEventValue("nightlightBrightness") == 0
    }

    def "applyStatus emits no nightlightOn event when nightLight key absent (US variant)"() {
        given: "US variant: no nightLight sub-object in response"
        def fixture = loadYamlFixture("LUH-M101S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map
        assert !deviceData.containsKey("nightLight")   // confirm fixture has no nightLight

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then: "no nightlight events emitted"
        testDevice.events.findAll { it.name == "nightlightOn" }.isEmpty()
        testDevice.events.findAll { it.name == "nightlightBrightness" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Nightlight write-path: runtime gate on state.deviceType
    // -------------------------------------------------------------------------

    def "setNightlight no-ops with INFO log when state.deviceType is not WEUR"() {
        given: "device type is US variant"
        state.deviceType = "LUH-M101S-WUS"

        when:
        driver.setNightlight("on", 70)

        then: "no API call made"
        testParent.allRequests.find { it.method == "setLightStatus" }     == null
        testParent.allRequests.find { it.method == "setNightLightStatus" } == null
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Nightlight write-path: toggle vs brightness split (separate on/off toggle from brightness write)
    //
    // pyvesync uses TWO distinct API methods:
    //   toggle_nightlight()         → setNightLightStatus {nightLightSwitch: int}
    //   set_nightlight_brightness() → setLightStatus      {brightness: N, nightLightSwitch: int}
    //
    // Driver routes: setNightlight(onOff) with no brightness → setNightLightStatus
    //                setNightlight(onOff, N) with explicit brightness → setLightStatus
    // -------------------------------------------------------------------------

    @Unroll
    def "setNightlight('#onOff') with no brightness sends setNightLightStatus {nightLightSwitch:#expectedSwitch}"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when: "called with only onOff, no brightness arg"
        driver.setNightlight(onOff)

        then: "toggle path used (NOT brightness path)"
        def call = testParent.allRequests.find { it.method == "setNightLightStatus" }
        call != null
        call.data.nightLightSwitch == expectedSwitch
        // Must NOT call setLightStatus (that's the brightness path)
        testParent.allRequests.find { it.method == "setLightStatus" } == null

        where:
        onOff | expectedSwitch
        "on"  | 1
        "off" | 0
    }

    def "setNightlight('on', 70) sends setLightStatus {brightness:70, nightLightSwitch:1}"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when: "called with explicit brightness -- brightness path"
        driver.setNightlight("on", 70)

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 70
        call.data.nightLightSwitch == 1
        // Must NOT call setNightLightStatus (that's the toggle path)
        testParent.allRequests.find { it.method == "setNightLightStatus" } == null
    }

    def "setNightlight('off', 0) sends setLightStatus {brightness:0, nightLightSwitch:0}"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when:
        driver.setNightlight("off", 0)

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 0
        call.data.nightLightSwitch == 0
    }

    // A non-numeric brightness (a blank Rule Machine slot, a typo) must not invert an explicit
    // "on" into an OFF write. It routes to the on/off toggle path instead of a brightness=0 write.
    @Unroll
    def "setNightlight('on', '#bad') honors on via the toggle path (no inverted OFF brightness write)"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when: "a non-numeric brightness reaches setNightlight"
        driver.setNightlight("on", bad)

        then: "toggle path with nightLightSwitch=1 (ON) -- NOT a setLightStatus OFF write"
        def toggle = testParent.allRequests.find { it.method == "setNightLightStatus" }
        toggle != null
        toggle.data.nightLightSwitch == 1
        testParent.allRequests.find { it.method == "setLightStatus" } == null

        where:
        bad << ["abc", "", true]
    }

    def "setNightlight('on', 0) still turns the nightlight off (explicit numeric 0 preserved)"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when: "an explicit numeric 0 -- distinct from a non-numeric value"
        driver.setNightlight("on", 0)

        then: "brightness path with nightLightSwitch=0 (OFF)"
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 0
        call.data.nightLightSwitch == 0
        testParent.allRequests.find { it.method == "setNightLightStatus" } == null
    }

    // WI-4 (BP25): the brightness path must canonicalize the on/off arg the same way the toggle
    // path does. A truthy-variant / garbage OFF arg ("false", "0", "no", "disable") with a positive
    // brightness must NOT invert into an ON write. The toggle path already uses canonOnOff(); the
    // brightness path previously used a literal `nl == "off"` check that only matched the exact
    // string "off", so any other off-form turned the nightlight ON.
    // NON-VACUITY: reverting to `if (nl == "off") br = 0` leaves br positive for these inputs,
    // so nightLightSwitch becomes 1 (ON) and the assertions go RED.
    @Unroll
    def "WI-4: setNightlight('#offArg', 70) canonicalizes to OFF (brightness 0, nightLightSwitch 0), not an inverted ON"() {
        given:
        state.deviceType = "LUH-M101S-WEUR"

        when: "a truthy-variant/garbage off arg arrives with a positive brightness"
        driver.setNightlight(offArg, 70)

        then: "brightness path forces brightness 0 + nightLightSwitch 0 (OFF), never an ON write"
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 0
        call.data.nightLightSwitch == 0

        where:
        offArg << ["false", "0", "no", "disable"]
    }

    // -------------------------------------------------------------------------
    // No warm mist: driver has no setWarmMistLevel command
    // -------------------------------------------------------------------------

    def "driver has no setWarmMistLevel method (1000S has no warm mist hardware)"() {
        when:
        driver.setWarmMistLevel(2)

        then:
        thrown(MissingMethodException)
    }

    // -------------------------------------------------------------------------
    // Info HTML: local variables only (no device.currentValue race; BP#7)
    // -------------------------------------------------------------------------

    def "applyStatus sets info attribute with local variable values"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: "auto", humidity: 55,
                                        targetHumidity: 60, virtualLevel: 4,
                                        waterLacksState: 0, waterTankLifted: 0,
                                        autoStopSwitch: 1, autoStopState: 0, screenState: 1]]
        when:
        driver.applyStatus(status)

        then:
        def info = lastEventValue("info")
        info != null
        info.contains("55")   // humidity
        info.contains("60")   // target humidity
        info.contains("4")    // mist level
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
    // BP24-B regression guard: setMistLevel from off-state triggers auto-on
    // OasisMist 1000S V2-family payload: {powerSwitch:1, switchIdx:0}
    // This test MUST FAIL on pre-fix code and PASS on post-fix code.
    // -------------------------------------------------------------------------

    def "setMistLevel from off-state triggers on() via ensureSwitchOn() (BP24-B)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            powerSwitch: 0, humidity: 42, targetHumidity: 55,
            virtualLevel: 5, mistLevel: 5, workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0,
            autoStopSwitch: 1, autoStopState: 0,
            screenSwitch: 0, screenState: 0
        ]
        driver.applyStatus([code: 0, result: offData])
        testParent.allRequests.clear()

        when: "setMistLevel called while device is off"
        driver.setMistLevel(5)

        then: "setSwitch(powerSwitch:1) was sent — V2-family payload (auto-on via ensureSwitchOn)"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null
        onReq.data.switchIdx == 0
    }

    // ---- BP25: setNightlight toggle path (nightlight-variant gate-guarded) ----

    def "BP25: setNightlight('ON') toggle path sends nightLightSwitch:1, not 0 (BP25 regression guard)"() {
        // Pre-fix: (onOff == "on") where onOff="ON" evaluates false → nlSwitch=0 (wrong).
        // Post-fix: toLowerCase() normalizes "ON"→"on" → nlSwitch=1.
        // setNightlight is gated behind isNightlightVariant(): requires state.deviceType == "LUH-M101S-WEUR".
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-M101S-WEUR"

        when: "toggle-only path (no brightness arg)"
        driver.setNightlight("ON")

        then: "setNightLightStatus sent with nightLightSwitch:1 (on)"
        def req = testParent.allRequests.find { it.method == "setNightLightStatus" }
        req != null
        req.data.nightLightSwitch == 1

        and: "emitted nightlightOn event is 'on'"
        lastEventValue("nightlightOn") == "on"
    }

    def "BP25: setNightlight('OFF') toggle path sends nightLightSwitch:0 (BP25 regression guard)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-M101S-WEUR"

        when:
        driver.setNightlight("OFF")

        then: "setNightLightStatus sent with nightLightSwitch:0 (off)"
        def req = testParent.allRequests.find { it.method == "setNightLightStatus" }
        req != null
        req.data.nightLightSwitch == 0
    }

    // -------------------------------------------------------------------------
    // setNightlight brightness (2nd param) uses parseLevelOrNull, so a non-numeric
    // value routes to the on/off toggle path (honoring onOff) instead of coercing to
    // 0 and inverting an explicit "on" into an OFF write. The garbage-input regression
    // specs live in the BP28 section above; the specs below confirm a genuinely-numeric
    // brightness (including a truncating decimal) still reaches the API on the
    // brightness path. RULE37 is first-param-only by design; this 2nd-param behavior
    // is gated by these Spock specs instead of lint.
    // -------------------------------------------------------------------------

    def "BP26: setNightlight('on', 50) happy path — numeric brightness reaches API unchanged"() {
        // Baseline: confirms the brightness path works correctly with a valid numeric input.
        // parseLevelOrNull(50) → 50; Math.max(0, Math.min(100, 50)) = 50; nlSwitch = 1.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-M101S-WEUR"

        when:
        driver.setNightlight("on", 50)

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness      == 50
        req.data.nightLightSwitch == 1
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setMistLevel with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setMistLevel('#badInput') does not throw and does not make a setVirtualLevel API call (OasisMist 1000S)"() {
        // parseLevelOrNull() returns null for non-numeric inputs ("abc", "", true); setMistLevel
        // then logs a warning and returns without calling off() or sending anything (BP28: garbage
        // is ignored, the device is left unchanged). Mist-level API method is 'setVirtualLevel'.
        given: "device is on so the auto-on guard doesn't confuse the assertion"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "nothing was sent to the cloud (no mist write, no off())"
        testParent.allRequests.isEmpty()

        and: "no setVirtualLevel API call"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()

        and: "no mist write under ANY method name (method-agnostic: no request carries the mist payload)"
        testParent.allRequests.every { !(it.data instanceof Map && it.data.containsKey("virtualLevel")) }

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setMistLevel('5.7') does not throw and makes a setVirtualLevel API call with truncated value (5) (OasisMist 1000S)"() {
        // safeIntArg("5.7") → 5 (truncation). Math.max(1, Math.min(9, 5)) = 5 → cloud call made.
        // OasisMist 1000S uses API method 'setVirtualLevel', payload {levelIdx, virtualLevel, levelType}.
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
    // BP26: safe numeric coercion — setHumidity with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setHumidity('#badInput') does not throw and does not make a setTargetHumidity API call (OasisMist 1000S)"() {
        // safeIntArg() maps non-numeric inputs to 0; 0 triggers the p<=0 guard → logWarn + return.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setTargetHumidity API call"
        testParent.allRequests.findAll { it.method == "setTargetHumidity" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setHumidity('5.7') does not throw and makes a setTargetHumidity API call with clamped value (30) (OasisMist 1000S)"() {
        // safeIntArg("5.7") → 5. 5 > 0 so the rejection guard is skipped;
        // Math.max(30, Math.min(80, 5)) = 30 (clamped to minimum). OasisMist 1000S uses camelCase.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setTargetHumidity API call was made with targetHumidity=30 (5 clamped to minimum)"
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.targetHumidity == 30
    }

    def "BP26: setNightlight('on', '55.7') does not throw; brightness truncates to 55, nightLightSwitch=1"() {
        // parseLevelOrNull("55.7") → BigDecimal("55.7").intValue() = 55 (truncation, a genuinely-numeric value).
        // Math.max(0, Math.min(100, 55)) = 55. nlSwitch = (55>0)?1:0 = 1.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-M101S-WEUR"

        when:
        driver.setNightlight("on", "55.7")

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness       == 55
        req.data.nightLightSwitch == 1
    }

    // -------------------------------------------------------------------------
    // BP25-truthy: doSet* shared-helper path (setDisplay / setAutoStop delegators)
    // These methods delegate to LevoitHumidifierLib doSetDisplayScreenSwitch /
    // doSetAutoStopSwitch.  The truthy-canon ternary in the shared helpers must
    // emit "on" (not "true") and send the correct integer payload.
    // These specs MUST FAIL if value: canon is reverted to value: val in
    // LevoitHumidifierLib doSetDisplayScreenSwitch or doSetAutoStopSwitch.
    // -------------------------------------------------------------------------

    def "BP25-truthy: setDisplay('true') sends screenSwitch:1 and emits 'on' (doSet* path)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setDisplay("true")

        then: "API call sent with screenSwitch:1"
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.screenSwitch == 1

        and: "emitted attribute is canonical 'on', not raw 'true'"
        lastEventValue("displayOn") == "on"
    }

    def "BP25-truthy: setAutoStop('true') sends autoStopSwitch:1 and emits 'on' (doSet* path)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setAutoStop("true")

        then: "API call sent with autoStopSwitch:1"
        def req = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        req != null
        req.data.autoStopSwitch == 1

        and: "emitted attribute is canonical 'on', not raw 'true'"
        lastEventValue("autoStopEnabled") == "on"
    }

    // -------------------------------------------------------------------------
    // BP28 regression guard: non-numeric mist value must NOT turn device off.
    // Non-vacuity: (a) FAILS on pre-fix (safeIntArg("garbage",0)->0->off());
    // PASSES post-fix (parseLevelOrNull->null->ignore). (b) guards explicit-0 contract.
    // -------------------------------------------------------------------------

    def "setMistLevel('garbage') is ignored — no off(), no cloud command (BP28)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when: "setMistLevel called with a non-numeric typo"
        driver.setMistLevel("garbage")

        then: "nothing was sent to the cloud (no off(), no mist command)"
        testParent.allRequests.isEmpty()
    }

    def "setMistLevel(0) still calls off() (BP28 explicit-0 contract preserved)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when: "setMistLevel(0) is called"
        driver.setMistLevel(0)

        then: "off() (setSwitch) was sent"
        testParent.allRequests.find { it.method == "setSwitch" } != null

        and: "no setVirtualLevel mist command was sent"
        testParent.allRequests.every { it.method != "setVirtualLevel" }

        and: "no mist write under ANY method name (method-agnostic: no request carries the mist payload)"
        testParent.allRequests.every { !(it.data instanceof Map && it.data.containsKey("virtualLevel")) }
    }

    // -------------------------------------------------------------------------
    // BP24 SHOULD-ON: setMode from off-state turns the device on (v2.9).
    // NON-VACUITY: deleting the ensureSwitchOn() line in setMode makes the on()
    // assertion go RED (no setSwitch powerSwitch=1 fires; expected revert -> RED).
    // -------------------------------------------------------------------------

    def "BP24: setMode('auto') from off-state turns the device on before the mode command"() {
        given: "device is off, turningOn flag clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when: "setMode('auto') is called on an off device"
        driver.setMode("auto")

        then: "on() fired — setSwitch with powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the mode command (setHumidityMode) was sent with workMode='auto'"
        def modeReq = testParent.allRequests.find { it.method == "setHumidityMode" }
        modeReq != null
        modeReq.data.workMode == "auto"
    }

    def "BP24: invalid mode on an off device does NOT auto-power it on (validate-before-on)"() {
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when: "an invalid mode is sent"
        driver.setMode("turbo")

        then: "no on() fired (validation rejected before ensureSwitchOn)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no mode command was sent"
        testParent.allRequests.find { it.method == "setHumidityMode" } == null
    }
}
