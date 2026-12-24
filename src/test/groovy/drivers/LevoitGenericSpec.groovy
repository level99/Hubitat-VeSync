package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestParent

/**
 * Unit tests for LevoitGeneric.groovy (Levoit Generic Device — fall-through diagnostic driver).
 *
 * Covers:
 *   Bug Pattern #1  — 2-arg update(status, nightLight) signature exists and is callable
 *   Bug Pattern #3  — envelope peel handles both single-wrap (purifier) and double-wrap (humidifier)
 *   Bug Pattern #12 — pref-seed fires when descriptionTextEnable is null, preserves false
 *   Happy path (purifier shape) — heuristic field parsing emits expected events for purifier response
 *   Happy path (humidifier shape) — heuristic field parsing emits expected events for humidifier response
 *   Unknown shape   — unknown-shape response sets compat="unknown shape" and doesn't throw
 *   compat detection — detectShape correctly classifies purifier vs humidifier vs unknown
 *   captureDiagnostics — command produces well-formed markdown with all expected sections
 *   Power fallback  — on() tries setSwitch first; tests that setSwitch request is made
 */
class LevoitGenericSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitGeneric.groovy"
    }

    @Override
    Map defaultSettings() {
        // descriptionTextEnable null simulates first-install-before-Save state
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #1: 2-arg update signature
    // -------------------------------------------------------------------------

    def "update(status, nightLight) 2-arg signature is callable (Bug Pattern #1)"() {
        given: "a single-wrapped purifier-shape status response"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def deviceData = fixture.responses.purifier_on_manual as Map
        def status = v2StatusEnvelope(deviceData)

        when: "parent calls update(status, nightLight) with null nightLight"
        def result = driver.update(status, null)

        then: "method exists and returns without throwing MissingMethodException"
        result == true
        noExceptionThrown()
    }

    def "update(status) 1-arg signature is callable"() {
        given: "a single-wrapped status response"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = v2StatusEnvelope(fixture.responses.purifier_on_manual as Map)

        when:
        def result = driver.update(status)

        then:
        result == true
        noExceptionThrown()
    }

    def "update() 0-arg signature exists (calls into self-fetch path without throwing)"() {
        // The 0-arg update() calls hubBypass which calls parent.sendBypassRequest.
        // In the test harness, TestParent.sendBypassRequest returns an ok response
        // with no device fields; update() should complete without throwing.
        given: "no prior state"

        when: "0-arg update() is called"
        driver.update()

        then: "no exception thrown"
        noExceptionThrown()
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #3: envelope peel — single-wrap and double-wrap
    // -------------------------------------------------------------------------

    def "applyStatus peels single-wrap envelope to reach purifier device fields (Bug Pattern #3)"() {
        given: "a single-wrapped purifier status response"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def deviceData = fixture.responses.purifier_on_manual as Map
        def status = v2StatusEnvelope(deviceData)

        when: "applyStatus is called with the single-wrapped envelope"
        driver.applyStatus(status)

        then: "device fields were reached — switch=on and PM25 emitted confirms dereference worked"
        lastEventValue("switch") == "on"
        lastEventValue("airQuality") != null
    }

    def "info tile power state agrees with the switch attribute when powerSwitch is a Boolean"() {
        // The switch event derives via asBool; the info tile previously used a raw `== 1`. For a
        // Boolean-typed powerSwitch (true == 1 is false), the two diverged — the tile said "off"
        // while the switch said "on". Both now route through asBool. Discriminating: pre-fix the
        // tile shows "Power: off" here.
        given: "powerSwitch arrives as a Boolean true (not the integer 1)"
        def status = [code: 0, result: [powerSwitch: true]]

        when:
        driver.applyStatus(status)

        then: "the switch attribute reads on"
        lastEventValue("switch") == "on"

        and: "the info tile agrees — 'Power: on', not 'Power: off'"
        def info = lastEventValue("info")
        info?.contains("Power: on")
        !(info?.contains("Power: off"))
    }

    def "applyStatus peels double-wrap envelope to reach humidifier device fields (Bug Pattern #3)"() {
        given: "a double-wrapped humidifier status response"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def deviceData = fixture.responses.humidifier_on_auto as Map
        def status = humidifierStatusEnvelope(deviceData)

        when: "applyStatus is called with the double-wrapped envelope"
        driver.applyStatus(status)

        then: "device fields were reached — humidity event confirms peel worked"
        lastEventValue("humidity") != null
        lastEventValue("switch") == "on"
    }

    def "update() self-fetch peels a double-wrapped envelope in hasDeviceFields and applies status (Bug Pattern #3)"() {
        // Guards the hasDeviceFields() peel path (Phase 3c migration to shared peelEnvelope).
        // hasDeviceFields(resp.data) must peel the double-wrap to recognize device fields;
        // if the peel under-shoots, hasDeviceFields returns false, applyStatus never runs on
        // the first response, and no humidity event is emitted from this path.
        given: "getPurifierStatus returns a double-wrapped humidifier-shape response with real device fields"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def deviceData = fixture.responses.humidifier_on_auto as Map
        testParent.cannedResponse = [status: 200, data: humidifierStatusEnvelope(deviceData)]

        when: "0-arg update() self-fetch runs"
        driver.update()

        then: "hasDeviceFields peeled the double-wrap, so applyStatus emitted device events"
        lastEventValue("humidity") != null
        lastEventValue("switch") == "on"
        noExceptionThrown()
    }

    def "applyStatus handles null status gracefully without throwing"() {
        when: "applyStatus is called with null"
        driver.applyStatus(null)

        then: "no exception thrown"
        noExceptionThrown()
    }

    def "applyStatus handles empty result map without throwing"() {
        given: "a status with an empty result"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = [code: 0, result: [:], traceId: "test"]

        when:
        driver.applyStatus(status)

        then:
        noExceptionThrown()
        lastEventValue("compat") == "unknown shape"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires when descriptionTextEnable is null and sets it to true (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null (first install before Save)"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        when: "applyStatus is called (pref-seed is at the top of applyStatus)"
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.purifier_on_manual as Map))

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
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        driver.applyStatus(v2StatusEnvelope(fixture.responses.purifier_on_manual as Map))

        then: "updateSetting NOT called for descriptionTextEnable (user setting preserved)"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    def "pref-seed only fires once across multiple applyStatus calls (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = v2StatusEnvelope(fixture.responses.purifier_on_manual as Map)

        when: "applyStatus is called twice"
        driver.applyStatus(status)
        driver.applyStatus(status)

        then: "updateSetting for descriptionTextEnable was called exactly once"
        def seedCalls = testDevice.settingsUpdates.findAll { it.name == "descriptionTextEnable" }
        seedCalls.size() == 1
    }

    // -------------------------------------------------------------------------
    // Happy path: purifier-shape response
    // -------------------------------------------------------------------------

    def "applyStatus happy path from purifier-shape fixture emits expected events"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = v2StatusEnvelope(fixture.responses.purifier_on_manual as Map)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "compat is 'v2-api purifier (N fields)'"
        String compat = lastEventValue("compat") as String
        compat.startsWith("v2-api purifier")

        and: "airQualityIndex is the canonical Hubitat AirQuality capability attribute (numeric)"
        lastEventValue("airQualityIndex") == 1

        and: "airQuality is the categorical mapping from AQLevel (matches Vital 200S precedent)"
        lastEventValue("airQuality") == "good"

        and: "filter is populated from filterLifePercent"
        lastEventValue("filter") == 75

        and: "mode is populated from workMode"
        lastEventValue("mode") == "manual"

        and: "info attribute is populated"
        lastEventValue("info") != null

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "applyStatus emits switch=off when powerSwitch=0 in purifier shape"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = v2StatusEnvelope(fixture.responses.purifier_off as Map)

        when:
        driver.applyStatus(status)

        then:
        lastEventValue("switch") == "off"
    }

    // -------------------------------------------------------------------------
    // Happy path: humidifier-shape response
    // -------------------------------------------------------------------------

    def "applyStatus happy path from humidifier-shape fixture emits expected events"() {
        given:
        settings.descriptionTextEnable = true
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        // Use double-wrap (humidifier shape) to also cover BP#3 in happy path
        def status = humidifierStatusEnvelope(fixture.responses.humidifier_on_auto as Map)

        when:
        driver.applyStatus(status)

        then: "switch is on"
        lastEventValue("switch") == "on"

        and: "compat is 'v2-api humidifier (N fields)'"
        String compat = lastEventValue("compat") as String
        compat.startsWith("v2-api humidifier")

        and: "humidity is populated"
        lastEventValue("humidity") == 42

        and: "mode is 'auto' (reverse-mapped from autoPro)"
        lastEventValue("mode") == "auto"

        and: "level is populated (mapped from virtualLevel)"
        lastEventValue("level") != null

        and: "filter is populated from filterLifePercent"
        lastEventValue("filter") == 90

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    def "autoPro workMode is reverse-mapped to 'auto' in humidifier-shape response"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def deviceData = fixture.responses.humidifier_on_auto as Map
        assert deviceData.workMode == "autoPro"
        def status = humidifierStatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then: "mode attribute is 'auto', not 'autoPro'"
        lastEventValue("mode") == "auto"
        lastEventValue("mode") != "autoPro"
    }

    // -------------------------------------------------------------------------
    // Unknown shape handling
    // -------------------------------------------------------------------------

    def "applyStatus sets compat to 'unknown shape' when response has minimal fields"() {
        given:
        settings.descriptionTextEnable = false
        def fixture = loadYamlFixture("LevoitGeneric.yaml")
        def status = v2StatusEnvelope(fixture.responses.unknown_shape_minimal as Map)

        when:
        driver.applyStatus(status)

        then: "compat is 'unknown shape'"
        lastEventValue("compat") == "unknown shape"

        and: "switch is still emitted (powerSwitch field was present)"
        lastEventValue("switch") == "on"

        and: "no exception thrown"
        noExceptionThrown()
    }

    @Unroll
    def "compat is 'v2-api #expectedKind' when multiple #expectedKind-indicator fields are present"() {
        given: "a status with typical ${expectedKind} fields"
        settings.descriptionTextEnable = false
        def status = v2StatusEnvelope(deviceData)

        when:
        driver.applyStatus(status)

        then:
        String compat = lastEventValue("compat") as String
        compat.startsWith("v2-api ${expectedKind}")

        where:
        expectedKind | deviceData
        "purifier"   | [powerSwitch: 1, PM25: 10, AQLevel: 2, fanSpeedLevel: 2, manualSpeedLevel: 2, filterLifePercent: 80]
        "humidifier" | [powerSwitch: 1, humidity: 50, mistLevel: 3, virtualLevel: 3, targetHumidity: 60, waterLacksState: 0]
    }

    // -------------------------------------------------------------------------
    // captureDiagnostics produces well-formed markdown
    // -------------------------------------------------------------------------

    def "captureDiagnostics() command produces well-formed markdown in diagnostics attribute"() {
        given: "a device with known data values"
        settings.descriptionTextEnable = false
        // Use the public updateDataValue API (dataValues field is private)
        testDevice.updateDataValue("deviceType", "LAP-UNKNOWN-WUS")
        testDevice.updateDataValue("cid", "test-cid-12345678")

        when: "captureDiagnostics is called"
        driver.captureDiagnostics()

        then: "diagnostics attribute was emitted"
        def diagEvent = testDevice.events.find { it.name == "diagnostics" }
        diagEvent != null

        and: "value contains the markdown header"
        String diag = diagEvent.value as String
        diag.contains("Levoit Generic Device Diagnostic Capture")

        and: "value contains getPurifierStatus section"
        diag.contains("getPurifierStatus")

        and: "value contains getHumidifierStatus section"
        diag.contains("getHumidifierStatus")

        and: "value contains Interpretation section"
        diag.contains("Interpretation")

        and: "value ends with link hint for the issue template"
        diag.contains("new-device-support")

        and: "no exceptions thrown"
        noExceptionThrown()
    }

    def "captureDiagnostics() sends both getPurifierStatus and getHumidifierStatus API calls"() {
        given:
        settings.descriptionTextEnable = false
        testDevice.updateDataValue("deviceType", "LAP-UNKNOWN-WUS")

        when:
        driver.captureDiagnostics()

        then: "both probe methods were requested"
        def purifierReq = testParent.allRequests.find { it.method == "getPurifierStatus" }
        def humidifierReq = testParent.allRequests.find { it.method == "getHumidifierStatus" }
        purifierReq != null
        humidifierReq != null
    }

    // -------------------------------------------------------------------------
    // Power control
    // -------------------------------------------------------------------------

    def "on() sends setSwitch with powerSwitch=1 and switchIdx=0"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.on()

        then: "setSwitch was sent with correct payload"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 1
        req.data.switchIdx == 0
    }

    def "off() sends setSwitch with powerSwitch=0 and switchIdx=0"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.off()

        then: "setSwitch was sent with correct payload"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req != null
        req.data.powerSwitch == 0
        req.data.switchIdx == 0
    }

    def "on() falls back to setPower when setSwitch returns inner code -1"() {
        given: "TestParent is configured to return innerCode=-1 for the first call (setSwitch)"
        settings.descriptionTextEnable = false
        // Pre-program the first sendBypassRequest call to return inner code -1 (device rejection)
        testParent.cannedResponse = TestParent.innerErrorResponse()

        when:
        driver.on()

        then: "setPower was also attempted as V1 fallback (after setSwitch failed)"
        def setPowerReq = testParent.allRequests.find { it.method == "setPower" }
        setPowerReq != null
        setPowerReq.data.powerSwitch == 1
    }

    // The V2 setSwitch attempt is a probe: a refusal that sends the driver to V1 setPower (inner
    // -1, or a request refused at the top level) is DEBUG only, and a fallback that succeeds
    // logs no ERROR at all. Only the final failure is reported.
    @Unroll
    def "#command falls back to setPower quietly when setSwitch is refused (#label)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.requestResponses = [[status: 200, data: body]]

        when:
        command == "on" ? driver.on() : driver.off()

        then: "setPower was sent and succeeded"
        testParent.allRequests*.method == ["setSwitch", "setPower"]
        lastEventValue("switch") == (command == "on" ? "on" : "off")

        and: "the refused probe logged no ERROR"
        testLog.errors.isEmpty()

        where:
        command | label                   | body
        "on"    | "top-level code"        | [code: -11004000, msg: "Method not found", result: null]
        "off"   | "top-level code"        | [code: -11004000, msg: "Method not found", result: null]
        "on"    | "inner code -1"         | [code: 0, result: [code: -1]]
        // A code too long for a Long is not one of the no-fallback codes; matching it by base
        // must not throw (NumberFormatException) and abort on().
        "on"    | "over-long top-level code" | [code: "-1234567890123456789012", msg: "refused", result: null]
    }

    @Unroll
    def "on() does not fall back for a non-method refusal (top-level code #code) and reports it"() {
        given:
        testParent.requestResponses = [[status: 200, data: [code: code, msg: "refused", result: null]]]

        when:
        driver.on()

        then:
        testParent.allRequests*.method == ["setSwitch"]
        testLog.errors.any { it.contains("outer code ${code}") }
        testLog.errors.any { it.contains("Power on failed") }

        where: "rate limit, token / auth and device-offline codes from pyvesync utils/errors.py; -11300030 and -11201022 match by base code"
        code << [-11003000, -16906000, -11001000, -11201000, -11202000, -11300000, -11300027, -11302000, -11300030, -11201022]
    }

    def "on() reports the final failure once when both setSwitch and setPower are refused"() {
        given:
        testParent.requestResponses = [[status: 200, data: [code: -11000000, result: null]],
                                       [status: 200, data: [code: -11000000, result: null]]]

        when:
        driver.on()

        then: "one outer-code ERROR (from the setPower reply) plus the failure line"
        testLog.errors.findAll { it.contains("outer code") }.size() == 1
        testLog.errors.any { it.contains("setPower V1 fallback also failed") }
    }

    def "update(): a purifier probe refused at the top level is quiet when the humidifier read succeeds"() {
        given:
        testParent.requestResponses = [
            [status: 200, data: [code: -11000000, msg: "refused", result: null]],
            TestParent.successResponse([powerSwitch: 1, humidity: 44, targetHumidity: 50])
        ]

        when:
        driver.update()

        then: "both reads were sent, the humidifier data applied, and no ERROR was logged"
        testParent.allRequests*.method == ["getPurifierStatus", "getHumidifierStatus"]
        lastEventValue("humidity") == 44
        testLog.errors.isEmpty()
    }

    def "update(): when both reads fail, the final (humidifier) refusal is reported"() {
        given:
        testParent.requestResponses = [
            [status: 200, data: [code: -11000000, result: null]],
            [status: 200, data: [code: -11000001, result: null]]
        ]

        when:
        driver.update()

        then:
        !testLog.errors.any { it.contains("outer code -11000000") }
        testLog.errors.any { it.contains("outer code -11000001") }
    }

    // -------------------------------------------------------------------------
    // SwitchLevel 2-arg overload
    // -------------------------------------------------------------------------

    def "setLevel(50) 1-arg emits level event (Generic best-effort pass-through)"() {
        // Baseline: confirm 1-arg setLevel emits the level attribute.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setLevel(50)

        then: "level event emitted with value 50"
        noExceptionThrown()
        def evt = testDevice.allEvents("level")
        evt.size() > 0
        evt.last().value == 50
    }

    def "setLevel(50, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given:
        settings.descriptionTextEnable = false

        when: "setLevel is called with two args (level=50, duration=30)"
        driver.setLevel(50, 30)

        then: "same outcome as setLevel(50) — level event emitted"
        noExceptionThrown()
        def evt = testDevice.allEvents("level")
        evt.size() > 0
        evt.last().value == 50
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #26: safeIntArg regression — non-numeric RM inputs must not throw
    // -------------------------------------------------------------------------

    def "BP26: setLevel('abc') does not throw on non-numeric input from Rule Machine (Generic)"() {
        // Before BP26 fix, passing a non-numeric string to setLevel caused an implicit
        // coercion attempt that could throw, swallowed silently by the Hubitat sandbox.
        // safeIntArg("abc", 0) returns 0 safely.
        given:
        settings.descriptionTextEnable = false

        when: "setLevel called with non-numeric string"
        driver.setLevel("abc")

        then: "no exception thrown"
        noExceptionThrown()

        and: "no error logged"
        testLog.errors.isEmpty()
    }

    def "BP26: setLevel(null) is rejected via requireNotNull — no level event, logWarn (Generic, W1)"() {
        // W1 fix: LevoitGeneric.setLevel(val) now starts with
        // `if (!requireNotNull(val, "setLevel")) return` — null is rejected before
        // safeIntArg is reached, so no level event is emitted and no API call is made.
        // Pre-fix (old behavior): safeIntArg(null, 0) returned 0 and level=0 was emitted.
        // Post-fix (W1 behavior): requireNotNull logs a WARN naming "setLevel" and returns.
        //
        // Both-ways: orchestrator-owned.
        given:
        settings.descriptionTextEnable = true

        when: "setLevel called with null (Rule Machine blank parameter slot)"
        driver.setLevel(null)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no level event was emitted — requireNotNull short-circuited before any event"
        testDevice.allEvents("level").isEmpty()

        and: "a logWarn naming 'setLevel' was emitted (requireNotNull rejection)"
        testLog.warns.any { it.contains("setLevel") }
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
