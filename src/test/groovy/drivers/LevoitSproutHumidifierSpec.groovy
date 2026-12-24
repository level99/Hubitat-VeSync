package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitSproutHumidifier.groovy (Levoit Sprout Humidifier).
 *
 * Covers:
 *   Bug Pattern #1  -- 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  -- envelope peel handles single-wrap and double-wrap (defensive)
 *   Bug Pattern #6  -- mist level clamped to 0 when device is off (virtualLevel retained by API)
 *   Bug Pattern #12 -- pref-seed fires on null, preserves false, fires once
 *   Happy path      -- full applyStatus from canonical fixture emits expected events
 *
 *   Switch payload   -- on() produces setSwitch with {powerSwitch:1, switchIdx:0}
 *                    -- NOT {enabled:true, id:0} (VeSyncHumid200300S class difference)
 *   Mode write-path  -- setMode("auto") sends {workMode:'autoPro'} (Sprout mist_modes mapping)
 *                    -- NOT 'auto' (OasisMist 1000S) NOT 'humidity' (LV600S Hub Connect)
 *                    -- setMode("sleep") sends {workMode:'sleep'}
 *                    -- setMode("manual") sends {workMode:'manual'}
 *                    -- field name is 'workMode' NOT 'mode' (VeSyncHumid200300S old API)
 *   Mode read-path   -- 'autoPro' normalizes to user-facing 'auto'
 *                    -- 'auto' and 'humidity' also normalize defensively (firmware variance)
 *   Mist API method  -- setMistLevel(2) sends API method 'setVirtualLevel'
 *                    -- NOT 'virtualLevel' (a method name the VeSync cloud rejects)
 *   Mist payload     -- {levelIdx:0, virtualLevel:2, levelType:'mist'}
 *                    -- NOT {id, level, type} (VeSyncHumid200300S old API)
 *   Mist range       -- clamps to 1-2 (Sprout is 2-level hardware; NOT 1-9)
 *   Target humidity  -- setHumidity(55) sends {targetHumidity:55} camelCase top-level
 *   Child lock       -- setChildLock('on') sends setChildLock {childLockSwitch:1}
 *   Auto-stop        -- setAutoStop('on') sends setAutoStopSwitch {autoStopSwitch:1}
 *   Drying mode      -- setDryingMode('on') sends setDryingMode {autoDryingSwitch:1}
 *   Drying read      -- autoDryingSwitch from dryingMode sub-object
 *   Nightlight write -- setNightlight sends setLightStatus {brightness, colorTemperature, nightLightSwitch}
 *                    -- colorTemperature in K (2000-3500)
 *                    -- NOT setNightLight string enum (that's the purifier nightlight API)
 *   Nightlight read  -- nightLight.nightLightSwitch + brightness + colorTemperature parsed
 *   Filter life      -- filterLifePercent + hepaFilterLifePercent emitted
 *   Temperature      -- temperature divided by 10 (F*10 in response)
 *   No warm mist     -- no setWarmMistLevel command (Sprout has no warm mist hardware)
 */
class LevoitSproutHumidifierSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitSproutHumidifier.groovy"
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
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        def result = driver.update(status, null)

        then:
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is also callable"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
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
        given:
        def deviceData = [powerSwitch: 1, workMode: "manual", humidity: 45, targetHumidity: 55,
                          mistLevel: 2, virtualLevel: 2, waterLacksState: 0, waterTankLifted: 0,
                          autoStopSwitch: 1, autoStopState: 0, screenSwitch: 1, screenState: 1,
                          childLockSwitch: 0, filterLifePercent: 85, hepaFilterLifePercent: 78]
        def status = [code: 0, result: deviceData]

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch")   == "on"
        lastEventValue("mode")     == "manual"
        lastEventValue("mistLevel") == 2
        noExceptionThrown()
    }

    def "applyStatus handles double-wrapped response defensively (Bug Pattern #3)"() {
        given:
        def deviceData = [powerSwitch: 1, workMode: "autoPro", humidity: 55, targetHumidity: 60,
                          mistLevel: 1, virtualLevel: 1, waterLacksState: 0, waterTankLifted: 0,
                          autoStopSwitch: 1, autoStopState: 0, screenSwitch: 1, screenState: 1,
                          childLockSwitch: 0, filterLifePercent: 85, hepaFilterLifePercent: 78]
        def status = [code: 0, result: [code: 0, result: deviceData]]

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "on"
        lastEventValue("mode")   == "auto"
        noExceptionThrown()
    }

    def "applyStatus converts temperature to °C on a Celsius hub (°F passthrough on a Fahrenheit hub)"() {
        // API returns F × 10; the emit must honor location.temperatureScale (wrong on °C hubs / EU-AUS
        // SKUs). 717 -> 71.7°F -> 22.1°C. Pre-fix emitted the raw 71.7 with a hardcoded °F unit.
        given: "hub configured for Celsius"
        driver.metaClass.getLocation = { -> [temperatureScale: "C"] as Object }

        when:
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45, temperature: 717]])

        then: "temperature is converted to Celsius (22.1) with the Celsius unit"
        def ev = testDevice.events.reverse().find { it.name == "temperature" }
        Math.abs((ev.value as Double) - 22.1d) < 0.05d
        // Assert the scale LETTER (ASCII, encoding-robust) rather than the exact degree glyph:
        // the Spock harness reads driver source with a different charset than it compiles this
        // spec, so a literal "\u00b0C" comparison is flaky. The converted value + the C/F letter are
        // what the localization fix guarantees; both flip if the conversion is reverted.
        ev.unit?.endsWith("C")

        when: "hub configured for Fahrenheit"
        driver.metaClass.getLocation = { -> [temperatureScale: "F"] as Object }
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45, temperature: 717]])

        then: "temperature passes through as °F (71.7) with unit °F"
        def ev2 = testDevice.events.reverse().find { it.name == "temperature" }
        Math.abs((ev2.value as Double) - 71.7d) < 0.05d
        ev2.unit?.endsWith("F")
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #6: mist level 0 when device is off
    // -------------------------------------------------------------------------

    def "applyStatus clamps mistLevel to 0 when switch is off (Bug Pattern #6)"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_off as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")    == "off"
        (fixture.responses.device_off as Map).virtualLevel == 2   // confirm fixture has retained value
        lastEventValue("mistLevel") == 0                           // driver must clamp to 0
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires once when descriptionTextEnable is null (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = null
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45,
                                        targetHumidity: 55, virtualLevel: 1, waterLacksState: 0,
                                        waterTankLifted: 0, autoStopSwitch: 1, autoStopState: 0,
                                        screenState: 1, childLockSwitch: 0]]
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
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45,
                                        targetHumidity: 55, virtualLevel: 1, waterLacksState: 0,
                                        waterTankLifted: 0, autoStopSwitch: 1, autoStopState: 0,
                                        screenState: 1, childLockSwitch: 0]]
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
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45,
                                        targetHumidity: 55, virtualLevel: 1, waterLacksState: 0,
                                        waterTankLifted: 0, autoStopSwitch: 1, autoStopState: 0,
                                        screenState: 1, childLockSwitch: 0]]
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
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("switch")          == "on"
        lastEventValue("mode")            == "manual"
        lastEventValue("humidity")        == 45
        lastEventValue("targetHumidity")  == 55
        lastEventValue("mistLevel")       == 2
        lastEventValue("waterLacks")      == "no"
        lastEventValue("displayOn")       == "on"
        lastEventValue("autoStopEnabled") == "on"
        lastEventValue("autoStopReached") == "no"
        lastEventValue("childLock")       == "off"
        lastEventValue("filterLife")      == 85
        lastEventValue("hepaFilterLife")  == 78
    }

    def "applyStatus auto mode (workMode=autoPro) normalizes to 'auto'"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_auto_mode as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("mode")   == "auto"
        lastEventValue("switch") == "on"
    }

    def "applyStatus sleep mode fixture sets mode=sleep, display=off"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_sleep_mode as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("mode")      == "sleep"
        lastEventValue("displayOn") == "off"
    }

    // -------------------------------------------------------------------------
    // Mode read-path normalization
    // -------------------------------------------------------------------------

    @Unroll
    def "applyStatus workMode='#rawMode' normalizes to user-facing 'auto'"() {
        given:
        def status = [code: 0, result: [powerSwitch: 1, workMode: rawMode, humidity: 50,
                                        targetHumidity: 55, virtualLevel: 1, waterLacksState: 0,
                                        waterTankLifted: 0, autoStopSwitch: 1, autoStopState: 0, screenState: 1]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("mode") == "auto"

        where:
        rawMode << ["autoPro", "auto"]  // 'auto' is the defensive firmware variant
    }

    // -------------------------------------------------------------------------
    // Switch payload: {powerSwitch, switchIdx} NOT {enabled, id}
    // -------------------------------------------------------------------------

    def "on() sends setSwitch with {powerSwitch:1, switchIdx:0}"() {
        when:
        driver.on()

        then:
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call != null
        call.data.powerSwitch == 1
        call.data.switchIdx   == 0
        !call.data.containsKey("enabled")
        !call.data.containsKey("id")
    }

    def "off() sends setSwitch with {powerSwitch:0, switchIdx:0}"() {
        when:
        driver.off()

        then:
        def call = testParent.allRequests.find { it.method == "setSwitch" }
        call.data.powerSwitch == 0
        call.data.switchIdx   == 0
    }

    // -------------------------------------------------------------------------
    // Mode write-path: {workMode: 'autoPro'} for auto (NOT 'auto', NOT 'humidity')
    // -------------------------------------------------------------------------

    def "setMode('auto') sends workMode='autoPro' (Sprout mist_modes canonical)"() {
        when:
        driver.setMode("auto")

        then:
        def call = testParent.allRequests.find { it.method == "setHumidityMode" }
        call != null
        call.data.workMode == "autoPro"
        !call.data.containsKey("mode")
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
    // Mist level: API method 'setVirtualLevel', payload {levelIdx, virtualLevel, levelType}
    // Range 1-2 only (2-level hardware)
    // -------------------------------------------------------------------------

    def "setMistLevel sends API method 'setVirtualLevel' (NOT 'virtualLevel')"() {
        when:
        driver.setMistLevel(2)

        then:
        def call = testParent.allRequests.find { it.method == "setVirtualLevel" }
        call != null
        testParent.allRequests.find { it.method == "virtualLevel" } == null
    }

    def "setMistLevel(2) sends {levelIdx:0, virtualLevel:2, levelType:'mist'}"() {
        when:
        driver.setMistLevel(2)

        then:
        def call = testParent.allRequests.find { it.method == "setVirtualLevel" }
        call != null
        call.data.levelIdx     == 0
        call.data.virtualLevel == 2
        call.data.levelType    == "mist"
        !call.data.containsKey("id")
        !call.data.containsKey("level")
        !call.data.containsKey("type")
    }

    def "setMistLevel(0) routes to off() (SwitchLevel setLevel(0) convention)"() {
        when:
        driver.setMistLevel(0)

        then: "setSwitch off was sent, no setVirtualLevel call"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" }.isEmpty()
    }

    def "setMistLevel(1) passes through as the minimum valid level (Sprout floor)"() {
        given: "device is on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(1)

        then:
        def calls = testParent.allRequests.findAll { it.method == "setVirtualLevel" }
        calls.size() == 1
        calls[0].data.virtualLevel == 1
    }

    def "setMistLevel(9) clamps to 2 (Sprout 2-level ceiling — NOT 9 like Classic 300S)"() {
        given: "device is on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(9)   // above max → 2 (Sprout max is 2, not 9)

        then:
        def calls = testParent.allRequests.findAll { it.method == "setVirtualLevel" }
        calls.size() == 1
        calls[0].data.virtualLevel == 2
    }

    // -------------------------------------------------------------------------
    // Target humidity
    // -------------------------------------------------------------------------

    def "setHumidity(55) sends {targetHumidity:55}"() {
        when:
        driver.setHumidity(55)

        then:
        def call = testParent.allRequests.find { it.method == "setTargetHumidity" }
        call != null
        call.data.targetHumidity == 55
    }

    def "setHumidity clamps to 30-80 range"() {
        when:
        driver.setHumidity(20)
        driver.setHumidity(90)

        then:
        def calls = testParent.allRequests.findAll { it.method == "setTargetHumidity" }
        calls[0].data.targetHumidity == 30
        calls[1].data.targetHumidity == 80
    }

    // -------------------------------------------------------------------------
    // Child lock
    // -------------------------------------------------------------------------

    def "setChildLock('on') sends setChildLock {childLockSwitch:1}"() {
        when:
        driver.setChildLock("on")

        then:
        def call = testParent.allRequests.find { it.method == "setChildLock" }
        call != null
        call.data.childLockSwitch == 1
    }

    def "setChildLock('off') sends {childLockSwitch:0}"() {
        when:
        driver.setChildLock("off")

        then:
        def call = testParent.allRequests.find { it.method == "setChildLock" }
        call.data.childLockSwitch == 0
    }

    // -------------------------------------------------------------------------
    // Auto-stop
    // -------------------------------------------------------------------------

    def "setAutoStop('on') sends setAutoStopSwitch {autoStopSwitch:1}"() {
        when:
        driver.setAutoStop("on")

        then:
        def call = testParent.allRequests.find { it.method == "setAutoStopSwitch" }
        call != null
        call.data.autoStopSwitch == 1
    }

    // -------------------------------------------------------------------------
    // Drying mode
    // -------------------------------------------------------------------------

    def "setDryingMode('on') sends setDryingMode {autoDryingSwitch:1}"() {
        when:
        driver.setDryingMode("on")

        then:
        def call = testParent.allRequests.find { it.method == "setDryingMode" }
        call != null
        call.data.autoDryingSwitch == 1
    }

    def "setDryingMode('off') sends {autoDryingSwitch:0}"() {
        when:
        driver.setDryingMode("off")

        then:
        def call = testParent.allRequests.find { it.method == "setDryingMode" }
        call.data.autoDryingSwitch == 0
    }

    def "applyStatus reads dryingEnabled from dryingMode sub-object"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_drying_mode_active as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("dryingEnabled") == "on"
    }

    // -------------------------------------------------------------------------
    // Nightlight write-path: setLightStatus {brightness, colorTemperature, nightLightSwitch}
    // NOTE: Humidifier nightlight uses setLightStatus (NOT setNightLight -- that's the purifier)
    // -------------------------------------------------------------------------

    def "setNightlight('on') with no args sends setLightStatus {brightness:100, colorTemperature:3500, nightLightSwitch:1}"() {
        given: "no brightness is known yet (fresh state and device per feature)"
        assert state.nightlightLastBrightness == null
        assert testDevice.currentValue("nightlightBrightness") == null

        when:
        driver.setNightlight("on")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 1
        call.data.brightness       == 100   // default when on + no brightness arg + none known
        call.data.colorTemperature == 3500
        // Must NOT call setNightLight (that's purifier)
        testParent.allRequests.find { it.method == "setNightLight" } == null
    }

    def "setNightlight('on', 80, 2700) sends {brightness:80, colorTemperature:2700, nightLightSwitch:1}"() {
        when:
        driver.setNightlight("on", 80, 2700)

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 80
        call.data.colorTemperature == 2700
        call.data.nightLightSwitch == 1
    }

    // Off keeps the brightness (pyvesync 3.5.1 _set_nightlight_state): off sends
    // nightLightSwitch:0 with the last known brightness, or 100 when none is known;
    // "on" with no brightness restores it. Fixture: tests/pyvesync-fixtures/LEH-B381S.yaml
    // turn_off_nightlight = {brightness:100, colorTemperature:3500, nightLightSwitch:0}.

    def "setNightlight('off') with no known brightness sends {brightness:100, colorTemperature:3500, nightLightSwitch:0}"() {
        when:
        driver.setNightlight("off")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness       == 100
        call.data.colorTemperature == 3500
        call.data.nightLightSwitch == 0
        lastEventValue("nightlightOn") == "off"
    }

    def "setNightlight('off') sends the last brightness with nightLightSwitch:0, not brightness 0"() {
        given: "the nightlight is on at brightness 40"
        driver.setNightlight("on", 40)
        testParent.allRequests.clear()

        when:
        driver.setNightlight("off")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 0
        call.data.brightness       == 40
        lastEventValue("nightlightBrightness") == 40
    }

    def "setNightlight off then on with no brightness restores the prior brightness"() {
        given: "the nightlight is on at brightness 30, then switched off"
        driver.setNightlight("on", 30)
        driver.setNightlight("off")
        testParent.allRequests.clear()

        when:
        driver.setNightlight("on")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 1
        call.data.brightness       == 30
    }

    def "setNightlight on restores the cloud-reported brightness even after a poll reports brightness 0 while off"() {
        given: "the cloud reports the light on at 80, then off with brightness 0"
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual",
                                              nightLight: [nightLightSwitch: 1, brightness: 80, colorTemperature: 2700]]])
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual",
                                              nightLight: [nightLightSwitch: 0, brightness: 0, colorTemperature: 2700]]])
        testParent.allRequests.clear()

        when:
        driver.setNightlight("on")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 1
        call.data.brightness       == 80
    }

    def "setNightlight('off', 60) sends and remembers the explicit brightness"() {
        when:
        driver.setNightlight("off", 60)
        driver.setNightlight("on")

        then:
        def calls = testParent.allRequests.findAll { it.method == "setLightStatus" }
        calls.size() == 2
        calls[0].data.nightLightSwitch == 0
        calls[0].data.brightness       == 60
        calls[1].data.nightLightSwitch == 1
        calls[1].data.brightness       == 60
    }

    def "a poll reporting the light off at a positive brightness does not overwrite the remembered level"() {
        given: "the nightlight is set on at 40, then off"
        driver.setNightlight("on", 40)
        driver.setNightlight("off")

        and: "the cloud then reports it off at brightness 100 (pyvesync's own off payload shape)"
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual",
                                              nightLight: [nightLightSwitch: 0, brightness: 100, colorTemperature: 3500]]])
        testParent.allRequests.clear()

        and: "the polled attribute reads the remembered level while the light is off"
        assert lastEventValue("nightlightBrightness") == 40

        when:
        driver.setNightlight("on")

        then: "the attribute never showed the cloud's off-state 100 (the poll showed the remembered 40)"
        !testDevice.events.findAll { it.name == "nightlightBrightness" }*.value.contains(100)

        and: "the light comes back at 40, not 100"
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 1
        call.data.brightness       == 40
    }

    def "a poll reporting the light off at brightness 0 keeps nightlightBrightness at the remembered level"() {
        given: "the nightlight is set on at 40, then off"
        driver.setNightlight("on", 40)
        driver.setNightlight("off")

        when: "the cloud reports it off at brightness 0"
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual",
                                              nightLight: [nightLightSwitch: 0, brightness: 0, colorTemperature: 3500]]])

        then: "the attribute shows the level it comes back at, not 0"
        lastEventValue("nightlightOn")         == "off"
        lastEventValue("nightlightBrightness") == 40
    }

    def "a poll reporting the light on emits the cloud brightness and remembers it"() {
        given: "the nightlight was set on at 40"
        driver.setNightlight("on", 40)

        when: "the cloud reports it on at 70 (changed in the VeSync app)"
        driver.applyStatus([code: 0, result: [powerSwitch: 1, workMode: "manual",
                                              nightLight: [nightLightSwitch: 1, brightness: 70, colorTemperature: 3500]]])

        then:
        lastEventValue("nightlightBrightness") == 70
        state.nightlightLastBrightness == 70
    }

    def "setNightlight('on') falls back to the nightlightBrightness attribute when state holds no level"() {
        given: "state has no remembered level but the attribute reads 60 (e.g. upgraded from an older driver)"
        assert state.nightlightLastBrightness == null
        testDevice.sendEvent(name: "nightlightBrightness", value: 60)

        when:
        driver.setNightlight("on")

        then:
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.nightLightSwitch == 1
        call.data.brightness       == 60
    }

    def "Save Preferences (updated) keeps the remembered nightlight brightness"() {
        given: "the nightlight was set on at 35"
        driver.setNightlight("on", 35)
        testParent.allRequests.clear()

        and: "the attribute holds a different level, so only the preserved state can yield 35"
        testDevice.sendEvent(name: "nightlightBrightness", value: 80)

        when: "preferences are saved (updated() runs state.clear())"
        driver.updated()
        driver.setNightlight("on")

        then:
        state.nightlightLastBrightness == 35
        def call = testParent.allRequests.find { it.method == "setLightStatus" }
        call != null
        call.data.brightness == 35
    }

    // -------------------------------------------------------------------------
    // Nightlight read-path: nightLight sub-object with colorTemperature
    // -------------------------------------------------------------------------

    def "applyStatus parses nightLight sub-object including colorTemperature"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_nightlight_on as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("nightlightOn")         == "on"
        lastEventValue("nightlightBrightness") == 80
        lastEventValue("nightlightColorTemp")  == 2700
    }

    def "applyStatus nightlight off emits nightlightOn=off"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then: "an off light reported at brightness 0 shows the level it comes back at (100: none known yet)"
        lastEventValue("nightlightOn")         == "off"
        lastEventValue("nightlightBrightness") == 100
    }

    // -------------------------------------------------------------------------
    // Filter life and temperature
    // -------------------------------------------------------------------------

    def "applyStatus emits filterLife and hepaFilterLife from fixture"() {
        given:
        def fixture = loadYamlFixture("LEH-B381S-WUS.yaml")
        def deviceData = fixture.responses.device_on_manual_canonical as Map

        when:
        driver.applyStatus([code: 0, result: deviceData])

        then:
        lastEventValue("filterLife")     == 85
        lastEventValue("hepaFilterLife") == 78
    }

    def "applyStatus divides temperature by 10 (F*10 raw value)"() {
        given: "temperature=720 in response means 72.0°F"
        def status = [code: 0, result: [powerSwitch: 1, workMode: "manual", humidity: 45,
                                        targetHumidity: 55, virtualLevel: 1, waterLacksState: 0,
                                        waterTankLifted: 0, autoStopSwitch: 1, autoStopState: 0,
                                        screenState: 1, childLockSwitch: 0, temperature: 720]]
        when:
        driver.applyStatus(status)

        then:
        lastEventValue("temperature") == 72.0
    }

    // -------------------------------------------------------------------------
    // No warm mist
    // -------------------------------------------------------------------------

    def "driver has no setWarmMistLevel method (Sprout has no warm mist hardware)"() {
        when:
        driver.setWarmMistLevel(2)

        then:
        thrown(MissingMethodException)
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
    // Sprout V2-family payload: {powerSwitch:1, switchIdx:0}
    // This test MUST FAIL on pre-fix code and PASS on post-fix code.
    // -------------------------------------------------------------------------

    def "setMistLevel from off-state triggers on() via ensureSwitchOn() (BP24-B)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            powerSwitch: 0, humidity: 45, targetHumidity: 55,
            virtualLevel: 2, mistLevel: 2, workMode: "manual",
            waterLacksState: 0, waterTankLifted: 0,
            autoStopSwitch: 1, autoStopState: 0,
            screenSwitch: 0, screenState: 0,
            childLockSwitch: 0, filterLifePercent: 85, hepaFilterLifePercent: 78
        ]
        driver.applyStatus([code: 0, result: offData])
        testParent.allRequests.clear()

        when: "setMistLevel called while device is off"
        driver.setMistLevel(2)

        then: "setSwitch(powerSwitch:1) was sent — V2-family payload (auto-on via ensureSwitchOn)"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.powerSwitch == 1 }
        onReq != null
        onReq.data.switchIdx == 0
    }

    // ---- BP25: setNightlight (3-param: onOff, brightness, colorTemp) ----

    def "BP25: setNightlight('ON') with no brightness sends nightLightSwitch:1 (not 0) (BP25 regression guard)"() {
        // Pre-fix: (onOff == "on" && br > 0) where onOff="ON" evaluates false → nlSwitch=0 (wrong).
        // Post-fix: toLowerCase() normalizes "ON"→"on" → on branch, br defaults to 100 → nlSwitch=1.
        given:
        settings.descriptionTextEnable = false

        when: "setNightlight called with uppercase 'ON' and no brightness"
        driver.setNightlight("ON")

        then: "setLightStatus sent with nightLightSwitch:1 (on)"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.nightLightSwitch == 1

        and: "nightlightOn event emitted as 'on'"
        lastEventValue("nightlightOn") == "on"
    }

    def "BP25: setNightlight('OFF') sends nightLightSwitch:0 (BP25 regression guard)"() {
        // Off keeps the brightness (100 when none is known), so the switch value alone
        // distinguishes off from on here.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightlight("OFF")

        then: "setLightStatus sent with nightLightSwitch:0 (off) and the default brightness"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.nightLightSwitch == 0
        req.data.brightness == 100

        and: "nightlightOn event emitted as 'off'"
        lastEventValue("nightlightOn") == "off"
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setMistLevel with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setMistLevel('#badInput') does not throw and does not make a setVirtualLevel (mist) API call (Sprout Humidifier)"() {
        // safeIntArg() maps non-numeric inputs to 0; 0 triggers the lvl<=0 guard → off() path.
        // Sprout uses setVirtualLevel with {levelIdx, virtualLevel, levelType:'mist'}.
        given: "device is on so the auto-on guard doesn't confuse the assertion"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setVirtualLevel (mist) API call"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" && it.data.levelType == "mist" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setMistLevel('5.7') does not throw and makes a setVirtualLevel API call with truncated value (2, clamped to Sprout max)"() {
        // safeIntArg("5.7") → 5 (truncation). Math.max(1, Math.min(2, 5)) = 2 (Sprout max is 2).
        given: "device is on"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setVirtualLevel API call was made with virtualLevel=2 (5.7 truncated to 5, clamped to Sprout max 2)"
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.levelType == "mist" }
        req != null
        req.data.virtualLevel == 2
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setHumidity with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setHumidity('#badInput') does not throw and does not make a setTargetHumidity API call (Sprout Humidifier)"() {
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

    def "BP26: setHumidity('5.7') does not throw and makes a setTargetHumidity API call with clamped value (30) (Sprout Humidifier)"() {
        // safeIntArg("5.7") → 5. 5 > 0 so the rejection guard is skipped;
        // Math.max(30, Math.min(80, 5)) = 30 (clamped to minimum). Sprout uses camelCase targetHumidity.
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

    // -------------------------------------------------------------------------
    // BP26: safe numeric coercion — setNightlight brightness + colorTemp (2nd + 3rd params)
    // RULE37 is first-param-only by design; non-first-param coercions are gated
    // by Spock regression specs instead of lint. setNightlight brightness/colorTemp
    // is the canonical worked example of this pattern for multi-param methods.
    // -------------------------------------------------------------------------

    def "BP26: setNightlight('on', 80, 2700) happy path — both numeric params reach API unchanged"() {
        // Baseline: confirms safeIntArg correctly passes-through valid numeric inputs.
        // safeIntArg(80, 0) = 80; safeIntArg(2700, 3500) = 2700; nlSwitch=1.
        when:
        driver.setNightlight("on", 80, 2700)

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness        == 80
        req.data.colorTemperature  == 2700
        req.data.nightLightSwitch  == 1
    }

    def "BP26: setNightlight('on', '#badBr') does not throw; garbage brightness coerces to fallback 0 then promoted to 50"() {
        // safeIntArg("abc"/""/true → fallback 0) → Math.max(0,Math.min(100,0)) = 0 → br=0.
        // nl="on", not-off branch: br==0 → promoted to 50 (Sprout's "turn on with no brightness" default).
        // colorTemp: null → skips safeIntArg → null → in on-branch: ct = ct ?: 3500 = 3500.
        // nlSwitch = ("on"=="on" && 50>0) ? 1 : 0 = 1.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightlight("on", badBr)

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness       == 50
        req.data.colorTemperature == 3500
        req.data.nightLightSwitch == 1

        where:
        badBr << ["abc", true]
    }

    // A blank Rule Machine slot ("" or whitespace) is "not given", like null: the nightlight
    // comes back at the remembered level, which it does not overwrite. It used to coerce to 0,
    // take the 50 floor and store 50 as the remembered level.
    def "setNightlight('on', '#blank') restores the remembered brightness and keeps it"() {
        given: "the remembered level is 35"
        settings.descriptionTextEnable = false
        state.nightlightLastBrightness = 35

        when:
        driver.setNightlight("on", blank)

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.brightness == 35
        req.data.nightLightSwitch == 1
        state.nightlightLastBrightness == 35

        where:
        blank << ["", "   "]
    }

    def "setNightlight('on', 60, '') treats a blank color temperature as not given (3500 K)"() {
        when:
        driver.setNightlight("on", 60, "")

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.brightness == 60
        req.data.colorTemperature == 3500
    }

    def "setDryingMode logs the Dry Mode: Power Off setting and writes autoDryingSwitch"() {
        given:
        settings.descriptionTextEnable = true

        when:
        driver.setDryingMode("on")

        then:
        testParent.allRequests.find { it.method == "setDryingMode" }?.data == [autoDryingSwitch: 1]
        testLog.infos.any { it.contains("Dry Mode: Power Off set: on") }
    }

    def "BP26: setNightlight('on', '55.7') does not throw; brightness truncates to 55"() {
        // safeIntArg("55.7", 0) → BigDecimal("55.7").intValue() = 55 (truncation).
        // Math.max(0, Math.min(100, 55)) = 55. br=55, not 0 → not promoted. nlSwitch=1.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightlight("on", "55.7")

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness       == 55
        req.data.nightLightSwitch == 1
    }

    def "BP26: setNightlight('on', 50, 'abc') does not throw; garbage colorTemp coerces to fallback 3500"() {
        // safeIntArg("abc", 3500) → fallback 3500. Math.max(2000, Math.min(3500, 3500)) = 3500.
        // brightness=50: safeIntArg(50, 0) = 50; not promoted (br!=0). nlSwitch=1.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightlight("on", 50, "abc")

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness       == 50
        req.data.colorTemperature == 3500
        req.data.nightLightSwitch == 1
    }

    def "BP26: setNightlight('on', 50, '2750.9') does not throw; colorTemp truncates to 2750"() {
        // safeIntArg("2750.9", 3500) → BigDecimal("2750.9").intValue() = 2750 (truncation).
        // Math.max(2000, Math.min(3500, 2750)) = 2750 (within range, no clamping).
        // brightness=50 unchanged; nlSwitch=1.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightlight("on", 50, "2750.9")

        then:
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness       == 50
        req.data.colorTemperature == 2750
        req.data.nightLightSwitch == 1
    }

    // -------------------------------------------------------------------------
    // C3 idempotency gate: setDryingMode suppresses redundant API calls
    // Both-ways: remove the C3 gate in setDryingMode → these specs FAIL; restore → PASS.
    // -------------------------------------------------------------------------

    def "C3: setDryingMode('on') is a no-op when dryingEnabled is already 'on'"() {
        // The C3 gate prevents a redundant cloud call when the attribute already matches.
        given: "dryingEnabled attribute is already 'on'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "dryingEnabled", value: "on"])

        when: "setDryingMode called with the same value"
        driver.setDryingMode("on")

        then: "no setDryingMode API call was made"
        testParent.allRequests.findAll { it.method == "setDryingMode" }.isEmpty()
    }

    def "C3: setDryingMode('on') makes an API call when dryingEnabled is 'off'"() {
        // The C3 gate must NOT suppress the call when the value differs.
        given: "dryingEnabled attribute is 'off'"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "dryingEnabled", value: "off"])

        when: "setDryingMode called with 'on'"
        driver.setDryingMode("on")

        then: "a setDryingMode API call was made"
        def req = testParent.allRequests.find { it.method == "setDryingMode" }
        req != null
        req.data.autoDryingSwitch == 1
    }

    def "C3: setDryingMode normalizes 'ON' to 'on' before emitting the event"() {
        // BP25 fix: the event value must be the normalized lowercase string, not the raw parameter.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "dryingEnabled", value: "off"])

        when:
        driver.setDryingMode("ON")

        then: "event value is lowercase 'on'"
        lastEventValue("dryingEnabled") == "on"
    }

    @Unroll
    def "BP25-truthy: setDryingMode('#truthyInput') sends autoDryingSwitch:1 and emits 'on'"() {
        // Pre-fix: v = raw input; sendEvent(value: raw). Post-fix: canon="on"; sendEvent(value:"on").
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "dryingEnabled", value: "off"])

        when:
        driver.setDryingMode(truthyInput)

        then: "API call sent with autoDryingSwitch:1"
        def req = testParent.allRequests.find { it.method == "setDryingMode" }
        req != null
        req.data.autoDryingSwitch == 1

        and: "emitted attribute is canonical 'on', not raw '${truthyInput}'"
        lastEventValue("dryingEnabled") == "on"

        where:
        truthyInput << ["true", "1"]
    }

    @Unroll
    def "BP25-truthy: setChildLock('#truthyInput') sends childLockSwitch:1 and emits 'on'"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setChildLock(truthyInput)

        then:
        def req = testParent.allRequests.find { it.method == "setChildLock" }
        req != null
        req.data.childLockSwitch == 1
        lastEventValue("childLock") == "on"

        where:
        truthyInput << ["true", "1"]
    }

    def "BP25-truthy: C3 gate suppresses setDryingMode when dryingEnabled='on' and input is 'true'"() {
        given:
        testDevice.events.add([name: "dryingEnabled", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setDryingMode("true")

        then: "C3 gate suppressed the call because canon=='on'==currentValue"
        testParent.allRequests.findAll { it.method == "setDryingMode" }.isEmpty()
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

        then: "nothing was sent to the cloud (no off(), no setVirtualLevel)"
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

        and: "the mode command (setHumidityMode) was sent with wire workMode='autoPro'"
        def modeReq = testParent.allRequests.find { it.method == "setHumidityMode" }
        modeReq != null
        modeReq.data.workMode == "autoPro"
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

    def "on() power-write failure during a known outage is DEBUG-suppressed, not ERROR/recorded (BP22)"() {
        given: "the parent reports a known network outage and the cloud write fails"
        settings.descriptionTextEnable = false
        settings.debugOutput = true
        testParent.networkUnreachable = true
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.on()

        then: "the power-on write was attempted"
        testParent.allRequests.find { it.method == "setSwitch" } != null

        and: "the failure is DEBUG-suppressed (BP22), not ERROR spam or a diagnostics record"
        !testLog.errors.any { it.contains("Power on failed") }
        (state.errorHistory == null) || (state.errorHistory.isEmpty())
    }

    def "off() power-write failure during a known outage is DEBUG-suppressed, not ERROR/recorded (BP22)"() {
        given: "the parent reports a known network outage and the cloud write fails"
        settings.descriptionTextEnable = false
        settings.debugOutput = true
        testParent.networkUnreachable = true
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.off()

        then: "the power-off write was attempted"
        testParent.allRequests.find { it.method == "setSwitch" } != null

        and: "the failure is DEBUG-suppressed (BP22), not ERROR spam or a diagnostics record"
        !testLog.errors.any { it.contains("Power off failed") }
        (state.errorHistory == null) || (state.errorHistory.isEmpty())
    }
}
