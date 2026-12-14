package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitPedestalFan.groovy (Levoit Pedestal Fan LPF-R432S).
 *
 * Covers:
 *   Bug Pattern #1  — 3-signature update() method set (0-arg/1-arg/2-arg all callable)
 *   Bug Pattern #3  — defensive envelope peel: single-wrap, double-wrap, null all handled
 *   Bug Pattern #4  — setLevel uses {levelIdx, levelType, manualSpeedLevel}, NOT {id, type, level}
 *                     Bonus: setSpeed(13) and setSpeed(0) rejected with logError + no API call
 *   Bug Pattern #6  — speed="off" when powerSwitch=0, even if manualSpeedLevel != 0
 *   Bug Pattern #12 — pref-seed: null->true on first applyStatus; preserves false; fires once
 *   Happy path      — full applyStatus from canonical fixture emits expected events for all attributes
 *   Switch payload  — on()/off() produce {powerSwitch:1|0, switchIdx:0}; humidifier shape rejected
 *   Mode reverse-mapping (HA finding #d) — setMode("sleep") sends {workMode:"advancedSleep"};
 *                     response "advancedSleep" emits mode="sleep"; all 4 modes (normal/turbo/eco/sleep)
 *                     round-trip correctly
 *   Method names    — setMode produces setFanMode (NOT setTowerFanMode);
 *                     update() uses getFanStatus (NOT getTowerFanStatus);
 *                     oscillation uses setOscillationStatus (NOT setOscillationSwitch)
 *   Temperature /10 — fixture has temperature:750; emitted temperature event = 75.0. Edge: 0 -> no event
 *   Oscillation toggles — setHorizontalOscillation/setVerticalOscillation produce correct payloads
 *   Oscillation ranges  — setHorizontalRange/setVerticalRange produce correct payloads with state:1
 *   setChildLock        — v2.4 addition: setChildLock with {childLock:1|0} (iter #1; Sister-Switch REFUTED on live hardware); read attr from fixture
 *   setTimer/cancelTimer — DEFERRED to v2.5+: both payload guesses refuted on live hardware (HTTP 200, inner -1)
 *   runOscillationCalibration / setSleepPreference / setLevelMemory — DEFERRED to v2.5+ (refuted on live hardware)
 *   setHighTemperatureThreshold / setHighTemperatureReminder — DEFERRED to v2.5+ (refuted on live hardware)
 *   NIT 1 toggle pattern — state.lastSwitchSet populated/unset paths
 *   sleepPreferenceType + oscillation coordinate/range nested fields — read from response
 */
class LevoitPedestalFanSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitPedestalFan.groovy"
    }

    @Override
    Map defaultSettings() {
        // descriptionTextEnable null simulates first-install-before-Save state
        // that triggers the pref-seed path (Bug Pattern #12).
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 3-signature update() methods
    // -------------------------------------------------------------------------

    def "update() no-arg self-fetch calls getFanStatus API (NOT getTowerFanStatus)"() {
        given: "default state"

        when: "update() no-arg is called"
        driver.update()

        then: "getFanStatus was sent to the API (Pedestal Fan-specific read method)"
        def req = testParent.allRequests.find { it.method == "getFanStatus" }
        req != null
        noExceptionThrown()

        and: "getTowerFanStatus was NOT called (Tower Fan method -- wrong for Pedestal Fan)"
        testParent.allRequests.findAll { it.method == "getTowerFanStatus" }.size() == 0
    }

    def "update(status) 1-arg parent callback is callable (Bug Pattern #1)"() {
        given: "a single-wrapped Pedestal Fan status response"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        def result = driver.update(status)

        then:
        result == true
        noExceptionThrown()
    }

    def "update(status, nightLight) 2-arg parent callback is callable (Bug Pattern #1)"() {
        given: "a single-wrapped Pedestal Fan status response"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        def status = v2StatusEnvelope(deviceData)

        when: "parent calls update(status, null) -- Pedestal Fan has no nightlight hardware"
        def result = driver.update(status, null)

        then: "method exists and returns without MissingMethodException"
        result == true
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #3: Defensive envelope peel
    // -------------------------------------------------------------------------

    def "applyStatus handles single-wrapped (purifier-style) envelope"() {
        given: "single-wrapped status: {code:0, result:{device fields}}"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "device fields reached -- switch=on confirms dereference succeeded"
        lastEventValue("switch") == "on"
        lastEventValue("speed") != null
        lastEventValue("speed") != "off"
    }

    def "applyStatus handles double-wrapped (humidifier-style) envelope (Bug Pattern #3)"() {
        given: "double-wrapped: {code:0, result:{code:0, result:{device fields}}}"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        def doubleWrapped = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(doubleWrapped)

        then: "peel loop unwraps both layers; switch=on confirms device fields were reached"
        lastEventValue("switch") == "on"
    }

    def "applyStatus handles null status gracefully without throwing"() {
        when: "null is passed -- e.g. transient API failure returning no data"
        driver.applyStatus(null)

        then: "no exception thrown; switch defaults to off (powerSwitch null = 0)"
        noExceptionThrown()
        lastEventValue("switch") == "off"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #4: setLevel field names (V2-API names, not Core-line names)
    // -------------------------------------------------------------------------

    def "setSpeed(7) sends setLevel with {levelIdx:0, levelType:'wind', manualSpeedLevel:7} (Bug Pattern #4)"() {
        given: "device is on"
        settings.descriptionTextEnable = false

        when: "setSpeed(7) -- raw numeric speed"
        driver.setSpeed(7)

        then: "setLevel request uses V2-API field names"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.levelIdx         == 0
        req.data.levelType        == "wind"
        req.data.manualSpeedLevel == 7

        and: "legacy Core-line field names are absent"
        !req.data.containsKey("id")
        !req.data.containsKey("type")
        !req.data.containsKey("level")
    }

    def "setSpeed(13) is rejected with logError and no API call"() {
        given: "default state"

        when: "out-of-range high speed requested"
        driver.setSpeed(13)

        then: "no setLevel API request was made"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "an error was logged"
        testLog.errors.any { it.contains("13") || it.contains("invalid") || it.contains("must be") }
    }

    def "setSpeed(0) is rejected with logError and no API call"() {
        given: "default state"

        when: "out-of-range low speed requested"
        driver.setSpeed(0)

        then: "no setLevel API request was made"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "an error was logged"
        testLog.errors.any { it.contains("0") || it.contains("invalid") || it.contains("must be") }
    }

    def "BP24: setSpeed('turbo') on an off device does NOT turn it on and sends no speed command"() {
        // Regression guard: the unknown-enum reject must run BEFORE ensureSwitchOn().
        // Pre-fix, ensureSwitchOn() ran first, so setSpeed('turbo') from off powered the
        // device on and then no-op'd at the fanControlEnumToLevel==null reject -- a phantom
        // power-on with no speed set.
        // NON-VACUITY: this assertion goes RED if ensureSwitchOn() is moved back ahead of
        // the level-resolution/reject (the pre-fix ordering) — the off device would then
        // receive a setSwitch powerSwitch=1, failing the first `then` block.
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove('turningOn')

        when: "an unrecognized enum speed is requested on an off device"
        driver.setSpeed("turbo")

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no setLevel speed command was sent"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "an error was logged for the unknown enum"
        testLog.errors.any { it.contains("turbo") || it.contains("unknown") }
    }

    def "setSpeed('on') calls on() -- Hubitat FanControl capability convention (Theme A)"() {
        // Hubitat FanControl.setSpeed accepts 'on' as a valid enum value meaning 'resume at
        // prior/default speed'. Previously this fell through to the unknown-enum error path.
        given: "default state"

        when: "setSpeed('on') is called via FanControl enum path"
        driver.setSpeed("on")

        then: "setSwitch with powerSwitch=1 was sent (on() was called)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 1

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "setLevel(0) calls off() -- SwitchLevel convention (Theme B)"() {
        // Hubitat SwitchLevel says setLevel(0) means 'off' (Z-Wave dimmer convention).
        // Previously 0% mapped to levelFromPercent(0)=1 and turned the device on at level 1.
        given: "default state"

        when: "setLevel(0) is called"
        driver.setLevel(0)

        then: "setSwitch with powerSwitch=0 was sent (off() was called)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0

        and: "no setLevel API call was made (level 1 must NOT be sent)"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 0

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "setLevel(50, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given: "default state"
        settings.descriptionTextEnable = false

        when: "setLevel is called with two args (level=50, duration=30)"
        driver.setLevel(50, 30)

        then: "same API call as setLevel(50) — setLevel API request sent with manualSpeedLevel"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.containsKey("manualSpeedLevel")

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #6: speed="off" when powerSwitch=0
    // -------------------------------------------------------------------------

    def "applyStatus emits speed='off' when powerSwitch=0 even if manualSpeedLevel != 0 (Bug Pattern #6)"() {
        given: "device is off but manualSpeedLevel=5 (last-set level still in response)"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_off as Map
        assert deviceData.powerSwitch == 0
        assert deviceData.manualSpeedLevel == 5 : "fixture must have non-zero manualSpeedLevel to exercise BP#6"
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "speed='off' (NOT the last-set level string) when device is off"
        lastEventValue("speed") == "off"
        lastEventValue("switch") == "off"
    }

    def "applyStatus emits actual speed enum when powerSwitch=1 (Bug Pattern #6 complement)"() {
        given: "device is on, normal mode, speed 5"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.powerSwitch == 1
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "speed is a non-off FanControl enum string"
        lastEventValue("switch") == "on"
        lastEventValue("speed") != "off"
        lastEventValue("speed") != null
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires when descriptionTextEnable is null and sets it to true (Bug Pattern #12)"() {
        given: "first install -- descriptionTextEnable not yet committed by Hubitat"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        when:
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map))

        then: "updateSetting was called to seed descriptionTextEnable=true"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite descriptionTextEnable when user set it to false (Bug Pattern #12)"() {
        given: "user has explicitly set descriptionTextEnable=false"
        settings.descriptionTextEnable = false
        assert !state.prefsSeeded

        when:
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map))

        then: "updateSetting NOT called for descriptionTextEnable (user choice preserved)"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    def "pref-seed fires only once across multiple applyStatus calls (Bug Pattern #12)"() {
        given: "descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map)

        when: "applyStatus called twice"
        driver.applyStatus(status)
        driver.applyStatus(status)

        then: "updateSetting for descriptionTextEnable called exactly once"
        def seedCalls = testDevice.settingsUpdates.findAll { it.name == "descriptionTextEnable" }
        seedCalls.size() == 1
    }

    // -------------------------------------------------------------------------
    // Happy path: full applyStatus from canonical fixture
    // -------------------------------------------------------------------------

    def "applyStatus happy path from device_on_normal_speed5 fixture emits expected events"() {
        given: "canonical device-on, normal mode, speed 5, H-oscillation on, V-oscillation off, mute off, display on"
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "mode is normal (no reverse-mapping needed for normal)"
        lastEventValue("mode") == "normal"

        and: "speed is a FanControl enum string in 'medium' bucket (fanSpeedLevel=5)"
        lastEventValue("speed") == "medium"

        and: "horizontal oscillation is on (horizontalOscillationState=1)"
        lastEventValue("horizontalOscillation") == "on"

        and: "vertical oscillation is off (verticalOscillationState=0)"
        lastEventValue("verticalOscillation") == "off"

        and: "mute is off (muteState=0)"
        lastEventValue("mute") == "off"

        and: "display is on (screenState=1)"
        lastEventValue("displayOn") == "on"

        and: "childLock is off (childLock=0)"
        lastEventValue("childLock") == "off"

        and: "errorCode is 0"
        lastEventValue("errorCode") == 0

        and: "timerRemain is emitted (0 from fixture; mirrors Tower Fan)"
        lastEventValue("timerRemain") == 0

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // timerRemain emission (mirrors Tower Fan; regression guard for the
    // previously-orphaned declared-but-never-emitted attribute)
    // -------------------------------------------------------------------------

    def "applyStatus emits timerRemain from a response that carries a non-zero value"() {
        given: "a device-on response with an active timer (timerRemain=120)"
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = (fixture.responses.device_on_normal_speed5 as Map) + [timerRemain: 120]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "timerRemain attribute reflects the response value (was previously never emitted)"
        lastEventValue("timerRemain") == 120
    }

    // -------------------------------------------------------------------------
    // Switch payload -- on()/off() use purifier-style {powerSwitch, switchIdx}
    // -------------------------------------------------------------------------

    def "on() sends setSwitch with {powerSwitch:1, switchIdx:0}"() {
        given: "default state"

        when:
        driver.on()

        then: "setSwitch request has correct purifier-style payload"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 1
        req.data.switchIdx == 0

        and: "humidifier-style payload fields absent"
        !req.data.containsKey("enabled")
        !req.data.containsKey("id")
    }

    def "off() sends setSwitch with {powerSwitch:0, switchIdx:0}"() {
        given: "default state"

        when:
        driver.off()

        then: "setSwitch request has correct payload"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0
        req.data.switchIdx == 0
    }

    // -------------------------------------------------------------------------
    // Mode reverse-mapping (HA finding #d)
    // -------------------------------------------------------------------------

    def "setMode('sleep') sends setFanMode with workMode='advancedSleep' (HA finding #d)"() {
        given: "default state"

        when: "user calls setMode('sleep')"
        driver.setMode("sleep")

        then: "API receives 'advancedSleep' literal, NOT 'sleep'"
        def req = testParent.allRequests.find { it.method == "setFanMode" }
        req != null
        req.data.workMode == "advancedSleep"

        and: "NOT the user-facing label"
        req.data.workMode != "sleep"
    }

    def "applyStatus with workMode='advancedSleep' emits mode='sleep' event (HA finding #d)"() {
        given: "response contains workMode='advancedSleep'"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_advanced_sleep as Map
        assert deviceData.workMode == "advancedSleep"
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode attribute is 'sleep', NOT 'advancedSleep'"
        lastEventValue("mode") == "sleep"

        and: "definitely not the API literal"
        lastEventValue("mode") != "advancedSleep"
    }

    @Unroll
    def "setMode('#mode') sends setFanMode with workMode='#mode' (no reverse-mapping; eco is Pedestal Fan differentiator)"() {
        given: "default state"

        when:
        driver.setMode(mode)

        then: "API receives the mode literal unchanged"
        def req = testParent.allRequests.find { it.method == "setFanMode" }
        req != null
        req.data.workMode == mode

        where:
        mode << ["normal", "turbo", "eco"]
    }

    def "applyStatus with workMode='eco' emits mode='eco' (no reverse-mapping)"() {
        given: "response contains workMode='eco'"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_eco_mode as Map
        assert deviceData.workMode == "eco"
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode attribute is 'eco' unchanged"
        lastEventValue("mode") == "eco"
    }

    def "setMode with invalid mode logs error and makes no API call"() {
        given: "default state"

        when:
        driver.setMode("invalid-mode")

        then: "no API request was made"
        testParent.allRequests.isEmpty()

        and: "error was logged"
        testLog.errors.any { it.contains("invalid") || it.contains("must be") }
    }

    // -------------------------------------------------------------------------
    // Method name correctness assertions
    // -------------------------------------------------------------------------

    def "setMode produces setFanMode (NOT setTowerFanMode)"() {
        given: "default state"

        when: "any mode is set"
        driver.setMode("normal")

        then: "method is setFanMode, not setTowerFanMode"
        def fanReqs       = testParent.allRequests.findAll { it.method == "setFanMode" }
        def towerFanReqs  = testParent.allRequests.findAll { it.method == "setTowerFanMode" }
        def purifierReqs  = testParent.allRequests.findAll { it.method == "setPurifierMode" }
        fanReqs.size() >= 1
        towerFanReqs.size() == 0
        purifierReqs.size() == 0
    }

    def "update() self-fetch uses getFanStatus (NOT getTowerFanStatus, NOT getPurifierStatus)"() {
        given: "default state"

        when:
        driver.update()

        then:
        def pedReqs     = testParent.allRequests.findAll { it.method == "getFanStatus" }
        def towerReqs   = testParent.allRequests.findAll { it.method == "getTowerFanStatus" }
        def purReqs     = testParent.allRequests.findAll { it.method == "getPurifierStatus" }
        pedReqs.size() >= 1
        towerReqs.size() == 0
        purReqs.size() == 0
    }

    def "setHorizontalOscillation uses setOscillationStatus (NOT setOscillationSwitch)"() {
        given: "default state"

        when:
        driver.setHorizontalOscillation("on")

        then:
        def correctReqs = testParent.allRequests.findAll { it.method == "setOscillationStatus" }
        def wrongReqs   = testParent.allRequests.findAll { it.method == "setOscillationSwitch" }
        correctReqs.size() >= 1
        wrongReqs.size() == 0
    }

    def "setVerticalOscillation uses setOscillationStatus (NOT setOscillationSwitch)"() {
        given: "default state"

        when:
        driver.setVerticalOscillation("on")

        then:
        def correctReqs = testParent.allRequests.findAll { it.method == "setOscillationStatus" }
        def wrongReqs   = testParent.allRequests.findAll { it.method == "setOscillationSwitch" }
        correctReqs.size() >= 1
        wrongReqs.size() == 0
    }

    // -------------------------------------------------------------------------
    // Temperature divide-by-10 (pyvesync source vesyncfan.py:314 confirmed)
    // -------------------------------------------------------------------------

    def "applyStatus divides temperature field by 10 before emitting"() {
        given: "fixture with temperature=750 (= 75.0°F)"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.temperature == 750
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "temperature event value is 75.0 (750 / 10), NOT the raw 750"
        def tempVal = lastEventValue("temperature")
        tempVal != null
        Math.abs((tempVal as Float) - 75.0f) < 0.05f

        and: "NOT the raw integer value"
        tempVal != 750
    }

    def "info tile temperature is hub-scale (°C on a Celsius hub), matching the temperature attribute, not hardcoded °F"() {
        // Regression guard for the C5 tile bug: the info-tile temperature string went
        // through raw/10 with a hardcoded °F while the temperature ATTRIBUTE was correctly
        // hub-scaled — so on a °C hub the tile disagreed with the attribute. Both now route
        // through tempTileString()/emitTemperature() (shared hubScaleTemp()). Reverting the
        // tile to `"Temp: ${tf}°F"` makes this RED (info would contain 75.0°F, not 23.9°C).
        given: "hub configured for Celsius"
        driver.metaClass.getLocation = { -> [temperatureScale: "C"] as Object }
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.temperature == 750
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "the info tile shows the °C value+unit (23.9°C), NOT the raw Fahrenheit 75.0°F"
        def info = testDevice.events.reverse().find { it.name == "info" }?.value
        info != null
        info.contains("23.9°C")
        !info.contains("75.0°F")
        !info.contains("°F")

        and: "the info-tile temperature equals the temperature attribute value exactly"
        def ev = testDevice.events.reverse().find { it.name == "temperature" }
        info.contains("${ev.value}${ev.unit}")
    }

    def "info tile temperature is hub-scale (°F on a Fahrenheit hub), matching the temperature attribute"() {
        // Companion to the °C guard above: pins the DEFAULT (°F) branch of
        // hubScaleTemp()/tempTileString() so a future edit that broke only the °F path
        // (e.g. reverting tempTileString to hardcode °C) is caught. Reverting/breaking the
        // °F branch makes this RED (info would not contain "75°F"). Note: 750 -> a whole 75°F,
        // which the shared helper renders as "75°F" — the SAME value the temperature attribute
        // emits (the point of the fix: tile == attribute; the old tile's "75.0" disagreed with 75).
        given: "hub configured for Fahrenheit (explicit, not relying on harness default)"
        driver.metaClass.getLocation = { -> [temperatureScale: "F"] as Object }
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.temperature == 750
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "the info tile shows the °F value+unit (75°F)"
        def info = testDevice.events.reverse().find { it.name == "info" }?.value
        info != null
        info.contains("75°F")

        and: "the info-tile temperature equals the temperature attribute value exactly"
        def ev = testDevice.events.reverse().find { it.name == "temperature" }
        info.contains("${ev.value}${ev.unit}")
    }

    def "applyStatus with temperature=850 emits 85.0°F"() {
        given: "fixture with temperature=850 (high speed turbo)"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_high_speed_turbo as Map
        assert deviceData.temperature == 850
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then:
        def tempVal = lastEventValue("temperature")
        Math.abs((tempVal as Float) - 85.0f) < 0.05f
    }

    def "applyStatus with temperature=0 does NOT emit a temperature event (sanity gate)"() {
        given: "status with temperature=0 (uninitialized field sentinel)"
        def deviceData = [powerSwitch: 1, workMode: "normal", fanSpeedLevel: 3,
                          manualSpeedLevel: 3, temperature: 0, errorCode: 0,
                          horizontalOscillationState: 0, verticalOscillationState: 0,
                          muteSwitch: 0, muteState: 0, screenSwitch: 1, screenState: 1,
                          childLock: 0]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no temperature event was emitted for raw value 0"
        def tempEvents = testDevice.events.findAll { it.name == "temperature" }
        tempEvents.isEmpty()
    }

    // -------------------------------------------------------------------------
    // fan-#1: flag fields (horizontal/vertical oscillation, high-temp / smart-cleaning reminder,
    // mute, display) must be coerced via asBool(), not a bare `as Integer`. A firmware variant
    // reporting a flag as Boolean/String (true / "1") would throw mid-parse and abort applyStatus.
    // The test ALSO asserts the rendered `info` attribute so the info-HTML block downstream is
    // exercised — it references the coerced h/v-oscillation locals, so a stale/orphaned reference
    // (e.g. a removed `hOscState`/`vOscState`) throws MissingPropertyException on the sandbox.
    // NON-VACUITY: reverting these flags to `(x as Integer)` throws on the fixture below; a stale
    // `hOscState`/`vOscState` in the info block throws on the sandbox too. Both -> assertions RED.
    // -------------------------------------------------------------------------

    def "applyStatus does not throw and reads flags correctly when they arrive as String/Boolean (fan-#1)"() {
        given: "a fixture whose flag fields are String/Boolean-typed (firmware variant)"
        def deviceData = [powerSwitch: 1, workMode: "normal", fanSpeedLevel: 3,
                          manualSpeedLevel: 3, temperature: 0, errorCode: 0,
                          horizontalOscillationState: "1", verticalOscillationState: true,
                          highTemperatureReminderState: "1", smartCleaningReminderState: true,
                          oscillationCalibrationState: true,
                          muteSwitch: 0, muteState: true, screenSwitch: 1, screenState: "1",
                          childLock: 0]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no exception -- flags coerced robustly instead of a bare as-Integer cast"
        noExceptionThrown()

        and: "horizontal oscillation reads 'on' from the String '1'"
        lastEventValue("horizontalOscillation") == "on"

        and: "vertical oscillation reads 'on' from the Boolean true"
        lastEventValue("verticalOscillation") == "on"

        and: "high-temperature reminder reads 'on' from the String '1'"
        lastEventValue("highTemperatureReminder") == "on"

        and: "smart-cleaning reminder reads 'on' from the Boolean true"
        lastEventValue("smartCleaningReminder") == "on"

        and: "oscillation calibration reads 'calibrating' from the Boolean true (RULE45-widening site)"
        // This is the parenthesized-cast flag that evaded RULE45; a bare `as Integer` on the
        // Boolean below would throw and abort applyStatus.
        lastEventValue("oscillationCalibrationState") == "calibrating"

        and: "mute reads 'on' from the Boolean true (shared LevoitFanLib block)"
        lastEventValue("mute") == "on"

        and: "the info-HTML block executed and rendered the coerced h/v-oscillation locals"
        // Guards the orphaned-local regression: the info block references the coerced
        // hOscOn/vOscOn booleans; a stale `hOscState`/`vOscState` reference throws on the sandbox.
        def info = lastEventValue("info") as String
        info != null
        info.contains("H-Osc: on")
        info.contains("V-Osc: on")
        info.contains("Mute: on")
    }

    // -------------------------------------------------------------------------
    // Oscillation toggles
    // -------------------------------------------------------------------------

    def "setHorizontalOscillation('on') sends setOscillationStatus with {horizontalOscillationState:1, actType:'default'}"() {
        when:
        driver.setHorizontalOscillation("on")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.horizontalOscillationState == 1
        req.data.actType == "default"

        and: "verticalOscillationState is absent (separate payloads per axis)"
        !req.data.containsKey("verticalOscillationState")

        and: "no range fields (toggle only, no range)"
        !req.data.containsKey("left")
        !req.data.containsKey("right")
    }

    def "setHorizontalOscillation('off') sends setOscillationStatus with {horizontalOscillationState:0, actType:'default'}"() {
        when:
        driver.setHorizontalOscillation("off")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.horizontalOscillationState == 0
        req.data.actType == "default"
    }

    def "setVerticalOscillation('on') sends setOscillationStatus with {verticalOscillationState:1, actType:'default'}"() {
        when:
        driver.setVerticalOscillation("on")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.verticalOscillationState == 1
        req.data.actType == "default"

        and: "horizontalOscillationState is absent (separate payloads per axis)"
        !req.data.containsKey("horizontalOscillationState")
    }

    def "setVerticalOscillation('off') sends setOscillationStatus with {verticalOscillationState:0, actType:'default'}"() {
        when:
        driver.setVerticalOscillation("off")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.verticalOscillationState == 0
        req.data.actType == "default"
    }

    // -------------------------------------------------------------------------
    // Oscillation ranges
    // -------------------------------------------------------------------------

    def "setHorizontalRange(10, 80) produces setOscillationStatus with state:1 and left/right bounds"() {
        when:
        driver.setHorizontalRange(10, 80)

        then: "setOscillationStatus request with H state=1 and range fields"
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.horizontalOscillationState == 1    // must be ON (range requires oscillation active)
        req.data.actType == "default"
        req.data.left  == 10
        req.data.right == 80

        and: "vertical state absent (H-only payload)"
        !req.data.containsKey("verticalOscillationState")
        !req.data.containsKey("top")
        !req.data.containsKey("bottom")
    }

    def "setVerticalRange(20, 70) produces setOscillationStatus with state:1 and top/bottom bounds"() {
        when:
        driver.setVerticalRange(20, 70)

        then: "setOscillationStatus request with V state=1 and range fields"
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.verticalOscillationState == 1      // must be ON
        req.data.actType == "default"
        req.data.top    == 20
        req.data.bottom == 70

        and: "horizontal state absent (V-only payload)"
        !req.data.containsKey("horizontalOscillationState")
        !req.data.containsKey("left")
        !req.data.containsKey("right")
    }

    def "setHorizontalRange emits horizontalOscillation='on' and range attribute events"() {
        when:
        driver.setHorizontalRange(5, 90)

        then: "horizontalOscillation turns on"
        lastEventValue("horizontalOscillation") == "on"

        and: "range bounds are emitted as attributes"
        lastEventValue("oscillationLeft")  == 5
        lastEventValue("oscillationRight") == 90
    }

    def "setVerticalRange emits verticalOscillation='on' and range attribute events"() {
        when:
        driver.setVerticalRange(10, 85)

        then: "verticalOscillation turns on"
        lastEventValue("verticalOscillation") == "on"

        and: "range bounds are emitted as attributes"
        lastEventValue("oscillationTop")    == 10
        lastEventValue("oscillationBottom") == 85
    }

    // -------------------------------------------------------------------------
    // setChildLock (v2.4) — new setter command
    // -------------------------------------------------------------------------

    @Unroll
    def "setChildLock('#arg') sends setChildLock with {childLock:#expected} (v2.4 iter#1)"() {
        when:
        driver.setChildLock(arg)

        then: "setChildLock request with the expected childLock value"
        def req = testParent.allRequests.find { it.method == "setChildLock" }
        req != null
        req.data.childLock == expected

        and: "childLock event emitted"
        lastEventValue("childLock") == arg

        where:
        arg   | expected
        "on"  | 1
        "off" | 0
    }

    def "C3: setChildLock with already-current value makes no hubBypass call (Pedestal Fan)"() {
        // Regression guard: before this fix, Pedestal Fan setChildLock had no C3 gate,
        // so calling setChildLock("on") when child-lock was already on fired a redundant
        // cloud call. This test FAILS on pre-fix code (gate absent → allRequests non-empty)
        // and PASSES with the gate present.
        given: "childLock attribute is already 'on'"
        testDevice.events.add([name: "childLock", value: "on"])

        when: "setChildLock called with the same value"
        driver.setChildLock("on")

        then: "no setChildLock API call was made (C3 gate suppressed it)"
        testParent.allRequests.findAll { it.method == "setChildLock" }.isEmpty()
        noExceptionThrown()
    }

    def "C3: setChildLock with different value does make a hubBypass call (Pedestal Fan)"() {
        // Confirm the gate is a state-change guard, not a complete no-op.
        given: "childLock attribute is 'off'"
        testDevice.events.add([name: "childLock", value: "off"])

        when: "setChildLock called with 'on' (different from current)"
        driver.setChildLock("on")

        then: "setChildLock API call was made"
        testParent.allRequests.any { it.method == "setChildLock" }
    }

    def "applyStatus with childLock=1 emits childLock='on' attribute"() {
        given: "fixture with childLock=1"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_with_childLock as Map
        assert deviceData.childLock == 1
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "childLock attribute emitted with 'on'"
        lastEventValue("childLock") == "on"
    }

    def "applyStatus with childLock=0 emits childLock='off'"() {
        given: "fixture with childLock=0 (canonical)"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.childLock == 0
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("childLock") == "off"
    }

    // -------------------------------------------------------------------------
    // NIT 1 toggle pattern: state.lastSwitchSet
    // -------------------------------------------------------------------------

    def "on() seeds state.lastSwitchSet='on' and off() seeds 'off' (NIT 1)"() {
        when: "on() is called"
        driver.on()

        then: "lastSwitchSet is 'on'"
        state.lastSwitchSet == "on"

        when: "off() is called"
        driver.off()

        then: "lastSwitchSet is 'off'"
        state.lastSwitchSet == "off"
    }

    @Unroll
    def "toggle() reads state.lastSwitchSet='#lastSet' and sends setSwitch powerSwitch=#expectedPower (NIT 1)"() {
        given: "state.lastSwitchSet was seeded by a prior on()/off() call"
        state.lastSwitchSet = lastSet

        when: "toggle() is called"
        driver.toggle()

        then: "setSwitch with the inverted powerSwitch was sent"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == expectedPower

        where:
        lastSet | expectedPower
        "on"    | 0
        "off"   | 1
    }

    def "toggle() falls back to device.currentValue('switch') when state not seeded (NIT 1)"() {
        given: "state.lastSwitchSet not set; device.currentValue('switch') returns 'on'"
        assert state.lastSwitchSet == null
        testDevice.events.add([name: "switch", value: "on"])

        when: "toggle() falls back to currentValue"
        driver.toggle()

        then: "off was called (switch was on, so toggle goes to off)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0
    }

    // -------------------------------------------------------------------------
    // setSmartCleaningReminder (v2.4) — new setter
    // -------------------------------------------------------------------------

    def "setSmartCleaningReminder('off') calls setSmartCleaningReminder with {smartCleaningReminderState:0} (v2.4)"() {
        when:
        driver.setSmartCleaningReminder("off")

        then:
        def req = testParent.allRequests.find { it.method == "setSmartCleaningReminder" }
        req != null
        req.data.smartCleaningReminderState == 0

        and: "smartCleaningReminder attribute emitted"
        lastEventValue("smartCleaningReminder") == "off"
    }

    def "setSmartCleaningReminder('yes') logs error and makes no API call (invalid enum)"() {
        when:
        driver.setSmartCleaningReminder("yes")

        then:
        noExceptionThrown()
        testParent.allRequests.isEmpty()
        testLog.errors.any { it.contains("yes") || it.contains("invalid") }
    }

    // -------------------------------------------------------------------------
    // applyStatus read-side for new fields (v2.4)
    // -------------------------------------------------------------------------

    def "applyStatus with oscillationCalibrationProgress=42 emits progress attribute (v2.4)"() {
        given: "inline status map with calibration in progress"
        def deviceData = [powerSwitch: 1, workMode: "normal", fanSpeedLevel: 5,
                          manualSpeedLevel: 5, errorCode: 0,
                          horizontalOscillationState: 0, verticalOscillationState: 0,
                          muteSwitch: 0, muteState: 0, screenSwitch: 1, screenState: 1,
                          childLock: 0, temperature: 750,
                          oscillationCalibrationState: 1, oscillationCalibrationProgress: 42]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "oscillationCalibrationProgress emitted as-is"
        lastEventValue("oscillationCalibrationProgress") == 42

        and: "oscillationCalibrationState emitted as 'calibrating' (state=1)"
        lastEventValue("oscillationCalibrationState") == "calibrating"
    }

    def "applyStatus with highTemperature=750 emits 75.0°F (raw /10 convention) (v2.4)"() {
        given: "inline status map with high temperature field"
        def deviceData = [powerSwitch: 1, workMode: "normal", fanSpeedLevel: 5,
                          manualSpeedLevel: 5, errorCode: 0,
                          horizontalOscillationState: 0, verticalOscillationState: 0,
                          muteSwitch: 0, muteState: 0, screenSwitch: 1, screenState: 1,
                          childLock: 0, temperature: 750,
                          highTemperature: 750, highTemperatureReminderState: 1,
                          smartCleaningReminderState: 0]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "highTemperature attribute is 75.0 (750 / 10), NOT raw 750"
        def htVal = lastEventValue("highTemperature") as BigDecimal
        Math.abs(htVal - 75.0) < 0.05

        and: "highTemperatureReminder is 'on' (state=1)"
        lastEventValue("highTemperatureReminder") == "on"

        and: "smartCleaningReminder is 'off' (state=0)"
        lastEventValue("smartCleaningReminder") == "off"
    }

    // -------------------------------------------------------------------------
    // sleepPreferenceType nested field
    // -------------------------------------------------------------------------

    def "applyStatus exposes sleepPreferenceType from nested sleepPreference object"() {
        given: "fixture with sleepPreference.sleepPreferenceType='default'"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.sleepPreference?.sleepPreferenceType == "default"
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "sleepPreferenceType attribute event emitted"
        lastEventValue("sleepPreferenceType") == "default"
    }

    def "applyStatus with null sleepPreference does not throw"() {
        given: "fixture with sleepPreference=null"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_off as Map
        assert deviceData.sleepPreference == null
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no exception thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Oscillation coordinate + range nested fields from response
    // -------------------------------------------------------------------------

    def "applyStatus reads oscillationCoordinate yaw and pitch from response"() {
        given: "fixture with oscillationCoordinate={yaw:45, pitch:10}"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_on_normal_speed5 as Map
        assert deviceData.oscillationCoordinate?.yaw   == 45
        assert deviceData.oscillationCoordinate?.pitch == 10
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "oscillationYaw and oscillationPitch attributes are emitted"
        lastEventValue("oscillationYaw")   == 45
        lastEventValue("oscillationPitch") == 10
    }

    def "applyStatus reads oscillationRange left/right/top/bottom from response"() {
        given: "fixture with oscillation_full_range: left=5, right=95, top=10, bottom=85"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_oscillation_full_range as Map
        assert deviceData.oscillationRange?.left   == 5
        assert deviceData.oscillationRange?.right  == 95
        assert deviceData.oscillationRange?.top    == 10
        assert deviceData.oscillationRange?.bottom == 85
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "all 4 oscillation range attributes are emitted"
        lastEventValue("oscillationLeft")   == 5
        lastEventValue("oscillationRight")  == 95
        lastEventValue("oscillationTop")    == 10
        lastEventValue("oscillationBottom") == 85
    }

    def "applyStatus with null oscillationCoordinate does not throw"() {
        given: "fixture with oscillationCoordinate=null"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_off as Map
        assert deviceData.oscillationCoordinate == null
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no exception thrown"
        noExceptionThrown()
    }

    def "applyStatus with null oscillationRange does not throw"() {
        given: "fixture with oscillationRange=null"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_off as Map
        assert deviceData.oscillationRange == null
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no exception thrown"
        noExceptionThrown()
    }

    def "applyStatus device_oscillation_full_range emits H and V oscillation both on"() {
        given: "fixture with both axes oscillating"
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def deviceData = fixture.responses.device_oscillation_full_range as Map
        assert deviceData.horizontalOscillationState == 1
        assert deviceData.verticalOscillationState   == 1
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "both oscillation attributes are 'on'"
        lastEventValue("horizontalOscillation") == "on"
        lastEventValue("verticalOscillation")   == "on"
    }

    // -------------------------------------------------------------------------
    // Mute / display payloads
    // -------------------------------------------------------------------------

    @Unroll
    def "setMute('#arg') sends setMuteSwitch with {muteSwitch:#expected}"() {
        when:
        driver.setMute(arg)

        then:
        def req = testParent.allRequests.find { it.method == "setMuteSwitch" }
        req != null
        req.data.muteSwitch == expected

        where:
        arg   | expected
        "on"  | 1
        "off" | 0
    }

    @Unroll
    def "setDisplay('#arg') sends setDisplay with {screenSwitch:#expected}"() {
        when:
        driver.setDisplay(arg)

        then:
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.screenSwitch == expected

        where:
        arg   | expected
        "on"  | 1
        "off" | 0
    }

    // ---- BP18: null-arg guards across all single-string setters ----

    @Unroll
    def "#cmd(null) emits WARN and makes no API call (BP18)"() {
        when:
        driver."$cmd"(null)

        then:
        noExceptionThrown()
        testParent.allRequests.isEmpty()
        testLog.warns.any { it.contains(cmd) && it.contains("null") }

        where:
        cmd << ["setChildLock", "setSmartCleaningReminder", "setMute", "setDisplay",
                "setHorizontalOscillation", "setVerticalOscillation", "setSpeed", "setMode"]
    }

    // -------------------------------------------------------------------------
    // Info HTML (Bug Pattern #7 -- local variables, not device.currentValue)
    // -------------------------------------------------------------------------

    def "info HTML is built from local variables and contains mode and speed info (Bug Pattern #7)"() {
        given: "fresh device with no prior events"
        assert testDevice.events.isEmpty()
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map)

        when:
        driver.applyStatus(status)

        then: "info HTML is non-null and contains mode/speed content"
        def infoVal = lastEventValue("info") as String
        infoVal != null
        infoVal.contains("Mode:")
        infoVal.contains("normal")
        infoVal.contains("Speed:")
    }

    def "info HTML includes H-Osc and V-Osc status"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map)

        when:
        driver.applyStatus(status)

        then: "info HTML contains oscillation status"
        def infoVal = lastEventValue("info") as String
        infoVal.contains("H-Osc") || infoVal.contains("Osc")
    }

    def "info HTML includes temperature when non-zero"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LPF-R432S.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_normal_speed5 as Map)

        when:
        driver.applyStatus(status)

        then: "info HTML contains temperature value (75.0)"
        def infoVal = lastEventValue("info") as String
        infoVal.contains("Temp") || infoVal.contains("75")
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

    def "BP23: on() sets state.turningOn TRUE during the API call and clears it after"() {
        // on() must set state.turningOn = true BEFORE the setSwitch API call so that any
        // internal path that re-enters on() during turn-on (e.g. a speed/level command) hits
        // the `if (state.turningOn) return` re-entrance guard instead of looping back.
        //
        // NON-VACUITY: the request-time snapshot below goes RED if LevoitFanLib.on() omits
        // `state.turningOn = true`. A spec that asserts only the post-condition (cleared after
        // on() returns) would PASS even with that line deleted — that vacuity is what this
        // closes. The callback in hubBypass fires synchronously inside on()'s try block while
        // turningOn is still true, so snapshotting state.turningOn at request time observes the
        // flag mid-flight.
        given: "device is off, turningOn clear, and a request-time snapshot hook installed"
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        def turningOnAtRequestTime = null
        // Capture state.turningOn at the moment the setSwitch(power=1) request is recorded.
        // `state` is the same live Map the driver mutates (HubitatSpec injects getState), so
        // reading it here reflects the value at the instant on() issues the API call.
        def realSend = testParent.&sendBypassRequest
        testParent.metaClass.sendBypassRequest = { dev, Map payload, Closure cb ->
            if (payload.method == "setSwitch" && payload.data?.powerSwitch == 1) {
                turningOnAtRequestTime = state.turningOn
            }
            realSend(dev, payload, cb)
        }

        when: "on() completes"
        driver.on()

        then: "state.turningOn was TRUE when the setSwitch API call fired (re-entrance guard armed)"
        turningOnAtRequestTime == true

        and: "state.turningOn was cleared after on() returned (try/finally guarantee)"
        !state.containsKey("turningOn") || state.turningOn == null

        and: "switch event was emitted as on"
        lastEventValue("switch") == "on"

        cleanup:
        testParent.metaClass = null
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #24-B: setSpeed() auto-turns-on when device is off
    // -------------------------------------------------------------------------

    def "BP24-B: setSpeed(numeric) when switch is off calls on() before sending level command"() {
        // setSpeed(N) calls sendLevel(N) which goes to hubBypass — BP24-B violation pre-fix.
        // After fix: ensureSwitchOn() at top of setSpeed body turns device on first.
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when: "setSpeed is called with a numeric level on an off device"
        driver.setSpeed(5)

        then: "on() was called — setSwitch with powerSwitch=1 was sent"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null

        and: "setLevel was sent at level 5"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 5

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP24-B: setSpeed(enum) when switch is off calls on() before sending level command"() {
        // setSpeed("medium-high") resolves to level 8 via fanControlEnumToLevel then calls
        // sendLevel(8) — same BP24-B entry point as the numeric path. Regression guard.
        given: "device is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when: "setSpeed is called with an enum value on an off device"
        driver.setSpeed("medium-high")

        then: "on() was called — setSwitch with powerSwitch=1 was sent"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null

        and: "setLevel was sent at level 8 (medium-high maps to 8 via fanControlEnumToLevel)"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 8

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #24-B: cycleSpeed() auto-turns-on when device is off
    // -------------------------------------------------------------------------

    def "BP24-B: cycleSpeed() when switch is off calls on() before sending level command"() {
        // cycleSpeed() must call ensureSwitchOn() (which calls on() when device is off) before
        // advancing the fan level — same auto-on-from-off requirement as setLevel(val) (BP23).
        // Regression guard: pre-fix cycleSpeed() in LevoitFanLib called sendLevel(next) directly
        // with no ensureSwitchOn() guard, leaving the device physically off despite the speed API
        // call being accepted by the cloud.
        given: "device is off and has a known prior level"
        settings.descriptionTextEnable = false
        state.fanLevel = 5
        testDevice.events.add([name: "switch", value: "off"])

        when: "cycleSpeed() is called on an off device"
        driver.cycleSpeed()

        then: "on() was called — setSwitch with powerSwitch=1 was sent before the level command"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null

        and: "setLevel was also sent (to level 6, one step up from 5)"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 6

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP24-B: cycleSpeed() when switch is already on does NOT call on() again"() {
        // When the device is already on, cycleSpeed() must NOT re-fire on() — that would cause
        // an unnecessary setSwitch API call and could interfere with in-progress mode transitions.
        given: "device is already on at level 3"
        settings.descriptionTextEnable = false
        state.fanLevel = 3
        testDevice.events.add([name: "switch", value: "on"])

        when: "cycleSpeed() is called on an already-on device"
        driver.cycleSpeed()

        then: "setSwitch (on) was NOT sent — on() was not called"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq == null

        and: "setLevel was sent (to level 4, one step up from 3)"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 4

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "cycleSpeed() with state.fanLevel unset (null) falls back to 1 (advances to 2)"() {
        // Regression guard for the Elvis fallback in LevoitFanLib.cycleSpeed():
        //   Integer cur = state.fanLevel as Integer ?: 1
        // On a fresh install where state.fanLevel was never written, cur defaults to 1 and next
        // becomes 2. Without the ?: fallback, (null + 1) would throw NPE that the Hubitat sandbox
        // silently swallows, leaving the device at level 0 with no log signal.
        given: "device is on and state.fanLevel was never set (null)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.cycleSpeed()

        then: "setLevel was sent with manualSpeedLevel=2 (1 default + 1)"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 2

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "cycleSpeed() with state.fanLevel = 12 (max) wraps to 1"() {
        // Regression guard for the wraparound branch in LevoitFanLib.cycleSpeed():
        //   Integer next = (cur >= 12) ? 1 : (cur + 1)
        // At level 12 (max for V2 fans), advancing wraps back to 1 rather than overflowing past
        // the device's physical 1-12 range.
        given: "device is on at max level (12)"
        settings.descriptionTextEnable = false
        state.fanLevel = 12
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.cycleSpeed()

        then: "setLevel was sent with manualSpeedLevel=1 (wrap)"
        def levelReq = testParent.allRequests.find { it.method == "setLevel" }
        levelReq != null
        levelReq.data.manualSpeedLevel == 1

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Regression guards — out-of-range input clamping
    // -------------------------------------------------------------------------

    def "setHorizontalRange(-10, 200) clamps to (0, 90) — out-of-range inputs rejected gracefully"() {
        // Device angular range is 0-90 horizontal (live-verified on LPF-R432S-AUS).
        // safeIntArg(val, 0, 0, 90) clamps each bound.
        when:
        driver.setHorizontalRange(-10, 200)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.left  == 0    // -10 clamped to 0
        req.data.right == 90   // 200 clamped to 90 (horizontal max)
        noExceptionThrown()
    }

    def "setVerticalRange(-10, 200) clamps to (0, 120) — out-of-range inputs rejected gracefully"() {
        // Device angular range is 0-120 vertical (live-verified on LPF-R432S-AUS).
        when:
        driver.setVerticalRange(-10, 200)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.top    == 0    // -10 clamped to 0
        req.data.bottom == 120  // 200 clamped to 120 (vertical max)
        noExceptionThrown()
    }

    def "setHorizontalRange valid in-bounds values pass through unchanged"() {
        when:
        driver.setHorizontalRange(10, 80)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.left  == 10
        req.data.right == 80
    }

    // -------------------------------------------------------------------------
    // #249 regression guards — device angular maxima H 0-90 / V 0-120.
    // Load-bearing: each FAILs if the clamp reverts to the old 0-100 bound.
    // -------------------------------------------------------------------------

    def "setVerticalRange(75, 120) preserves 120 — NOT truncated to 100 (#249)"() {
        when:
        driver.setVerticalRange(75, 120)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.top    == 75
        req.data.bottom == 120   // would be 100 if clamp reverted to old 0-100 bound
        lastEventValue("oscillationBottom") == 120
    }

    def "setVerticalRange(75, 130) clamps to vertical max 120 (#249)"() {
        when:
        driver.setVerticalRange(75, 130)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.bottom == 120   // 130 clamped to vertical max
    }

    def "setHorizontalRange(0, 100) clamps old-max 100 to new horizontal max 90 (#249)"() {
        // Discriminating: 100 is unclamped under the old 0-100 bound (RED on revert),
        // clamped to 90 under the corrected 0-90 bound. 90 inclusivity is covered by the
        // (0,110)→90 spec below.
        when:
        driver.setHorizontalRange(0, 100)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.left  == 0
        req.data.right == 90
    }

    def "setHorizontalRange(0, 110) clamps to horizontal max 90 (#249)"() {
        when:
        driver.setHorizontalRange(0, 110)

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.right == 90   // 110 clamped to horizontal max
    }

    // -------------------------------------------------------------------------
    // #127 BP24 NO-ON regression guards — the 4 Pedestal oscillation/range setters
    // must NOT auto-power-on the device when called from off (NO-ON classification:
    // oscillation is a preference, cloud accepts-but-doesn't-persist while off).
    // Each goes RED if someone later adds ensureSwitchOn() to the setter.
    // Also assert the off-state INFO fires (informational; command is still sent).
    // -------------------------------------------------------------------------

    def "setHorizontalRange from off does NOT auto-power-on (BP24 NO-ON) and notes off-state (#127)"() {
        given: "device is off"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.setHorizontalRange(10, 80)

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "the oscillation command was still sent (send & let the cloud decide)"
        testParent.allRequests.find { it.method == "setOscillationStatus" } != null

        and: "the off-state INFO note fired"
        testLog.infos.any { it.contains("will apply when the fan is powered on") }
    }

    def "setVerticalRange from off does NOT auto-power-on (BP24 NO-ON) and notes off-state (#127)"() {
        given: "device is off"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.setVerticalRange(20, 90)

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "the oscillation command was still sent"
        testParent.allRequests.find { it.method == "setOscillationStatus" } != null

        and: "the off-state INFO note fired"
        testLog.infos.any { it.contains("will apply when the fan is powered on") }
    }

    def "setHorizontalOscillation('on') from off does NOT auto-power-on (BP24 NO-ON) and notes off-state (#127)"() {
        given: "device is off; horizontalOscillation currently off so C3 gate does not suppress the call"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])
        testDevice.events.add([name: "horizontalOscillation", value: "off"])

        when:
        driver.setHorizontalOscillation("on")

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "the oscillation command was still sent"
        testParent.allRequests.find { it.method == "setOscillationStatus" } != null

        and: "the off-state INFO note fired"
        testLog.infos.any { it.contains("will apply when the fan is powered on") }
    }

    def "setVerticalOscillation('on') from off does NOT auto-power-on (BP24 NO-ON) and notes off-state (#127)"() {
        given: "device is off; verticalOscillation currently off so C3 gate does not suppress the call"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "switch", value: "off"])
        testDevice.events.add([name: "verticalOscillation", value: "off"])

        when:
        driver.setVerticalOscillation("on")

        then: "no on() — no setSwitch powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "the oscillation command was still sent"
        testParent.allRequests.find { it.method == "setOscillationStatus" } != null

        and: "the off-state INFO note fired"
        testLog.infos.any { it.contains("will apply when the fan is powered on") }
    }

    // -------------------------------------------------------------------------
    // C3 idempotency gates: oscillation + smartCleaningReminder
    // Both-ways: remove a C3 gate → the matching spec FAILs; restore → PASS.
    // -------------------------------------------------------------------------

    def "C3: setHorizontalOscillation('on') is a no-op when horizontalOscillation is already 'on'"() {
        given: "horizontalOscillation attribute is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "horizontalOscillation", value: "on"])

        when:
        driver.setHorizontalOscillation("on")

        then: "no setOscillationStatus API call was made"
        testParent.allRequests.findAll { it.method == "setOscillationStatus" }.isEmpty()
    }

    def "C3: setHorizontalOscillation('on') makes an API call when horizontalOscillation is 'off'"() {
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "horizontalOscillation", value: "off"])

        when:
        driver.setHorizontalOscillation("on")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.horizontalOscillationState == 1
    }

    def "C3: setVerticalOscillation('off') is a no-op when verticalOscillation is already 'off'"() {
        given: "verticalOscillation attribute is already 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "verticalOscillation", value: "off"])

        when:
        driver.setVerticalOscillation("off")

        then: "no setOscillationStatus API call was made"
        testParent.allRequests.findAll { it.method == "setOscillationStatus" }.isEmpty()
    }

    def "C3: setVerticalOscillation('on') makes an API call when verticalOscillation is 'off'"() {
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "verticalOscillation", value: "off"])

        when:
        driver.setVerticalOscillation("on")

        then:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.verticalOscillationState == 1
    }

    def "C3: setSmartCleaningReminder('on') is a no-op when smartCleaningReminder is already 'on'"() {
        given: "smartCleaningReminder attribute is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "smartCleaningReminder", value: "on"])

        when:
        driver.setSmartCleaningReminder("on")

        then: "no setSmartCleaningReminder API call was made"
        testParent.allRequests.findAll { it.method == "setSmartCleaningReminder" }.isEmpty()
    }

    def "C3: setSmartCleaningReminder('on') makes an API call when smartCleaningReminder is 'off'"() {
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "smartCleaningReminder", value: "off"])

        when:
        driver.setSmartCleaningReminder("on")

        then:
        def req = testParent.allRequests.find { it.method == "setSmartCleaningReminder" }
        req != null
        req.data.smartCleaningReminderState == 1
    }

    // ---- C3 idempotency gate: setMute (via doSetMuteSwitch in LevoitFanLib) ----
    // Both-ways: remove the C3 gate in doSetMuteSwitch → these specs FAIL; restore → PASS.

    def "C3: setMute('on') is a no-op when mute is already 'on' (LevoitFanLib doSetMuteSwitch)"() {
        given: "mute attribute is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mute", value: "on"])

        when:
        driver.setMute("on")

        then: "no setMuteSwitch API call was made"
        testParent.allRequests.findAll { it.method == "setMuteSwitch" }.isEmpty()
    }

    def "C3: setMute('on') makes an API call when mute is 'off' (LevoitFanLib doSetMuteSwitch)"() {
        given: "mute attribute is 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "mute", value: "off"])

        when:
        driver.setMute("on")

        then: "a setMuteSwitch API call was made"
        def req = testParent.allRequests.find { it.method == "setMuteSwitch" }
        req != null
        req.data.muteSwitch == 1
    }

    // ---- C3 idempotency gate: setDisplay (via doSetDisplayScreenSwitch in LevoitFanLib) ----
    // Both-ways: remove the C3 gate in doSetDisplayScreenSwitch → these specs FAIL; restore → PASS.

    def "C3: setDisplay('off') is a no-op when displayOn is already 'off' (LevoitFanLib doSetDisplayScreenSwitch)"() {
        given: "displayOn attribute is already 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "displayOn", value: "off"])

        when:
        driver.setDisplay("off")

        then: "no setDisplay API call was made"
        testParent.allRequests.findAll { it.method == "setDisplay" }.isEmpty()
    }

    def "C3: setDisplay('on') makes an API call when displayOn is 'off' (LevoitFanLib doSetDisplayScreenSwitch)"() {
        given: "displayOn attribute is 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "displayOn", value: "off"])

        when:
        driver.setDisplay("on")

        then: "a setDisplay API call was made"
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.screenSwitch == 1
    }

    def "BP26: setHorizontalRange('#badLeft', '#badRight') does not throw (safeIntArg coerces garbage to 0, API call made with 0)"() {
        // Non-numeric inputs must not throw NumberFormatException; safeIntArg coerces as follows:
        //   "abc" → fallback 0 → clamped 0 → API call with left=0, right=0
        //   ""    → fallback 0 → clamped 0 → API call with left=0, right=0
        //   true  → "true" not numeric → fallback 0 → clamped 0 → API call with left=0, right=0
        // In all cases an API call IS made (0 is a valid range value); the critical guarantee
        // is no exception is thrown and swallowed by the sandbox.
        when:
        driver.setHorizontalRange(badLeft, badRight)

        then:
        noExceptionThrown()

        where:
        badLeft | badRight
        "abc"   | "abc"
        ""      | ""
        true    | true
    }

    def "BP26: setHorizontalRange('5.7', '5.7') does not throw and makes setOscillationStatus API call with truncated value (5)"() {
        // safeIntArg("5.7") → BigDecimal("5.7").intValue() = 5 (truncation, not rounding).
        // 5 is within the horizontal range 0-90, so no clamping is applied.
        // An API call IS made with left=5, right=5.
        when:
        driver.setHorizontalRange("5.7", "5.7")

        then:
        noExceptionThrown()
        and:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.left  == 5
        req.data.right == 5
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setVerticalRange with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setVerticalRange('#badTop', '#badBottom') does not throw (safeIntArg coerces garbage to 0, API call made with 0)"() {
        // Non-numeric inputs must not throw NumberFormatException; safeIntArg coerces as follows:
        //   "abc" → fallback 0 → clamped 0 → API call with top=0, bottom=0
        //   ""    → fallback 0 → clamped 0 → API call with top=0, bottom=0
        //   true  → "true" not numeric → fallback 0 → clamped 0 → API call with top=0, bottom=0
        // In all cases an API call IS made (0 is a valid range value); the critical guarantee
        // is no exception is thrown and swallowed by the sandbox.
        // setVerticalRange passes through requireNotNull before safeIntArg; null would WARN/return.
        // These tests use non-null non-numeric inputs so they reach the safeIntArg path.
        when:
        driver.setVerticalRange(badTop, badBottom)

        then:
        noExceptionThrown()

        where:
        badTop | badBottom
        "abc"  | "abc"
        ""     | ""
        true   | true
    }

    def "BP26: setVerticalRange('5.7', '5.7') does not throw and makes setOscillationStatus API call with truncated value (5)"() {
        // safeIntArg("5.7") → BigDecimal("5.7").intValue() = 5 (truncation, not rounding).
        // 5 is within the vertical range 0-120, so no clamping is applied.
        // An API call IS made with top=5, bottom=5.
        when:
        driver.setVerticalRange("5.7", "5.7")

        then:
        noExceptionThrown()
        and:
        def req = testParent.allRequests.find { it.method == "setOscillationStatus" }
        req != null
        req.data.top    == 5
        req.data.bottom == 5
    }

    // -------------------------------------------------------------------------
    // BP26: LevoitFanLib.setLevel — numeric coercion (Pedestal Fan includes LevoitFan)
    // Both-ways: revert safeIntArg in LevoitFanLib.setLevel → these specs FAIL; restore → PASS.
    // -------------------------------------------------------------------------

    @Unroll
    def "BP28: setLevel('#badInput') is ignored — no off(), no setLevel command (Pedestal Fan)"() {
        // BP28 contract: parseLevelOrNull maps "abc"/""/true to null -> ignore (device unchanged).
        // Previously safeIntArg mapped these to 0 -> off(); BP28 makes non-numeric a no-op while
        // explicit 0 still routes to off(). Fails if parseLevelOrNull is removed from LevoitFanLib.setLevel.
        given: "device is on so the auto-on guard does not confuse the assertion"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no off() and no setLevel command — non-numeric input ignored"
        testParent.allRequests.findAll { it.method == "setSwitch" }.isEmpty()
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP28: setLevel(0) still routes to off() (Pedestal Fan explicit-0 contract preserved)"() {
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        driver.setLevel(0)

        then: "off() (setSwitch) was sent and no setLevel speed command"
        testParent.allRequests.find { it.method == "setSwitch" } != null
        testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    def "BP26: setLevel('5.7') does not throw and makes a setLevel API call with truncated value (Pedestal Fan)"() {
        // safeIntArg("5.7") → 5. levelFromPercent(5) → 1. setLevel API called with manualSpeedLevel=1.
        // This test fails if safeIntArg is removed from LevoitFanLib.setLevel.
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setLevel API call was made"
        !testParent.allRequests.findAll { it.method == "setLevel" }.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP24 SHOULD-ON: setMode from off-state turns the fan on (v2.9).
    // NON-VACUITY: deleting the ensureSwitchOn() line in setMode makes the on()
    // assertion go RED (no setSwitch powerSwitch=1 fires; expected revert -> RED).
    // -------------------------------------------------------------------------

    def "BP24: setMode('normal') from off-state turns the fan on before the mode command"() {
        given: "fan is off, turningOn flag clear"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when: "setMode('normal') is called on an off fan"
        driver.setMode("normal")

        then: "on() fired — setSwitch with powerSwitch=1 was sent"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } != null

        and: "the mode command (setFanMode) was sent"
        testParent.allRequests.find { it.method == "setFanMode" } != null
    }

    def "BP24: invalid mode on an off fan does NOT auto-power it on (validate-before-on)"() {
        given: "fan is off"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        testParent.allRequests.clear()

        when: "an invalid mode is sent"
        driver.setMode("auto")

        then: "no on() fired (validation rejected before ensureSwitchOn)"
        testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 } == null

        and: "no mode command was sent"
        testParent.allRequests.find { it.method == "setFanMode" } == null
    }

    // BP30 Layer 3 (shared FanLib contract, as on the Tower Fan): within the 2 s window, a mode
    // change in between makes the repeated command a change, not a duplicate.
    private List<String> fanWrites() {
        testParent.allRequests.findAll { it.method in ["setLevel", "setFanMode"] }.collect {
            it.method == "setLevel" ? "level:${it.data.manualSpeedLevel}" : "mode:${it.data.workMode}"
        }
    }

    def "#seq within the dedup window sends #expected"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.allRequests.clear()

        when:
        seq.each { cmd -> cmd.startsWith("L") ? driver.setSpeed(cmd.substring(1) as Integer) : driver.setMode(cmd) }

        then:
        fanWrites() == expected

        where:
        seq                        | expected
        ["L5", "turbo", "L5"]      | ["level:5", "mode:turbo", "level:5"]
        ["turbo", "L5", "turbo"]   | ["mode:turbo", "level:5", "mode:turbo"]
        ["L5", "normal", "L5"]     | ["level:5", "mode:normal"]
    }

    def "setMode returns true on success and for a repeated identical write, false for a refused write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setMode("turbo")
        def dup = driver.setMode("turbo")
        testParent.cannedResponse = TestParent.innerErrorResponse()
        def refused = driver.setMode("eco")

        then:
        first == true
        dup == true
        refused == false
        fanWrites() == ["mode:turbo", "mode:eco"]
    }
}
