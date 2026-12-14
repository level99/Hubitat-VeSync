package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitOasisMist450S.groovy (Levoit OasisMist 450S Humidifier).
 *
 * Covers:
 *   Bug Pattern #1  -- 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  -- envelope peel handles single-wrap, double-wrap, and null
 *   Bug Pattern #12 -- pref-seed fires on null, preserves false, fires once
 *   Happy path      -- full applyStatus from device_on_warm_mist_level2 fixture emits
 *                      expected events for all attributes
 *   Switch payload  -- on() produces setSwitch with {enabled:true, id:0} (humidifier shape)
 *   Mist level      -- setMistLevel(5) produces setVirtualLevel with {id:0, level:5, type:'mist'}
 *   Warm-mist level -- setWarmMistLevel(2) produces setVirtualLevel with {id:0, level:2, type:'warm'}
 *                      level=0 produces type:'warm' with level:0 (warm mist off)
 *   HA finding #10  -- level=0 => warmMistEnabled='off' (guards against pyvesync 200300S bug
 *                      that sets warm_mist_enabled=True unconditionally after set_warm_level)
 *   Mode write-path -- setMode("auto") canonical-accept: payload="auto", cached as "std"
 *                   -- setMode("auto") canonical-reject, alt-accept: falls back to "humidity", cached as "alt"
 *                   -- setMode("auto") with cached "alt": goes direct to "humidity" without retry
 *                   -- updated() clears state.firmwareVariant so firmware updates are re-detected
 *   Mode read-path  -- "auto"/"autoPro"/"humidity" normalize to user-facing "auto";
 *                      "sleep"/"manual" pass through unchanged
 *   No nightlight   -- setNightLight is not a callable command; applyStatus ignores any
 *                      night_light_brightness field in the response
 *   probeNightLight -- constructs correct payload; logs SUCCESS/REJECTED based on inner code
 *   Target humidity -- setHumidity(50) produces setTargetHumidity with {target_humidity:50};
 *                      clamp floor is 40 (NOT 30) -- pyvesync issue #296, firmware rejects
 *                      values below 40 with API error 11003000
 *   Display         -- setDisplay produces setDisplay with {state: bool}
 *   Auto-stop       -- setAutoStop produces setAutomaticStop with {enabled: bool}
 *   Toggle pattern  -- state.lastSwitchSet populated -> toggle reads state; unset -> currentValue
 *   Fix 2 / DT     -- state.deviceType self-seed from getDataValue("deviceType") on first
 *                      applyStatus (for existing-deployed installs); guard preserves existing
 *                      value; WEU gate functional once seeded (setColor calls API, not no-op)
 */
class LevoitOasisMist450SSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitOasisMist450S.groovy"
    }

    @Override
    Map defaultSettings() {
        // descriptionTextEnable null simulates first-install-before-Save state
        // that triggers the pref-seed path.
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "a single-wrapped 450S status (device on, manual, mist=5, warm=2)"
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = fixture.responses.device_on_warm_mist_level2 as Map
        def status = v2StatusEnvelope(deviceData)

        when: "parent calls update(status, nightLight) with null nightLight"
        def result = driver.update(status, null)

        then: "method exists and returns without throwing MissingMethodException"
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is also callable"() {
        given:
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = fixture.responses.device_on_warm_mist_level2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        def result = driver.update(status)

        then:
        result == true
        noExceptionThrown()
    }

    def "update() no-arg self-fetch signature is callable"() {
        when: "update() is called (self-fetch -- parent will make API call)"
        driver.update()

        then: "no exception thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #3: envelope peel handles both shapes
    // -------------------------------------------------------------------------

    def "applyStatus single-wrapped: dereferences status.result to reach device fields (Bug Pattern #3)"() {
        given: "status map as parent passes it: {code:0, result:{<device fields>}}"
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = fixture.responses.device_on_warm_mist_level2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "device fields were reached -- switch=on and humidity=42 confirm dereference succeeded"
        lastEventValue("switch") == "on"
        lastEventValue("humidity") == 42
    }

    def "applyStatus double-wrapped: peel-loop reaches device fields (Bug Pattern #3 defensive)"() {
        given: "double-wrapped envelope (humidifier shape applied to 450S data)"
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = fixture.responses.device_on_warm_mist_level2 as Map
        def doubleWrapped = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(doubleWrapped)

        then: "device fields ARE correctly reached via peel loop"
        lastEventValue("switch") == "on"
        lastEventValue("humidity") == 42
    }

    def "applyStatus handles null status gracefully without throwing"() {
        when:
        driver.applyStatus(null)

        then:
        noExceptionThrown()
        // switch defaults to off (enabled=null -> false path)
        lastEventValue("switch") == "off"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires when descriptionTextEnable is null (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_warm_mist_level2 as Map)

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

        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_warm_mist_level2 as Map)

        when:
        driver.applyStatus(status)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    def "pref-seed fires only once across multiple applyStatus calls (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = null

        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_warm_mist_level2 as Map)

        when:
        driver.applyStatus(status)
        driver.applyStatus(status)

        then:
        def seedCalls = testDevice.settingsUpdates.findAll { it.name == "descriptionTextEnable" }
        seedCalls.size() == 1
    }

    // -------------------------------------------------------------------------
    // Happy path: full applyStatus from canonical fixture
    // -------------------------------------------------------------------------

    def "applyStatus happy path from device_on_warm_mist_level2 fixture emits expected events"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = fixture.responses.device_on_warm_mist_level2 as Map
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "mode is manual"
        lastEventValue("mode") == "manual"

        and: "mist level is 5"
        lastEventValue("mistLevel") == 5

        and: "humidity is 42"
        lastEventValue("humidity") == 42

        and: "targetHumidity is 50 (from configuration.auto_target_humidity)"
        lastEventValue("targetHumidity") == 50

        and: "waterLacks is 'no'"
        lastEventValue("waterLacks") == "no"

        and: "displayOn is 'on' (display=true)"
        lastEventValue("displayOn") == "on"

        and: "warmMistLevel is 2"
        lastEventValue("warmMistLevel") == 2

        and: "warmMistEnabled is 'on' (warm_level=2 > 0)"
        lastEventValue("warmMistEnabled") == "on"

        and: "humidityHigh is 'no'"
        lastEventValue("humidityHigh") == "no"

        and: "autoStopReached is 'no'"
        lastEventValue("autoStopReached") == "no"

        and: "autoStopEnabled is 'off' (configuration.automatic_stop=false)"
        lastEventValue("autoStopEnabled") == "off"

        and: "info HTML is populated"
        lastEventValue("info") != null

        and: "no nightlight events emitted (450S has no nightlight)"
        !testDevice.events.any { it.name in ["nightLight", "nightLightBrightness"] }

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "applyStatus device_off: switch=off, mistLevel=0, warmMistEnabled=off, warmMistLevel=0"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_off as Map)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "off"
        lastEventValue("mistLevel") == 0
        lastEventValue("warmMistLevel") == 0
        lastEventValue("warmMistEnabled") == "off"
    }

    def "applyStatus off-state with RETAINED nonzero mist+warm levels clamps both attrs and tile to off (Bug Pattern #6)"() {
        given: "device off (enabled=false) but API still reports retained mist_virtual_level=5 + warm_level=2"
        // NON-VACUOUS: device_off has mist_virtual_level=0 / warm_level=0, which pass with or
        // without the clamp. Override to retained nonzero values so the emitted mistLevel,
        // warmMistLevel, and the info tile depend on clampOffLevel; the guard goes RED if reverted.
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def deviceData = (fixture.responses.device_off as Map) +
            [mist_virtual_level: 5, mist_level: 5, warm_level: 2, warm_enabled: true]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "active mist + warm clamp to 0/off even though the API retains nonzero values"
        lastEventValue("switch") == "off"
        lastEventValue("mistLevel") == 0
        lastEventValue("warmMistLevel") == 0
        lastEventValue("warmMistEnabled") == "off"

        and: "info tile shows Mist: off and Warm: off (no stale L-level rendered)"
        lastEventValue("info")?.contains("Mist: off")
        lastEventValue("info")?.contains("Warm: off")
        !lastEventValue("info")?.contains("Mist: L")
        !lastEventValue("info")?.contains("Warm: L")
    }

    def "applyStatus normalizes mode='humidity' (alt-firmware auto mode) to user-facing 'auto' (v2.2 read-path)"() {
        // v2.2: 'humidity' in the API response is the alt-firmware name for auto mode
        // (pyvesync PR #505 / LUH-A602S-WEU variant). The driver normalizes it to 'auto'
        // for a consistent user-facing attribute regardless of firmware variant.
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_humidity_mode as Map)

        when:
        driver.applyStatus(status)

        then: "mode attribute is 'auto' (normalized from 'humidity' by read-path)"
        lastEventValue("switch") == "on"
        lastEventValue("mode") == "auto"
        lastEventValue("warmMistLevel") == 0
        lastEventValue("warmMistEnabled") == "off"
    }

    def "applyStatus device_warm_off: warm_level=0 -> warmMistEnabled='off' (level-derived, not field-derived)"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        // device_warm_off has warm_enabled=false, warm_level=0 (consistent, correct case)
        def status = v2StatusEnvelope(fixture.responses.device_warm_off as Map)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("warmMistLevel") == 0
        lastEventValue("warmMistEnabled") == "off"
    }

    def "applyStatus: warm_level=0 but warm_enabled=true (pyvesync-bug API state) -> warmMistEnabled='off'"() {
        given: "synthetic response simulating the pyvesync VeSyncHumid200300S bug aftermath"
        settings.descriptionTextEnable = false
        // pyvesync's set_warm_level(0) leaves warm_mist_enabled=True in its state model (bug).
        // On the next poll, the API might return warm_enabled=true with warm_level=0.
        // Our driver must derive enabled state from warm_level, NOT from warm_enabled.
        def deviceData = [
            enabled: true,
            humidity: 45,
            mist_virtual_level: 3,
            mist_level: 3,
            mode: "manual",
            water_lacks: false,
            humidity_high: false,
            automatic_stop_reach_target: false,
            warm_enabled: true,     // buggy pyvesync state
            warm_level: 0,          // actual level is 0 = off
            display: true,
            configuration: [auto_target_humidity: 50, display: true, automatic_stop: false]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "warmMistEnabled is 'off' because warm_level=0 (level-derived semantics)"
        lastEventValue("warmMistEnabled") == "off"

        and: "warmMistLevel is 0"
        lastEventValue("warmMistLevel") == 0
    }

    def "applyStatus device_water_lacks: waterLacks='yes'"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_water_lacks as Map)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("waterLacks") == "yes"
        testLog.infos.any { it.toLowerCase().contains("water") || it.toLowerCase().contains("empty") }
    }

    def "waterLacks INFO NOT logged on repeat poll when value unchanged (state-change gating)"() {
        given:
        settings.descriptionTextEnable = true
        state.lastWaterLacks = "yes"

        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_water_lacks as Map)
        int infosBefore = testLog.infos.size()

        when:
        driver.applyStatus(status)

        then:
        def newInfos = testLog.infos.drop(infosBefore)
        !newInfos.any { it.toLowerCase().contains("water") || it.toLowerCase().contains("empty") }
    }

    // -------------------------------------------------------------------------
    // Switch payload shape
    // -------------------------------------------------------------------------

    def "on() sends setSwitch with {enabled:true, id:0} -- humidifier shape, NOT purifier shape"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.on()

        then: "setSwitch was called"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null

        and: "payload uses humidifier field names"
        req.data.enabled == true
        req.data.id == 0

        and: "purifier field names are absent"
        !req.data.containsKey("powerSwitch")
        !req.data.containsKey("switchIdx")
    }

    def "off() sends setSwitch with {enabled:false, id:0} -- humidifier shape"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.off()

        then:
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.enabled == false
        req.data.id == 0
        !req.data.containsKey("powerSwitch")
    }

    // -------------------------------------------------------------------------
    // Toggle pattern (NIT 1 -- read-after-write race avoidance)
    // -------------------------------------------------------------------------

    def "toggle() reads state.lastSwitchSet when populated (state takes priority over currentValue)"() {
        given: "state.lastSwitchSet is 'on' (would have been set by a prior on() call)"
        settings.descriptionTextEnable = false
        state.lastSwitchSet = "on"

        when: "toggle() is called"
        driver.toggle()

        then: "off path was taken (setSwitch with enabled:false)"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.enabled == false
    }

    def "toggle() falls back to device.currentValue when state.lastSwitchSet is unset (first-call case)"() {
        given: "state.lastSwitchSet is unset; device.currentValue('switch') returns null/off (default)"
        settings.descriptionTextEnable = false
        // state.lastSwitchSet not seeded; testDevice.currentValue defaults to null

        when: "toggle() is called"
        driver.toggle()

        then: "on path was taken (setSwitch with enabled:true) since current is treated as 'off'"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.enabled == true
    }

    def "on() sets state.lastSwitchSet='on' after successful call"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.on()

        then:
        state.lastSwitchSet == "on"
    }

    def "off() sets state.lastSwitchSet='off' after successful call"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.off()

        then:
        state.lastSwitchSet == "off"
    }

    // -------------------------------------------------------------------------
    // Mist level payload (300S-inherited field names)
    // -------------------------------------------------------------------------

    def "setMistLevel(5) sends setVirtualLevel with {id:0, level:5, type:'mist'}"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setMistLevel(5)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "mist" }
        req != null
        req.data.id == 0
        req.data.level == 5
        req.data.type == "mist"

        and: "Superior 6000S field names absent (levelIdx, virtualLevel, levelType)"
        !req.data.containsKey("levelIdx")
        !req.data.containsKey("virtualLevel")
        !req.data.containsKey("levelType")
    }

    def "setMistLevel(1) passes through as the minimum valid level (OasisMist 450S floor)"() {
        given: "device is on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMistLevel(1)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "mist" }
        req != null
        req.data.level == 1
    }

    def "setMistLevel clamps values above 9 to 9"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setMistLevel(15)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "mist" }
        req != null
        req.data.level == 9
    }

    // -------------------------------------------------------------------------
    // Warm-mist level payload (450S-specific)
    // -------------------------------------------------------------------------

    def "setWarmMistLevel(2) sends setVirtualLevel with {id:0, level:2, type:'warm'}"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(2)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "warm" }
        req != null
        req.data.id == 0
        req.data.level == 2
        req.data.type == "warm"

        and: "type discriminator is 'warm', NOT 'mist'"
        req.data.type != "mist"
    }

    def "setWarmMistLevel(0) sends setVirtualLevel with {id:0, level:0, type:'warm'} (warm mist off)"() {
        given: "device is on (CONCERN 2 early-return skips when off+lvl=0; this tests the on-device warm-off path)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setWarmMistLevel(0)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "warm" }
        req != null
        req.data.level == 0
        req.data.type == "warm"
    }

    def "setWarmMistLevel(3) is accepted as maximum level"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(3)

        then:
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "warm" }
        req != null
        req.data.level == 3
    }

    def "setWarmMistLevel(4) is rejected with logError and NO API call"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; isolates validation scope"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(4)

        then: "no request was sent"
        testParent.allRequests.isEmpty()

        and: "error was logged mentioning level constraint"
        testLog.errors.any { it.contains("4") || it.contains("0-3") || it.contains("warm") }
    }

    def "warm type discriminator in setWarmMistLevel payload is 'warm' NOT 'mist' (cross-check)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(1)

        then:
        def warmReq = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "warm" }
        def mistReq = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "mist" }
        warmReq != null
        mistReq == null
    }

    // -------------------------------------------------------------------------
    // HA finding #10 -- level=0 means OFF (anti-pyvesync-bug assertions)
    // pyvesync VeSyncHumid200300S.set_warm_level() unconditionally sets
    // warm_mist_enabled=True after the call, even for level=0.
    // LV600S class has the correct logic: warm_mist_enabled = (warm_level > 0).
    // Our driver mirrors LV600S. These tests explicitly guard that correct behavior.
    // -------------------------------------------------------------------------

    def "setWarmMistLevel(0) -> warmMistEnabled becomes 'off' (HA finding #10 -- NOT 'on' per pyvesync bug)"() {
        given: "device is on (CONCERN 2 early-return skips when off+lvl=0; this tests the on-device warm-off path)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setWarmMistLevel(0)

        then:
        def warmOnStr = lastEventValue("warmMistEnabled")
        warmOnStr == "off"

        // Confirm it is explicitly NOT "on" -- this is the pyvesync-bug regression guard
        warmOnStr != "on"
    }

    def "setWarmMistLevel(2) -> warmMistEnabled becomes 'on' (level > 0 means enabled)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(2)

        then:
        lastEventValue("warmMistEnabled") == "on"
    }

    def "setWarmMistLevel(0) -> state.warmMistEnabled is 'off' (internal state also correct)"() {
        given: "device is on (CONCERN 2 early-return skips when off+lvl=0; this tests the on-device warm-off path)"
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setWarmMistLevel(0)

        then:
        state.warmMistEnabled == "off"
    }

    def "setWarmMistLevel(1) -> state.warmMistEnabled is 'on'"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(1)

        then:
        state.warmMistEnabled == "on"
    }

    // -------------------------------------------------------------------------
    // Mode write-path: multi-firmware try-canonical-then-fallback-with-cache
    // v2.2: 'humidity' is NOT a user-settable mode (not in command constraints).
    // However the write path transparently handles firmware variants where
    // setHumidityMode{mode:"auto"} is rejected (using "humidity" as alt payload).
    // -------------------------------------------------------------------------

    def "setMode('auto') canonical-accept: first attempt uses 'auto' payload, cached as 'std'"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; no cached firmware variant (first call)"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = true
        assert state.firmwareVariant == null

        when: "setMode('auto') called -- defaultOkResponse => inner code 0 => canonical accepted"
        driver.setMode("auto")

        then: "first request used canonical 'auto' payload"
        def req = testParent.allRequests[0]
        req != null
        req.method == "setHumidityMode"
        req.data.mode == "auto"

        and: "only one request was sent (no retry needed)"
        testParent.allRequests.size() == 1

        and: "firmwareVariant cached as 'std'"
        state.firmwareVariant == "std"

        and: "mode event emitted as 'auto'"
        lastEventValue("mode") == "auto"

        and: "workMode field absent (450S uses 'mode', not Superior 6000S 'workMode')"
        !req.data.containsKey("workMode")
    }

    def "setMode('auto') canonical-reject then alt-accept: falls back to 'humidity', cached as 'alt'"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; no cached variant; canonical 'auto' payload rejected (inner code -1)"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = true
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.setMode("auto")

        then: "two requests: first 'auto' (rejected), then 'humidity' (accepted via default OK)"
        testParent.allRequests.size() == 2
        testParent.allRequests[0].data.mode == "auto"
        testParent.allRequests[1].data.mode == "humidity"

        and: "firmwareVariant cached as 'alt'"
        state.firmwareVariant == "alt"

        and: "mode event emitted as 'auto' (user-facing, regardless of 'humidity' payload used)"
        lastEventValue("mode") == "auto"
    }

    def "setMode('auto') with cached 'alt': goes direct to 'humidity' payload without retry"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; firmwareVariant already detected as 'alt'"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = true
        state.firmwareVariant = "alt"

        when:
        driver.setMode("auto")

        then: "only one request, directly with 'humidity' payload (cache hit)"
        testParent.allRequests.size() == 1
        testParent.allRequests[0].data.mode == "humidity"

        and: "firmwareVariant remains 'alt'"
        state.firmwareVariant == "alt"

        and: "mode event emitted as 'auto'"
        lastEventValue("mode") == "auto"
    }

    def "updated() clears state.firmwareVariant so firmware updates get re-detected"() {
        given:
        settings.descriptionTextEnable = false
        state.firmwareVariant = "alt"

        when:
        driver.updated()

        then: "state cleared including firmwareVariant (via state.clear() in updated())"
        state.firmwareVariant == null
    }

    def "setMode('humidity') is REJECTED as user input -- not a valid user mode (pyvesync issue #295)"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; isolates validation scope"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setMode("humidity")

        then: "no request sent -- 'humidity' is rejected by the allow-list guard in setMode()"
        testParent.allRequests.isEmpty()

        and: "error logged"
        testLog.errors.any { it.contains("humidity") || it.contains("Invalid mode") }
    }

    def "setMode('sleep') sends setHumidityMode with {mode:'sleep'} -- no fallback logic for non-auto modes"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; isolates mode write-path scope"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setMode("sleep")

        then:
        def req = testParent.allRequests.find { it.method == "setHumidityMode" }
        req != null
        req.data.mode == "sleep"
        testParent.allRequests.size() == 1
    }

    def "setMode('manual') sends setHumidityMode with {mode:'manual'}"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setMode("manual")

        then:
        def req = testParent.allRequests.find { it.method == "setHumidityMode" }
        req != null
        req.data.mode == "manual"
    }

    def "setMode with unknown value (turbo) logs error and sends no request"() {
        given: "device is on so BP24-B ensureSwitchOn() no-ops; isolates validation scope"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setMode("turbo")

        then:
        testParent.allRequests.isEmpty()
        testLog.errors.any { it.contains("Invalid mode") || it.contains("turbo") }
    }

    // -------------------------------------------------------------------------
    // Mode read-path normalization: "auto"/"autoPro"/"humidity" -> "auto"
    // -------------------------------------------------------------------------

    @Unroll
    def "applyStatus mode='#apiMode' read-path resolves to '#expected' (#note)"() {
        given:
        settings.descriptionTextEnable = false
        def deviceData = [
            enabled: true, humidity: 50, mist_virtual_level: 3, mist_level: 3,
            mode: apiMode, water_lacks: false, humidity_high: false,
            automatic_stop_reach_target: false, warm_enabled: false, warm_level: 0,
            display: true, configuration: [auto_target_humidity: 55, display: true, automatic_stop: false]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode='#apiMode' from API resolves to user-facing '#expected'"
        lastEventValue("mode") == expected

        where:
        apiMode    | expected || note
        "humidity" | "auto"   || "alt-firmware auto alias, pyvesync PR #505"
        "autoPro"  | "auto"   || "Superior-line alias that may appear on some variants"
        "auto"     | "auto"   || "std-firmware canonical passes through"
        "sleep"    | "sleep"  || "non-auto mode passes through unchanged"
    }

    // -------------------------------------------------------------------------
    // No nightlight: explicit absence assertions
    // -------------------------------------------------------------------------

    def "applyStatus does NOT emit nightLight or nightLightBrightness events (450S has no nightlight)"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_warm_mist_level2 as Map)

        when:
        driver.applyStatus(status)

        then:
        !testDevice.events.any { it.name == "nightLight" }
        !testDevice.events.any { it.name == "nightLightBrightness" }
    }

    def "applyStatus ignores night_light_brightness field even if somehow present in response"() {
        given:
        settings.descriptionTextEnable = false
        // Inject nightlight field that some firmware might erroneously return
        def deviceData = [
            enabled: true,
            humidity: 45,
            mist_virtual_level: 3,
            mist_level: 3,
            mode: "manual",
            water_lacks: false,
            humidity_high: false,
            automatic_stop_reach_target: false,
            warm_enabled: true,
            warm_level: 2,
            display: true,
            night_light_brightness: 50,  // should be silently ignored
            configuration: [auto_target_humidity: 50, display: true, automatic_stop: false]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no nightlight events emitted despite field presence"
        !testDevice.events.any { it.name == "nightLight" }
        !testDevice.events.any { it.name == "nightLightBrightness" }

        and: "normal attributes still populated"
        lastEventValue("switch") == "on"
        lastEventValue("warmMistLevel") == 2
    }

    // -------------------------------------------------------------------------
    // Target humidity payload
    // Range: 40-80% (NOT 30-80%).
    // Device firmware rejects values below 40 with API error 11003000.
    // pyvesync's base class inherits (30, 80) which is incorrect for this model.
    // Confirmed: pyvesync issue #296; homebridge-levoit-humidifiers minHumidityLevel: 40.
    // -------------------------------------------------------------------------

    def "setHumidity(50) sends setTargetHumidity with {target_humidity:50} -- snake_case"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity(50)

        then:
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.target_humidity == 50
        !req.data.containsKey("targetHumidity")
    }

    def "setHumidity clamps values below 40 to 40 (firmware floor -- pyvesync issue #296)"() {
        given:
        settings.descriptionTextEnable = false

        when: "value below firmware floor is requested"
        driver.setHumidity(35)

        then: "clamped to 40, NOT 30 (pyvesync base class bug -- OasisMist 450S rejects <40)"
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.target_humidity == 40
        req.data.target_humidity != 35
        req.data.target_humidity != 30
    }

    def "setHumidity(25) also clamps to 40 -- well below firmware floor"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity(25)

        then:
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.target_humidity == 40
    }

    def "setHumidity clamps values above 80 to 80"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity(95)

        then:
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.target_humidity == 80
    }

    // -------------------------------------------------------------------------
    // Display payload
    // -------------------------------------------------------------------------

    def "setDisplay('on') sends setDisplay with {state:true} -- NOT screenSwitch"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setDisplay("on")

        then:
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.state == true
        !req.data.containsKey("screenSwitch")
    }

    def "setDisplay('off') sends setDisplay with {state:false}"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setDisplay("off")

        then:
        def req = testParent.allRequests.find { it.method == "setDisplay" }
        req != null
        req.data.state == false
    }

    // -------------------------------------------------------------------------
    // Auto-stop payload
    // -------------------------------------------------------------------------

    def "setAutoStop('on') sends setAutomaticStop with {enabled:true} -- NOT autoStopSwitch"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setAutoStop("on")

        then:
        def req = testParent.allRequests.find { it.method == "setAutomaticStop" }
        req != null
        req.data.enabled == true
        !req.data.containsKey("autoStopSwitch")
    }

    def "setAutoStop('off') sends setAutomaticStop with {enabled:false}"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setAutoStop("off")

        then:
        def req = testParent.allRequests.find { it.method == "setAutomaticStop" }
        req != null
        req.data.enabled == false
    }

    // -------------------------------------------------------------------------
    // Info HTML (Bug Pattern #7 guard)
    // -------------------------------------------------------------------------

    def "info HTML is built from local variables, not device.currentValue() (Bug Pattern #7 guard)"() {
        given: "fresh device with no prior events"
        assert testDevice.events.isEmpty()
        settings.descriptionTextEnable = true

        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_on_warm_mist_level2 as Map)

        when:
        driver.applyStatus(status)

        then:
        def infoVal = lastEventValue("info") as String
        infoVal != null
        infoVal.contains("Humidity:")
        infoVal.contains("42")
        infoVal.contains("Target:")
        infoVal.contains("50")
        infoVal.contains("Mode:")
        infoVal.contains("manual")
        infoVal.contains("Warm:")
        infoVal.contains("L2")
    }

    def "info HTML includes warm=off when warm_level=0"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_warm_off as Map)

        when:
        driver.applyStatus(status)

        then:
        def infoVal = lastEventValue("info") as String
        infoVal != null
        infoVal.contains("Warm:")
        infoVal.contains("off")
    }

    // -------------------------------------------------------------------------
    // Configuration block parsing
    // -------------------------------------------------------------------------

    def "targetHumidity is read from configuration.auto_target_humidity, not top-level"() {
        given:
        settings.descriptionTextEnable = false
        def deviceData = [
            enabled: true,
            humidity: 40,
            mist_virtual_level: 3,
            mist_level: 3,
            mode: "auto",
            water_lacks: false,
            humidity_high: false,
            automatic_stop_reach_target: false,
            warm_enabled: true,
            warm_level: 1,
            display: true,
            configuration: [
                auto_target_humidity: 65,
                display: true,
                automatic_stop: true
            ]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "targetHumidity is 65 (from configuration.auto_target_humidity)"
        lastEventValue("targetHumidity") == 65

        and: "autoStopEnabled is 'on' (configuration.automatic_stop=true)"
        lastEventValue("autoStopEnabled") == "on"
    }

    def "autoStopEnabled='on' when configuration.automatic_stop is true"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LUH-O451S-WUS.yaml")
        def status = v2StatusEnvelope(fixture.responses.device_off as Map)
        // device_off: configuration.automatic_stop=true

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("autoStopEnabled") == "on"
    }

    // -------------------------------------------------------------------------
    // probeNightLight (diagnostic command -- pyvesync issue #500 evidence gathering)
    // -------------------------------------------------------------------------

    def "probeNightLight constructs correct payload: method=setNightLightBrightness, data={night_light_brightness:50}"() {
        given: "descriptionTextEnable on so INFO logs flow"
        settings.descriptionTextEnable = true

        when:
        driver.probeNightLight()

        then: "setNightLightBrightness was called"
        def req = testParent.allRequests.find { it.method == "setNightLightBrightness" }
        req != null

        and: "payload uses night_light_brightness=50 (snake_case, mid-range probe value)"
        req.data.night_light_brightness == 50

        and: "no other field names (defensive: not 'brightness', not 'nightLightBrightness')"
        !req.data.containsKey("brightness")
        !req.data.containsKey("nightLightBrightness")
    }

    def "probeNightLight logs SUCCESS message (always-INFO) when inner code is 0"() {
        given: "parent returns inner code 0 (device accepted nightlight command)"
        settings.descriptionTextEnable = false  // probe uses log.info directly, bypasses logInfo gate
        // Use cannedResponse to drive inner code 0 (device accepted)
        testParent.cannedResponse = [
            status: 200,
            data: [
                code: 0,
                result: [code: 0, result: [:], traceId: "test-trace"],
                traceId: "test-trace"
            ]
        ]

        when:
        driver.probeNightLight()

        then: "SUCCESS message logged at INFO -- visible regardless of descriptionTextEnable"
        // probe() uses log.info directly (not logInfo), so descriptionTextEnable=false doesn't suppress it
        testLog.infos.any {
            it.contains("SUCCESS") || it.contains("CONFIRMED")
        }

        and: "no REJECTED message"
        !testLog.infos.any { it.contains("REJECTED") }
    }

    def "probeNightLight logs REJECTED message (always-INFO) when inner code is non-zero"() {
        given: "parent returns inner code -1 (device rejected nightlight command)"
        settings.descriptionTextEnable = false
        // Use cannedResponse to drive inner code -1 (device rejected)
        testParent.cannedResponse = [
            status: 200,
            data: [
                code: 0,
                result: [code: -1, result: [:], traceId: "test-trace"],
                traceId: "test-trace"
            ]
        ]

        when:
        driver.probeNightLight()

        then: "REJECTED message logged at INFO"
        testLog.infos.any {
            it.contains("REJECTED") || it.contains("inner code")
        }

        and: "no SUCCESS message"
        !testLog.infos.any { it.contains("SUCCESS") || it.contains("CONFIRMED") }
    }

    // =========================================================================
    // RGB nightlight (LUH-O451S-WEU only) -- runtime-gated
    // All tests in this section operate under two sub-scenarios:
    //   (a) WEU variant: state.deviceType == "LUH-O451S-WEU" -> commands execute
    //   (b) Non-WEU variant: state.deviceType == anything else -> no-op + INFO log
    // =========================================================================

    // -------------------------------------------------------------------------
    // WEU gate: all commands no-op when variant != WEU
    // -------------------------------------------------------------------------

    @Unroll
    def "#desc no-ops with INFO log when deviceType is NOT LUH-O451S-WEU (#variant)"() {
        given: "a non-WEU variant"
        settings.descriptionTextEnable = true
        state.deviceType = variant

        when:
        invoke.call(driver)

        then: "no API call sent"
        testParent.allRequests.isEmpty()

        and: "INFO log mentions unsupported / variant"
        testLog.infos.any { it.contains("not supported") || it.contains("variant") || it.contains("ignoring") }

        where:
        desc                  | variant          | invoke
        "setNightlightSwitch" | "LUH-O451S-WUS"  | { d -> d.setNightlightSwitch("on") }
        "setColor"            | "LUH-O451S-WUS"  | { d -> d.setColor([hue: 50, saturation: 100, level: 80]) }
        "setHue"              | "LUH-O601S-KUS"  | { d -> d.setHue(75) }
        "setSaturation"       | "LUH-O601S-WUS"  | { d -> d.setSaturation(50) }
    }

    def "setNightlightSwitch no-ops when state.deviceType is null (uninitialized)"() {
        given:
        settings.descriptionTextEnable = true
        // state.deviceType not set

        when:
        driver.setNightlightSwitch("on")

        then:
        testParent.allRequests.isEmpty()
        testLog.infos.any { it.contains("not supported") || it.contains("ignoring") }
    }

    // -------------------------------------------------------------------------
    // WEU active: setNightlightSwitch payload correctness
    // -------------------------------------------------------------------------

    def "setNightlightSwitch('on') sends correct setLightStatus payload when WEU variant"() {
        given: "WEU variant; no prior hue/sat state (defaults to hue 0 / saturation 100 = red, as before v2.11)"
        settings.descriptionTextEnable = true
        state.deviceType = "LUH-O451S-WEU"
        // No prior nightlightHue/nightlightSaturation set -- defaults to red (hue 0, saturation 100)

        when:
        driver.setNightlightSwitch("on")

        then: "setLightStatus request sent"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null

        and: "action is 'on'"
        req.data.action == "on"

        and: "payload has all required fields"
        req.data.containsKey("brightness")
        req.data.containsKey("red")
        req.data.containsKey("green")
        req.data.containsKey("blue")
        req.data.containsKey("colorMode")
        req.data.speed == 0
        req.data.containsKey("colorSliderLocation")
    }

    def "setNightlightSwitch('off') sends setLightStatus with action='off'"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightBrightness = 80

        when:
        driver.setNightlightSwitch("off")

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.action == "off"
    }

    def "setNightlightSwitch('on') emits nightlightSwitch='on' event on success"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setNightlightSwitch("on")

        then:
        lastEventValue("nightlightSwitch") == "on"
    }

    def "setNightlightSwitch sets state.rgbNightlightSetTime on success"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        assert state.rgbNightlightSetTime == null

        when:
        driver.setNightlightSwitch("on")

        then: "rgbNightlightSetTime is stamped (non-null)"
        state.rgbNightlightSetTime != null
    }

    // -------------------------------------------------------------------------
    // WEU active: setColor payload correctness
    // -------------------------------------------------------------------------

    def "setColor sends setLightStatus with correct brightness-adjusted RGB and colorSliderLocation"() {
        given: "pure red hue=0 (0 degrees), sat=100, brightness=80"
        settings.descriptionTextEnable = true
        state.deviceType = "LUH-O451S-WEU"

        when: "setColor with red hue (hue=0 in Hubitat 0-100 scale = 0 degrees)"
        driver.setColor([hue: 0, saturation: 100, level: 80])

        then: "setLightStatus sent"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null

        and: "action is 'on'"
        req.data.action == "on"

        and: "brightness is 80"
        req.data.brightness == 80

        and: "colorMode is 'color'"
        req.data.colorMode == "color"

        and: "speed is 0"
        req.data.speed == 0

        and: "colorSliderLocation is between 0 and 100"
        req.data.colorSliderLocation >= 0 && req.data.colorSliderLocation <= 100

        and: "RGB values are present and in valid range"
        req.data.red   >= 0 && req.data.red   <= 255
        req.data.green >= 0 && req.data.green <= 255
        req.data.blue  >= 0 && req.data.blue  <= 255
    }

    def "setColor emits hue, saturation, nightlightBrightness, nightlightSwitch='on' events"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setColor([hue: 50, saturation: 80, level: 70])

        then:
        lastEventValue("hue")                  == 50
        lastEventValue("saturation")           == 80
        lastEventValue("nightlightBrightness") == 70
        lastEventValue("nightlightSwitch")     == "on"
        lastEventValue("colorMode")            == "RGB"
    }

    def "setColor clamps brightness below 40 to 40 (firmware floor)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setColor([hue: 30, saturation: 100, level: 20])  // 20 is below firmware floor

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness == 40  // clamped to minimum
        req.data.brightness != 20
    }

    def "setColor sets state.rgbNightlightSetTime on success"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setColor([hue: 0, saturation: 100, level: 100])

        then:
        state.rgbNightlightSetTime != null
    }

    // -------------------------------------------------------------------------
    // WEU active: setHue + setSaturation delegate correctly
    // -------------------------------------------------------------------------

    def "setHue sends setLightStatus using current saturation and brightness from state"() {
        given: "prior state has saturation=80 and brightness=90"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightSaturation = 80
        state.nightlightBrightness = 90

        when:
        driver.setHue(25)

        then: "setLightStatus sent"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness == 90   // prior state brightness preserved
        req.data.action == "on"
    }

    def "setSaturation sends setLightStatus using current hue and brightness from state"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue        = 180  // 180 degrees (stored as 0-360 in state)
        state.nightlightBrightness = 75

        when:
        driver.setSaturation(60)

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.brightness == 75   // prior state brightness preserved
        req.data.action == "on"
    }

    // -------------------------------------------------------------------------
    // WEU: stored color follows the device's reported rgbNightLight
    // (pyvesync _set_rgb_nightlight_state parity), default brightness 40,
    // colorMode round-trip, full-precision hue.
    // -------------------------------------------------------------------------

    private Map weuStatusWithRgb(Map rgb) {
        v2StatusEnvelope(buildBaseDeviceData() + [rgbNightLight: rgb])
    }

    def "after a poll reports a new color, setNightlightSwitch('on') sends that color (read path stores state)"() {
        given: "the driver last set red at brightness 80; the app then changed the light to blue at 100"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 0
        state.nightlightSaturation = 100
        state.nightlightBrightness = 80
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 100, red: 0, green: 40, blue: 255,
                                             colorMode: "color", speed: 0, colorSliderLocation: 71]))

        when:
        driver.setNightlightSwitch("on")

        then: "the payload carries the reported blue, not the stale red"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.action == "on"
        req.data.brightness == 100
        [req.data.red, req.data.green, req.data.blue] == [0, 40, 255]
        req.data.colorSliderLocation == 71
    }

    def "a reported dimmed color is stored as its full-brightness hue/saturation plus the reported brightness"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        // Blue anchor (0,40,255) dimmed to 50% by the app -> HSV V=0.5
        def dimmed = driver.applyBrightnessToRgb(0, 40, 255, 50)
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 50, red: dimmed[0], green: dimmed[1],
                                             blue: dimmed[2], colorMode: "color", speed: 0, colorSliderLocation: 71]))

        when:
        driver.setNightlightSwitch("on")

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.brightness == 50
        [req.data.red, req.data.green, req.data.blue] == dimmed
        req.data.colorSliderLocation == 71
    }

    def "a poll inside the 180 s ignore window does not overwrite the stored color, brightness or mode"() {
        given: "driver wrote red at 80 sixty seconds ago; a stale poll reports blue/marquee at 50"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 0
        state.nightlightSaturation = 100
        state.nightlightBrightness = 80
        state.nightlightColorMode = "color"
        state.nightlightAction = "on"
        state.rgbNightlightSetTime = driver.now() - 60_000L

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 50, red: 0, green: 40, blue: 255,
                                             colorMode: "marquee", speed: 0, colorSliderLocation: 71]))

        then: "stored values are untouched"
        state.nightlightHue == 0
        state.nightlightSaturation == 100
        state.nightlightBrightness == 80
        state.nightlightColorMode == "color"
        state.nightlightAction == "on"
    }

    def "a poll after the ignore window stores the reported values"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 0
        state.nightlightSaturation = 100
        state.nightlightBrightness = 80
        state.nightlightColorMode = "color"
        state.rgbNightlightSetTime = driver.now() - 300_000L

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 50, red: 0, green: 40, blue: 255,
                                             colorMode: "marquee", speed: 0, colorSliderLocation: 71]))

        then:
        Math.abs((state.nightlightHue as double) - driver.rgbToHsv(0, 40, 255)[0] * 360.0d) < 1e-9
        Math.abs((state.nightlightSaturation as double) - 100.0d) < 1e-9
        state.nightlightBrightness == 50
        state.nightlightColorMode == "marquee"
        state.nightlightAction == "off"
    }

    def "a reported all-zero RGB keeps the stored color (no hue information)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 240
        state.nightlightSaturation = 100

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 60, red: 0, green: 0, blue: 0,
                                             colorMode: "color", speed: 0, colorSliderLocation: 0]))

        then:
        state.nightlightHue == 240
        state.nightlightSaturation == 100
        state.nightlightBrightness == 60
    }

    def "a reported white light (saturation 0) toggles back as white, not as saturated red"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 100, red: 255, green: 255, blue: 255,
                                             colorMode: "white", speed: 0, colorSliderLocation: 0]))

        when:
        driver.setNightlightSwitch("on")

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        [req.data.red, req.data.green, req.data.blue] == [255, 255, 255]
        req.data.colorMode == "white"
    }

    def "with no history, #desc sends brightness 40 (VeSync app / pyvesync default)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        invoke.call(driver)

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.brightness == 40

        where:
        desc                        | invoke
        "setNightlightSwitch('on')" | { d -> d.setNightlightSwitch("on") }
        "setColor without level"    | { d -> d.setColor([hue: 50, saturation: 100]) }
        "setHue"                    | { d -> d.setHue(50) }
        "setSaturation"             | { d -> d.setSaturation(50) }
    }

    def "setNightlightSwitch('#action') resends the reported colorMode '#mode'"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 100, red: 255, green: 255, blue: 255,
                                             colorMode: mode, speed: 0, colorSliderLocation: 0]))

        when:
        driver.setNightlightSwitch(action)

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req.data.colorMode == mode

        where:
        mode      | action
        "marquee" | "on"
        "flow"    | "off"
        "white"   | "on"
    }

    def "setNightlightSwitch with no reported colorMode sends 'color'"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setNightlightSwitch("on")

        then:
        testParent.allRequests.find { it.method == "setLightStatus" }.data.colorMode == "color"
    }

    def "#desc picks a color, so it sends colorMode 'color' even when the light is in marquee mode, and stores 'color'"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 100, red: 255, green: 255, blue: 255,
                                             colorMode: "marquee", speed: 0, colorSliderLocation: 0]))
        assert state.nightlightColorMode == "marquee"

        when:
        invoke.call(driver)

        then:
        testParent.allRequests.find { it.method == "setLightStatus" }.data.colorMode == "color"
        state.nightlightColorMode == "color"

        where:
        desc            | invoke
        "setColor"      | { d -> d.setColor([hue: 20, saturation: 100, level: 70]) }
        "setHue"        | { d -> d.setHue(20) }
        "setSaturation" | { d -> d.setSaturation(60) }
    }

    def "setSaturation after setColor keeps the hue exactly (no rounding drift)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.setColor([hue: 33, saturation: 100, level: 100])
        testParent.allRequests.clear()

        when:
        driver.setSaturation(50)

        then: "hue event is still 33 and the RGB is hue 33 at saturation 50"
        lastEventValue("hue") == 33
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        [req.data.red, req.data.green, req.data.blue] == driver.hsvToRgb(0.33d, 0.5d, 1.0d)
    }

    def "a reported white light keeps the stored hue, so a later setSaturation(100) brings the old color back"() {
        given: "stored blue (hue 240); the device then reports white"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 240
        state.nightlightSaturation = 100
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 100, red: 255, green: 255, blue: 255,
                                             colorMode: "white", speed: 0, colorSliderLocation: 0]))
        assert state.nightlightSaturation == 0

        when:
        driver.setSaturation(100)

        then: "blue, not red"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        [req.data.red, req.data.green, req.data.blue] == [0, 0, 255]
        lastEventValue("hue") == 67
    }

    def "setHue with a stored saturation of 0 uses full saturation (picking a hue picks a color)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightSaturation = 0
        state.nightlightBrightness = 100

        when:
        driver.setHue(50)

        then:
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        [req.data.red, req.data.green, req.data.blue] == [0, 255, 255]
        lastEventValue("saturation") == 100
    }

    def "a color at partial brightness stays exactly the same over repeated poll -> toggle cycles (no re-quantization drift)"() {
        given: "hue 81, saturation 80, brightness 50 -- re-deriving it from the dimmed RGB drifts"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.setColor([hue: 81, saturation: 80, level: 50])
        def first = testParent.allRequests.find { it.method == "setLightStatus" }.data
        def firstRgb = [first.red, first.green, first.blue]

        when: "each cycle: the device echoes the last write in a poll outside the ignore window, then a toggle"
        def sent = []
        def lastRgb = firstRgb
        10.times {
            state.rgbNightlightSetTime = null
            driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 50, red: lastRgb[0], green: lastRgb[1],
                                                 blue: lastRgb[2], colorMode: "color", speed: 0,
                                                 colorSliderLocation: first.colorSliderLocation]))
            testParent.allRequests.clear()
            driver.setNightlightSwitch("on")
            def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
            lastRgb = [d.red, d.green, d.blue]
            sent << (lastRgb + [d.colorSliderLocation])
        }

        then: "every toggle resends the original payload color"
        sent.every { it == firstRgb + [first.colorSliderLocation] }
        lastEventValue("hue") == 81
        lastEventValue("saturation") == 80
    }

    def "a poll reporting brightness 0 (light off) keeps the remembered brightness"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 240
        state.nightlightSaturation = 100
        state.nightlightBrightness = 70
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 0, red: 0, green: 0, blue: 0,
                                             colorMode: "color", speed: 0, colorSliderLocation: 71]))
        assert state.nightlightBrightness == 70

        when:
        driver.setNightlightSwitch("on")

        then:
        testParent.allRequests.find { it.method == "setLightStatus" }.data.brightness == 70
    }

    def "golden payload: setColor([hue:50, saturation:80, level:70]) sends the same bytes as the pre-refactor code"() {
        // Values computed from the pre-refactor driver's math (HSV -> RGB, V=0.7, slider projection).
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setColor([hue: 50, saturation: 80, level: 70])

        then:
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        d == [action: "on", brightness: 70, red: 36, green: 179, blue: 179,
              colorMode: "color", speed: 0, colorSliderLocation: 55]
    }

    def "a fresh-state all-zero poll emits no hue/saturation event (no invented color)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        int before = testDevice.events.size()

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 0, red: 0, green: 0, blue: 0,
                                             colorMode: "color", speed: 0, colorSliderLocation: 0]))

        then:
        def newEvents = testDevice.events.drop(before)
        !newEvents.any { it.name == "hue" }
        !newEvents.any { it.name == "saturation" }
        state.nightlightHue == null
        state.nightlightSaturation == null
    }

    def "fresh-state setNightlightSwitch('on') sends the pre-v2.11 default color (red: hue 0, saturation 100), now at brightness 40"() {
        // Pre-diff code: hue ?: 0, saturation ?: 100 -> hsvToRgb(0, 1, 1) = (255,0,0); brightness was 100.
        // The color default is unchanged; only the brightness default moved to 40.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setNightlightSwitch("on")

        then:
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        [d.red, d.green, d.blue] == driver.applyBrightnessToRgb(255, 0, 0, 40)
        d.colorSliderLocation == driver.colorSliderLocation(255, 0, 0)
        d.brightness == 40
    }

    def "an off light reporting brightness 0 shows the remembered level on nightlightBrightness, not 0"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightBrightness = 70

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 0, red: 0, green: 0, blue: 0,
                                             colorMode: "color", speed: 0, colorSliderLocation: 0]))

        then:
        lastEventValue("nightlightBrightness") == 70
        lastEventValue("nightlightSwitch") == "off"
    }

    def "an off light reporting brightness 0 with no remembered level shows 40 (the level it comes back at)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 0, red: 0, green: 0, blue: 0,
                                             colorMode: "color", speed: 0, colorSliderLocation: 0]))

        then:
        lastEventValue("nightlightBrightness") == 40
    }

    def "a poll echoing the last write with one channel off by 1 keeps the stored hue/saturation (firmware rounding tolerance)"() {
        given: "hue 81, saturation 80, brightness 50 written"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.setColor([hue: 81, saturation: 80, level: 50])
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        def storedHue = state.nightlightHue
        def storedSat = state.nightlightSaturation
        state.rgbNightlightSetTime = null

        when: "the poll reports the payload with red one higher"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 50, red: d.red + 1, green: d.green,
                                             blue: d.blue, colorMode: "color", speed: 0,
                                             colorSliderLocation: d.colorSliderLocation]))

        then:
        state.nightlightHue == storedHue
        state.nightlightSaturation == storedSat
        lastEventValue("hue") == 81
        lastEventValue("saturation") == 80
    }

    def "setColor with a non-numeric level sends brightness 40"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setColor([hue: 50, saturation: 80, level: "abc"])

        then:
        testParent.allRequests.find { it.method == "setLightStatus" }.data.brightness == 40
    }

    def "the polled hue attribute is rounded like the write path, so setSaturation keeps it"() {
        given: "(255,0,128) has hue 91.63 on the 0-100 scale"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 100, red: 255, green: 0, blue: 128,
                                             colorMode: "color", speed: 0, colorSliderLocation: 100]))
        assert lastEventValue("hue") == 92

        when:
        driver.setSaturation(50)

        then:
        lastEventValue("hue") == 92
    }

    def "setSaturation after a reported color keeps the reported hue exactly"() {
        given: "the device reports the Blue anchor (0,40,255) at full saturation"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 100, red: 0, green: 40, blue: 255,
                                             colorMode: "color", speed: 0, colorSliderLocation: 71]))

        when:
        driver.setSaturation(100)

        then: "same saturation -> the exact reported RGB comes back"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        [req.data.red, req.data.green, req.data.blue] == [0, 40, 255]
    }

    // -------------------------------------------------------------------------
    // HSV math: pure-function tests on rgbToHsv / hsvToRgb round-trip
    // These call the static helpers directly via driver.rgbToHsv / driver.hsvToRgb.
    // -------------------------------------------------------------------------

    def "rgbToHsv(255,0,0) returns (h~=0, s=1.0, v=1.0) -- red"() {
        when:
        def (h, s, v) = driver.rgbToHsv(255, 0, 0)

        then:
        (h as Double) < 0.01 || (h as Double) > 0.99   // hue wraps near 0/1 for red
        Math.abs((s as Double) - 1.0) < 0.01
        Math.abs((v as Double) - 1.0) < 0.01
    }

    def "rgbToHsv(0,255,0) returns (h~=0.333, s=1.0, v=1.0) -- green"() {
        when:
        def (h, s, v) = driver.rgbToHsv(0, 255, 0)

        then:
        Math.abs((h as Double) - (1.0/3.0)) < 0.01
        Math.abs((s as Double) - 1.0) < 0.01
        Math.abs((v as Double) - 1.0) < 0.01
    }

    def "rgbToHsv(0,0,255) returns (h~=0.666, s=1.0, v=1.0) -- blue"() {
        when:
        def (h, s, v) = driver.rgbToHsv(0, 0, 255)

        then:
        Math.abs((h as Double) - (2.0/3.0)) < 0.01
        Math.abs((s as Double) - 1.0) < 0.01
        Math.abs((v as Double) - 1.0) < 0.01
    }

    def "rgbToHsv(128,128,128) returns (h~=any, s=0.0, v~=0.5) -- gray (achromatic)"() {
        when:
        def (h, s, v) = driver.rgbToHsv(128, 128, 128)

        then:
        Math.abs((s as Double)) < 0.01   // saturation == 0
        Math.abs((v as Double) - (128/255.0)) < 0.01
    }

    def "hsvToRgb(0.0, 1.0, 1.0) returns (255, 0, 0) -- red"() {
        when:
        def (r, g, b) = driver.hsvToRgb(0.0, 1.0, 1.0)

        then:
        (r as Integer) == 255
        (g as Integer) == 0
        (b as Integer) == 0
    }

    def "hsvToRgb(1/3.0, 1.0, 1.0) returns (0, 255, 0) -- green"() {
        when:
        def (r, g, b) = driver.hsvToRgb(1/3.0, 1.0, 1.0)

        then:
        (r as Integer) == 0
        (g as Integer) == 255
        (b as Integer) == 0
    }

    def "hsvToRgb round-trip: convert RGB -> HSV -> RGB stays within 1 unit for mid-range purple"() {
        given: "purple (128, 0, 192)"
        int rIn = 128; int gIn = 0; int bIn = 192

        when: "round-trip via rgbToHsv then hsvToRgb"
        def (h, s, v) = driver.rgbToHsv(rIn, gIn, bIn)
        def (rOut, gOut, bOut) = driver.hsvToRgb(h as Double, s as Double, v as Double)

        then: "round-trip accurate to within 1 unit per channel (integer rounding)"
        Math.abs((rOut as Integer) - rIn) <= 1
        Math.abs((gOut as Integer) - gIn) <= 1
        Math.abs((bOut as Integer) - bIn) <= 1
    }

    def "hsvToRgb(any, 0.0, 0.5) returns gray (achromatic -- s=0 -> r==g==b)"() {
        when:
        def (r, g, b) = driver.hsvToRgb(0.25, 0.0, 0.5)

        then:
        (r as Integer) == (g as Integer)
        (g as Integer) == (b as Integer)
    }

    def "applyBrightnessToRgb(255,0,0, 50) returns red at 50% brightness -- v=0.5"() {
        when:
        def (r, g, b) = driver.applyBrightnessToRgb(255, 0, 0, 50)

        then: "hue preserved (red -- r high, g and b low), brightness halved"
        (r as Integer) > 100        // r still dominant
        (g as Integer) < 10
        (b as Integer) < 10
        // Not full brightness -- r should be ~127
        (r as Integer) < 200
    }

    def "applyBrightnessToRgb clamps brightness below 40 to 40"() {
        when: "pass brightness=20 (below firmware floor)"
        def (r, g, b) = driver.applyBrightnessToRgb(255, 0, 0, 20)

        and: "pass brightness=40 (at floor)"
        def (r2, g2, b2) = driver.applyBrightnessToRgb(255, 0, 0, 40)

        then: "both produce same result (clamped to 40)"
        (r as Integer) == (r2 as Integer)
        (g as Integer) == (g2 as Integer)
        (b as Integer) == (b2 as Integer)
    }

    @Unroll
    def "applyBrightnessToRgb(0,0,0,#b) returns black -- guard-first short-circuit before the [40,100] floor"() {
        // Regression guard for the pyvesync PR #502 max()==0 short-circuit. It must fire BEFORE the
        // [40,100] brightness clamp: without the guard, (0,0,0) with an s==0 (achromatic) HSV
        // would return round((b_floored/100)*255) gray on every channel (e.g. ~[102,102,102]
        // at the 40 floor), never black.
        expect: "the max==0 guard returns pure black, NOT the gray the brightness-floor substitution would yield"
        driver.applyBrightnessToRgb(0, 0, 0, b) == [0, 0, 0]

        where:
        b << [40, 70, 100]
    }

    // -------------------------------------------------------------------------
    // colorSliderLocation: nearest-point-on-polyline (segment projection) assertions.
    // Mirrors pyvesync RGBNightlightColor.rgb_to_color_slider_location (PR #502, merged).
    // Exact anchors map to round(i*100/7); off-anchor colors INTERPOLATE between anchors
    // rather than snapping to the nearest anchor.
    // -------------------------------------------------------------------------

    @Unroll
    def "colorSliderLocation returns #expected for exact #anchor anchor (#r,#g,#b)"() {
        when:
        int loc = driver.colorSliderLocation(r, g, b)

        then:
        loc == expected

        where:
        anchor         | r   | g   | b   || expected
        "Red"          | 252 | 50  | 0   || 0
        "Orange"       | 255 | 171 | 2   || 14
        "Yellow-Green" | 181 | 255 | 0   || 29
        "Green"        | 2   | 255 | 120 || 43
        "Cyan"         | 3   | 200 | 254 || 57
        "Blue"         | 0   | 40  | 255 || 71
        "Purple"       | 220 | 0   | 255 || 86
        "Pink"         | 254 | 0   | 60  || 100
    }

    def "colorSliderLocation for off-anchor pure blue (0,0,255) projects onto the Blue->Purple segment just past the Blue anchor"() {
        // (0,0,255) -- pure blue. The nearest point on the gradient POLYLINE is a hair past
        // the Blue anchor (0,40,255, position 71.43) along the Blue->Purple segment (fraction
        // ~0.032), which drops the green error just below the plain-Blue-anchor distance.
        // Projected position = 5*(100/7) + 0.032*(100/7) ~= 71.89 -> rounds to 72.
        // (A nearest-ANCHOR implementation would return the Blue anchor's 71; segment
        // projection interpolates to 72.)
        when:
        int loc = driver.colorSliderLocation(0, 0, 255)

        then:
        loc == 72
    }

    def "colorSliderLocation for off-anchor pure red (255,0,0) returns location nearest to Red anchor"() {
        // (255,0,0) -- pure red. Nearest anchor is Red (252,50,0) at location=0.
        // Distance: sqrt(3^2 + 50^2) = sqrt(2509) ~= 50
        // vs Pink (254,0,60): sqrt(1^2 + 60^2) = sqrt(3601) ~= 60 -- Red is closer
        when:
        int loc = driver.colorSliderLocation(255, 0, 0)

        then:
        loc == 0
    }

    def "colorSliderLocation result is always in [0, 100]"() {
        // Arbitrary off-anchor color -- just verify bounds.
        when:
        int loc = driver.colorSliderLocation(100, 100, 100)  // gray -- undefined gradient behavior

        then:
        loc >= 0 && loc <= 100
    }

    def "colorSliderLocation INTERPOLATES between two anchors (segment projection, NOT nearest-anchor snap)"() {
        // Regression guard for the pyvesync PR #502 segment-projection reconciliation.
        // The exact midpoint of the Orange(255,171,2)->Yellow-Green(181,255,0) segment is
        // (218, 213, 1). It lies ON that segment (distance 0), at fraction 0.5, so the
        // projected position is 1.5*(100/7) = 21.4286 -> rounds to 21 -- strictly between the
        // Orange anchor (14) and the Yellow-Green anchor (29).
        //
        // A nearest-ANCHOR implementation would snap to an anchor endpoint: (218,213,1) is
        // EQUIDISTANT from Orange and Yellow-Green (squared dist 3134 to each), and the old
        // strict-less-than tie-break kept the first-encountered anchor -> 14. So this test
        // goes RED (returns 14) if anyone reverts colorSliderLocation to nearest-anchor.
        when:
        int loc = driver.colorSliderLocation(218, 213, 1)

        then: "interpolated to 21, strictly between the two flanking anchor positions"
        loc == 21
        loc > 14
        loc < 29
    }

    // -------------------------------------------------------------------------
    // 180-second stale-data gate: applyStatus suppresses RGB within 180s of write
    // -------------------------------------------------------------------------

    def "applyStatus suppresses RGB attribute updates within 180s of last write (stale-data gate)"() {
        given: "WEU variant with rgbNightlightSetTime set 60s ago (within 180s window)"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.rgbNightlightSetTime = driver.now() - 60_000L  // 60 seconds ago

        // Status contains rgbNightLight data that should be suppressed
        def deviceData = buildBaseDeviceData() + [
            rgbNightLight: [action: "on", brightness: 80, red: 255, green: 0, blue: 0,
                            colorMode: "color", speed: 0, colorSliderLocation: 0]
        ]
        def status = v2StatusEnvelope(deviceData)

        // Capture events before applyStatus -- note any hue/sat/nightlightSwitch currently set
        int eventsBefore = testDevice.events.size()

        when:
        driver.applyStatus(status)

        then: "no RGB-specific events emitted (suppressed by stale gate)"
        def newEvents = testDevice.events.drop(eventsBefore)
        !newEvents.any { it.name == "hue" }
        !newEvents.any { it.name == "saturation" }
        !newEvents.any { it.name == "nightlightSwitch" }
        !newEvents.any { it.name == "nightlightBrightness" }
    }

    def "applyStatus emits RGB attributes after 180s stale window expires"() {
        given: "WEU variant with rgbNightlightSetTime set 300s ago (past 180s window)"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.rgbNightlightSetTime = driver.now() - 300_000L  // 300 seconds ago

        def deviceData = buildBaseDeviceData() + [
            rgbNightLight: [action: "on", brightness: 80, red: 2, green: 255, blue: 120,
                            colorMode: "color", speed: 0, colorSliderLocation: 43]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "RGB events ARE emitted (outside stale window)"
        lastEventValue("nightlightSwitch") == "on"
        lastEventValue("nightlightBrightness") == 80
        // hue/sat derived from (2,255,120) -- Green anchor area
        lastEventValue("hue") != null
        lastEventValue("saturation") != null
    }

    def "applyStatus emits RGB attributes when rgbNightlightSetTime is null (no prior write)"() {
        given: "WEU variant with no prior write (rgbNightlightSetTime not set)"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        // state.rgbNightlightSetTime is null

        def deviceData = buildBaseDeviceData() + [
            rgbNightLight: [action: "off", brightness: 100, red: 0, green: 40, blue: 255,
                            colorMode: "color", speed: 0, colorSliderLocation: 71]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("nightlightSwitch") == "off"
        lastEventValue("nightlightBrightness") == 100
    }

    def "applyStatus does NOT emit RGB events for non-WEU variant even if rgbNightLight field is present"() {
        given: "US variant with stray rgbNightLight field (should be ignored)"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WUS"   // non-WEU

        def deviceData = buildBaseDeviceData() + [
            rgbNightLight: [action: "on", brightness: 80, red: 255, green: 0, blue: 0,
                            colorMode: "color", speed: 0, colorSliderLocation: 0]
        ]
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "no RGB events"
        !testDevice.events.any { it.name == "nightlightSwitch" }
        !testDevice.events.any { it.name == "nightlightBrightness" }
        !testDevice.events.any { it.name == "hue" }
        !testDevice.events.any { it.name == "saturation" }
    }

    def "applyStatus handles null rgbNightLight gracefully on WEU variant (null-guard)"() {
        given: "WEU variant with no rgbNightLight key in response"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        def status = v2StatusEnvelope(buildBaseDeviceData())  // no rgbNightLight key

        when:
        driver.applyStatus(status)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no RGB events emitted"
        !testDevice.events.any { it.name == "nightlightSwitch" }
    }

    def "updated() clears state.rgbNightlightSetTime so first applyStatus after update reads fresh RGB state"() {
        given:
        settings.descriptionTextEnable = false
        state.rgbNightlightSetTime = driver.now() - 1000L  // was set recently

        when:
        driver.updated()

        then: "state.clear() in updated() removes rgbNightlightSetTime"
        state.rgbNightlightSetTime == null
    }

    // =========================================================================
    // Fix 2 / Task 11: state.deviceType self-seed from getDataValue (WEU RGB gate)
    //
    // state.deviceType gates the RGB nightlight command path. Before this fix,
    // it was never written by the parent, so the gate was always false (silent
    // no-op for ALL users). Fix: parent now writes updateDataValue("deviceType",
    // device.deviceType) on addChildDevice; child self-seeds state.deviceType
    // from getDataValue("deviceType") on first applyStatus() for existing installs.
    //
    // Tests:
    //   DT1 — self-seed: absent state + getDataValue returns code -> state set
    //   DT2 — self-seed guard: existing state.deviceType not overwritten
    //   DT3 — WEU gate functional: setColor fires API when deviceType is WEU
    // =========================================================================

    def "state.deviceType self-seeded from getDataValue when absent (DT1)"() {
        // DT1: first applyStatus after upgrade on an existing-deployed install.
        // Parent already created the child and stored getDataValue("deviceType").
        // state.deviceType is absent (state.clear() on install cleared it).
        given: "deviceType data value is the WEU code; state.deviceType not yet set"
        assert !state.containsKey("deviceType")
        testDevice.updateDataValue("deviceType", "LUH-O451S-WEU")
        settings.descriptionTextEnable = false

        def status = v2StatusEnvelope(buildBaseDeviceData())

        when:
        driver.applyStatus(status)

        then: "state.deviceType was seeded from getDataValue"
        state.deviceType == "LUH-O451S-WEU"
    }

    def "state.deviceType self-seed guard preserves existing value (DT2)"() {
        // DT2: if state.deviceType is already set (e.g. from a prior applyStatus),
        // the self-seed must not overwrite it -- regardless of what getDataValue returns.
        given: "state.deviceType already set; getDataValue returns a different value"
        state.deviceType = "LUH-O451S-WUS"
        testDevice.updateDataValue("deviceType", "LUH-O451S-WEU")  // different value
        settings.descriptionTextEnable = false

        def status = v2StatusEnvelope(buildBaseDeviceData())

        when:
        driver.applyStatus(status)

        then: "state.deviceType unchanged -- guard protected it"
        state.deviceType == "LUH-O451S-WUS"
    }

    def "WEU gate is functional: setColor fires API when deviceType is WEU (DT3)"() {
        // DT3: end-to-end gate check. If state.deviceType == "LUH-O451S-WEU",
        // setColor(r:255, g:0, b:0) must actually call sendBypassRequest (i.e., the
        // isRgbSupported() guard returns true and the command proceeds).
        // We verify an HTTP call was captured (not silently no-oped).
        given:
        state.deviceType = "LUH-O451S-WEU"
        settings.descriptionTextEnable = false

        when:
        driver.setColor([hue: 0, saturation: 100, level: 100])

        then: "at least one parent.sendBypassRequest call was made (RGB not no-oped)"
        noExceptionThrown()
        // TestParent.allRequests captures every sendBypassRequest call.
        // If the WEU gate returned false (pre-fix: always), no call would be recorded.
        testParent.allRequests.size() >= 1
    }

    // =========================================================================
    // Helper: shared base device data for RGB tests (avoids repeating the full
    // fixture structure in every RGB scenario)
    // =========================================================================
    private Map buildBaseDeviceData(){
        return [
            enabled: true,
            humidity: 45,
            mist_virtual_level: 3,
            mist_level: 3,
            mode: "auto",
            water_lacks: false,
            humidity_high: false,
            automatic_stop_reach_target: false,
            warm_enabled: false,
            warm_level: 0,
            display: true,
            configuration: [auto_target_humidity: 55, display: true, automatic_stop: false]
        ]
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

    // ---- BP24-B: auto-on-from-off regression guards ----

    @Unroll
    def "#desc from off-state triggers on() via ensureSwitchOn() (BP24-B)"() {
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            enabled: false, humidity: 45, mist_virtual_level: 0, mist_level: 0,
            mode: "manual", water_lacks: false, humidity_high: false,
            warm_enabled: false, warm_level: 0, display: false,
            automatic_stop_reach_target: false,
            configuration: [auto_target_humidity: 55, display: false, automatic_stop: false]
        ]
        driver.applyStatus(v2StatusEnvelope(offData))
        testParent.allRequests.clear()

        when: "#desc called while device is off"
        invoke.call(driver)

        then: "setSwitch(enabled:true) was sent -- Classic-family payload (auto-on via ensureSwitchOn)"
        def onReq = testParent.allRequests.find { it.method == "setSwitch" && it.data.enabled == true }
        onReq != null

        where:
        desc               | invoke
        "setMistLevel"     | { d -> d.setMistLevel(3) }
        "setWarmMistLevel" | { d -> d.setWarmMistLevel(2) }
        "setMode('auto')"  | { d -> d.setMode("auto") }
    }

    def "setMode invalid value on off-state device does NOT auto-on (validate-before-ensureSwitchOn)"() {
        // setMode("turbo") is invalid → rejected BEFORE ensureSwitchOn() fires.
        // NON-VACUITY: inverting the validate/auto-on order would send setSwitch(enabled:true)
        // before the invalid-mode rejection, making the first assertion go RED.
        given: "device is off, turningOn flag not set"
        settings.descriptionTextEnable = false
        state.remove("turningOn")
        def offData = [
            enabled: false, humidity: 45, mist_virtual_level: 0, mist_level: 0,
            mode: "manual", water_lacks: false, humidity_high: false,
            warm_enabled: false, warm_level: 0, display: false,
            automatic_stop_reach_target: false,
            configuration: [auto_target_humidity: 55, display: false, automatic_stop: false]
        ]
        driver.applyStatus(v2StatusEnvelope(offData))
        testParent.allRequests.clear()

        when: "setMode called with an invalid value while device is off"
        driver.setMode("turbo")

        then: "NO setSwitch request was sent — device must not auto-on for an invalid mode"
        testParent.allRequests.every { it.method != "setSwitch" }

        and: "no mode command was sent and an error was logged"
        testParent.allRequests.every { it.method != "setHumidityMode" }
        testLog.errors.any { it.contains("Invalid mode") || it.contains("turbo") }
    }

    // ---- BP25: setNightlightSwitch (RGB-variant gate-guarded, WEU variant only) ----

    def "BP25: setNightlightSwitch('ON') resolves to action='on', not 'off' (BP25 regression guard)"() {
        // Pre-fix: (value == "on") where value="ON" evaluates false → action="off" (wrong).
        // Post-fix: toLowerCase() normalizes "ON"→"on" → action="on".
        // setNightlightSwitch is gated behind isRgbVariant() — set state.deviceType to WEU variant.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightBrightness = 80

        when:
        driver.setNightlightSwitch("ON")

        then: "setLightStatus sent with action='on' (not 'off')"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.action == "on"

        and: "emitted nightlightSwitch event is 'on'"
        lastEventValue("nightlightSwitch") == "on"
    }

    def "BP25: setNightlightSwitch('OFF') resolves to action='off' (BP25 regression guard)"() {
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setNightlightSwitch("OFF")

        then: "setLightStatus sent with action='off'"
        def req = testParent.allRequests.find { it.method == "setLightStatus" }
        req != null
        req.data.action == "off"
    }

    def "BP26: setMistLevel('') does not throw on empty-string input from Rule Machine (OasisMist 450S)"() {
        given:
        settings.descriptionTextEnable = false
        when: "setMistLevel called with empty string (Rule Machine blank slot)"
        driver.setMistLevel("")
        then: "no exception thrown"
        noExceptionThrown()
        and: "no error logged"
        testLog.errors.isEmpty()
    }

    def "BP26: setMistLevel('abc') does not throw on non-numeric input from Rule Machine (OasisMist 450S)"() {
        given:
        settings.descriptionTextEnable = false
        when: "setMistLevel called with non-numeric string"
        driver.setMistLevel("abc")
        then: "no exception thrown"
        noExceptionThrown()
        and: "no error logged"
        testLog.errors.isEmpty()
    }

    // -----------------------------------------------------------------------
    // BP26: safe numeric coercion — setHumidity with non-numeric inputs
    // -----------------------------------------------------------------------

    def "BP26: setHumidity('#badInput') does not throw and does not make a setTargetHumidity API call (OasisMist 450S)"() {
        // safeIntArg() maps non-numeric inputs to 0; 0 triggers the p<=0 guard → logWarn + return.
        // OasisMist 450S clamps to 40-80 range (higher floor than other humidifiers).
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity(badInput)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no setTargetHumidity API call — 0 coercion rejected by minimum-humidity guard"
        testParent.allRequests.findAll { it.method == "setTargetHumidity" }.isEmpty()

        where:
        badInput << ["abc", "", true]
    }

    def "BP26: setHumidity('5.7') does not throw and makes a setTargetHumidity API call with clamped value (40) (OasisMist 450S)"() {
        // safeIntArg("5.7") → 5. 5 > 0 so the rejection guard is skipped;
        // Math.max(40, Math.min(80, 5)) = 40 (clamped to OasisMist 450S minimum of 40).
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setHumidity("5.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setTargetHumidity API call was made with target_humidity=40 (5 clamped to OasisMist 450S minimum)"
        def req = testParent.allRequests.find { it.method == "setTargetHumidity" }
        req != null
        req.data.target_humidity == 40
    }

    // -------------------------------------------------------------------------
    // BP26/BP28: setWarmMistLevel uses parseLevelOrNull (not safeIntArg) — non-null
    // non-numeric inputs must not throw AND must not coerce to 0 (which would silently
    // turn warm mist off). Decimal strings still truncate to a valid Integer.
    // -------------------------------------------------------------------------

    def "BP26: setWarmMistLevel('abc') does not throw on non-numeric input from Rule Machine (OasisMist 450S)"() {
        // parseLevelOrNull("abc") returns null; the null-guard logs a WARN and returns — no API call.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.setWarmMistLevel("abc")

        then: "no exception thrown"
        noExceptionThrown()
    }

    def "BP26: setWarmMistLevel('1.7') does not throw and makes a setVirtualLevel warm API call (OasisMist 450S)"() {
        // parseLevelOrNull("1.7") → 1 (BigDecimal truncation); 1 is within 0-3; switch is on.
        given:
        settings.descriptionTextEnable = false
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setWarmMistLevel("1.7")

        then: "no exception thrown"
        noExceptionThrown()

        and: "a setVirtualLevel warm API call was made"
        testParent.allRequests.any { it.method == "setVirtualLevel" && it.data.type == "warm" }
    }

    // BP28: setWarmMistLevel non-numeric must be IGNORED, not coerced to 0 (warm-off).
    @Unroll
    def "BP28: setWarmMistLevel('#input') non-numeric is ignored, warm mist unchanged (OasisMist 450S)"() {
        given: "device is ON; a non-numeric value (RM blank slot / dashboard typo) arrives"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(input)

        then: "no warm write is sent — garbage must NOT silently turn warm mist off"
        testParent.allRequests.findAll { it.method == "setVirtualLevel" && it.data.type == "warm" }.isEmpty()
        and: "a warning is logged pointing at the bad value"
        testLog.warns.any { it.contains("setWarmMistLevel") }
        and: "garbage input is a WARN, NOT an ERROR/recordError (bad input != driver fault)"
        testLog.errors.isEmpty()
        noExceptionThrown()

        where:
        input << ["abc", "", "hgih", "true"]
    }

    def "BP28: setWarmMistLevel(0) explicit zero still turns warm mist off (contract preserved) (OasisMist 450S)"() {
        given: "device is ON so the lvl==0 no-op-when-off branch does not apply"
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false

        when:
        driver.setWarmMistLevel(0)

        then: "explicit 0 still routes to the warm-off write (level=0, type=warm)"
        def req = testParent.allRequests.find { it.method == "setVirtualLevel" && it.data.type == "warm" }
        req != null
        req.data.level == 0
        state.warmMistEnabled == "off"
    }

    def "BP26: setHue('abc') does not throw on non-numeric input from Rule Machine (OasisMist 450S WEU)"() {
        // safeIntArg("abc", 0, 0, 100) returns 0; setColor is called with hue=0.
        // Requires RGB variant gate to pass (state.deviceType = WEU).
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setHue("abc")

        then: "no exception thrown"
        noExceptionThrown()
    }

    def "BP26: setSaturation('abc') does not throw on non-numeric input from Rule Machine (OasisMist 450S WEU)"() {
        // safeIntArg("abc", 100, 0, 100) returns 100; setColor is called with sat=100.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when:
        driver.setSaturation("abc")

        then: "no exception thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern P1: requireNotNull guards on setWarmMistLevel / setHue / setSaturation
    // Non-vacuity: removing the requireNotNull guard from each method causes its
    // spec to fail because safeIntArg(null, ...) returns the fallback silently
    // with no WARN — the testLog.warns assertion below raises AssertionError.
    // Restoring the guard emits the WARN and all three assertions pass.
    // -------------------------------------------------------------------------

    @Unroll
    def "P1: #method(null) does not throw and logs a warn (OasisMist 450S)"() {
        given:
        settings.descriptionTextEnable = false

        when: "#method called with null (Rule Machine blank slot)"
        invoke.call(driver)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no API call was made"
        testParent.allRequests.isEmpty()

        and: "a warning was logged naming the method"
        testLog.warns.any { it.contains(method) }

        where:
        method             | invoke
        "setWarmMistLevel" | { d -> d.setWarmMistLevel(null) }
        "setHue"           | { d -> d.setHue(null) }
        "setSaturation"    | { d -> d.setSaturation(null) }
    }

    // -------------------------------------------------------------------------
    // B2 regression guards: setColor(Map) safe Map-field coercion
    // -------------------------------------------------------------------------
    // These specs guard against BP26 Map-field coercion regressions inside
    // setColor(Map colorMap).  Pre-fix: bare `colorMap?.hue as Integer` threw
    // NumberFormatException on decimal strings, blank strings, or non-numeric Map
    // values — the sandbox swallowed the exception leaving a silent no-op.
    // Post-fix: safeIntArg() + null-Map guard handle all bad-input shapes.
    //
    // Both-ways proof: orchestrator-owned.

    def "BP26: setColor(null) does not throw and logs a WARN (null Map guard)"() {
        // Null colorMap is the Rule Machine 'Set Color' blank-slot shape.
        // Pre-fix: no null check — null.?hue evaluated, causing NPE swallowed silently.
        // Post-fix: null-Map guard at method entry logs WARN and returns immediately.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when: "setColor called with null (Rule Machine blank parameter slot)"
        driver.setColor(null)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no API call was made — null guard short-circuited before hubBypass"
        testParent.allRequests.findAll { it.method == "setLightStatus" }.isEmpty()

        and: "a WARN was logged naming the problem"
        testLog.warns.any { it.contains("setColor") || it.contains("null") || it.contains("colorMap") }
    }

    def "BP26: setColor([hue:'55.5']) does not throw — decimal-string hue handled by safeIntArg"() {
        // Dashboard color-picker tiles or hub-variable bindings can produce decimal strings.
        // Pre-fix: `colorMap?.hue as Integer` on "55.5" threw NumberFormatException (silent).
        // Post-fix: safeIntArg("55.5", 0) → 55 (truncation); no exception.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when: "setColor called with decimal-string hue"
        driver.setColor([hue: "55.5", saturation: 80, level: 70])

        then: "no exception thrown"
        noExceptionThrown()

        and: "setLightStatus API call was made (decimal hue truncated to 55)"
        testParent.allRequests.findAll { it.method == "setLightStatus" }.size() >= 1

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP26: setColor([hue:'']) does not throw — blank-string hue handled by safeIntArg"() {
        // Rule Machine 'Set Color' with a hub-variable bound to blank string.
        // Pre-fix: `"" as Integer` threw NumberFormatException (silent no-op).
        // Post-fix: safeIntArg("", 0) → 0 (fallback); method proceeds with hue=0.
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when: "setColor called with blank-string hue"
        driver.setColor([hue: "", saturation: 100, level: 80])

        then: "no exception thrown"
        noExceptionThrown()

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    def "BP26: setColor([hue:'abc']) does not throw — non-numeric hue handled by safeIntArg"() {
        // safeIntArg("abc", 0) → 0 (non-numeric input falls back to 0, no exception).
        given:
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"

        when: "setColor called with non-numeric hue string"
        driver.setColor([hue: "abc", saturation: 100, level: 80])

        then: "no exception thrown"
        noExceptionThrown()

        and: "no error was logged"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // BP28 regression guard: non-numeric mist value must NOT turn device off.
    // Non-vacuity: (a) FAILS on pre-fix code (safeIntArg("garbage",0)->0->off());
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

    // A refusal carried only in the top-level code (result null, or an inner code 0) is a failed
    // write, and it says nothing about the firmware variant: no alternate-value retry, no mode,
    // no cached variant. Only a device-level (inner) rejection of the mode value retries.
    @Unroll
    def "setMode('auto') refused for a reason other than the mode value (#label) fails with no retry, no mode and no cached variant"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        settings.descriptionTextEnable = false
        testParent.requestResponses = [[status: 200, data: body]]

        when:
        def ok = driver.sendModeRequest("auto", "auto", false)

        then:
        ok == false
        testParent.allRequests.findAll { it.method == "setHumidityMode" }*.data*.mode == ["auto"]
        !eventEmitted("mode", "auto")
        state.firmwareVariant == null
        testLog.errors.any { it.contains("Mode write failed: auto") }

        where:
        label                 | body
        "result null"         | [code: -11000000, msg: "refused", result: null]
        "inner code 0"        | [code: -11000000, msg: "refused", result: [code: 0]]
        "device off"          | [code: 0, msg: "request success", result: [code: 11005000]]
    }

    def "setMode('auto') with an inner rejection of 'auto' still retries 'humidity' and caches alt"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.requestResponses = [TestParent.innerErrorResponse()]

        when:
        driver.setMode("auto")

        then:
        testParent.allRequests.findAll { it.method == "setHumidityMode" }*.data*.mode == ["auto", "humidity"]
        state.firmwareVariant == "alt"
        eventEmitted("mode", "auto")
    }

    def "probeNightLight: a request refused at the top level is INCONCLUSIVE, not SUCCESS"() {
        given:
        testParent.requestResponses = [[status: 200, data: [code: -11000000, msg: "refused", result: [code: 0]]]]

        when:
        driver.probeNightLight()

        then:
        testLog.infos.any { it.contains("Nightlight probe INCONCLUSIVE") }
        !testLog.infos.any { it.contains("Nightlight probe SUCCESS") }
    }

    def "probeNightLight: an HTTP #status reply carrying result code 0 is INCONCLUSIVE, not SUCCESS"() {
        given:
        testParent.requestResponses = [[status: status, data: [code: 0, result: [code: 0]]]]

        when:
        driver.probeNightLight()

        then:
        testLog.infos.any { it.contains("Nightlight probe INCONCLUSIVE") }
        !testLog.infos.any { it.contains("Nightlight probe SUCCESS") }

        where:
        status << [500, 503]
    }

    // -------------------------------------------------------------------------
    // RGB nightlight (WEU): stored color survives Save Preferences; an off-light poll keeps the
    // stored color; the animation speed and slider position are resent on a switch-only write.
    // -------------------------------------------------------------------------

    def "Save Preferences keeps the stored nightlight color, level, mode, speed and slider"() {
        given:
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 291.6
        state.nightlightSaturation = 80
        state.nightlightBrightness = 70
        state.nightlightColorMode = "flow"
        state.nightlightSpeed = 3
        state.nightlightSliderLocation = 40
        state.firmwareVariant = "alt"
        state.rgbNightlightSetTime = driver.now()

        when:
        driver.updated()

        then: "the nightlight keys are kept"
        state.nightlightHue == 291.6
        state.nightlightSaturation == 80
        state.nightlightBrightness == 70
        state.nightlightColorMode == "flow"
        state.nightlightSpeed == 3
        state.nightlightSliderLocation == 40

        and: "everything else is cleared, as before"
        state.firmwareVariant == null
        state.rgbNightlightSetTime == null
    }

    def "a toggle after Save Preferences resends the stored color, not the default"() {
        given:
        state.deviceType = "LUH-O451S-WEU"
        state.nightlightHue = 240
        state.nightlightSaturation = 100
        state.nightlightBrightness = 70
        state.nightlightColorMode = "color"
        driver.updated()
        state.deviceType = "LUH-O451S-WEU"   // re-seeded by the first poll after Save Preferences
        testParent.allRequests.clear()

        when:
        driver.setNightlightSwitch("on")

        then: "blue at 70, not the 40% red default"
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        d.brightness == 70
        [d.red, d.green, d.blue] == driver.applyBrightnessToRgb(0, 0, 255, 70)
    }

    def "a poll of the off light (brightness 0, the color's RGB) keeps the stored full-precision color"() {
        given: "setColor sent hue 81 / sat 80 at brightness 50; the 180 s window has passed"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.setColor([hue: 81, saturation: 80, level: 50])
        def sent = testParent.allRequests.find { it.method == "setLightStatus" }.data
        def hueBefore = state.nightlightHue
        def satBefore = state.nightlightSaturation
        state.rgbNightlightSetTime = driver.now() - 300_000L

        when: "the light is switched off: brightness 0 with the RGB it last showed"
        driver.applyStatus(weuStatusWithRgb([action: "off", brightness: 0, red: sent.red, green: sent.green,
                                             blue: sent.blue, colorMode: "color", speed: 0,
                                             colorSliderLocation: sent.colorSliderLocation]))

        then: "hue and saturation are not re-derived from the rounded RGB"
        state.nightlightHue == hueBefore
        state.nightlightSaturation == satBefore
        state.nightlightBrightness == 50
    }

    def "a switch-only write resends the reported animation speed and slider position"() {
        given: "the app set a flow animation at speed 3, slider 40"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 60, red: 255, green: 0, blue: 0,
                                             colorMode: "flow", speed: 3, colorSliderLocation: 40]))
        testParent.allRequests.clear()

        when:
        driver.setNightlightSwitch("off")

        then:
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        d.action == "off"
        d.colorMode == "flow"
        d.speed == 3
        d.colorSliderLocation == 40
    }

    def "an explicit color pick sends the slider computed from the picked color, speed 0, and stores them"() {
        given: "a reported flow animation at speed 3, slider 40"
        settings.descriptionTextEnable = false
        state.deviceType = "LUH-O451S-WEU"
        driver.applyStatus(weuStatusWithRgb([action: "on", brightness: 60, red: 255, green: 0, blue: 0,
                                             colorMode: "flow", speed: 3, colorSliderLocation: 40]))
        testParent.allRequests.clear()

        when: "a blue (hue 66 = 237.6 degrees) is picked"
        driver.setColor([hue: 66, saturation: 100, level: 60])

        then:
        def d = testParent.allRequests.find { it.method == "setLightStatus" }.data
        d.colorMode == "color"
        d.speed == 0
        d.colorSliderLocation == driver.colorSliderLocation(*driver.hsvToRgb(237.6d / 360.0d, 1.0d, 1.0d))
        d.colorSliderLocation != 40
        state.nightlightSpeed == 0
        state.nightlightSliderLocation == d.colorSliderLocation
    }
}
