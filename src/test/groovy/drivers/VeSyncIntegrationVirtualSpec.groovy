package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestDevice

/**
 * Unit tests for VeSyncIntegrationVirtual.groovy (virtual test parent driver).
 *
 * Covers:
 *   1. spawnFromFixture creates child device with correct DNI, label, driver name,
 *      deviceType, and configModule data values.
 *   2. spawnFromFixture WARNs but proceeds when state.realParentDetected=true — child
 *      IS created; WARN emitted; fixtureMode set to "ready".
 *   3. sendBypassRequest with matching payload keys logs DEBUG (not WARN/ERROR)
 *      and triggers deliverFixtureResponse.
 *   4. sendBypassRequest with mismatched data keys logs ERROR containing key diff.
 *   5. sendBypassRequest from an unbound child logs ERROR.
 *   6. resetAllChildren removes all children and clears state.childFixtures.
 *   7. synthesizeStatusResponse returns bypassV2 envelope shape with accumulated
 *      state mutations applied.
 *   Phase 1.7 additions:
 *   8. spawnFromFixture LAP-V201S (v2_purifier) creates child + setSwitch mutates powerSwitch.
 *   9. spawnFromFixture Classic300S (v1_humidifier) creates child + setHumidityMode mutates mode.
 *  10. spawnFromFixture LEH-S601S (v2_humidifier) creates child + setHumidityMode mutates workMode.
 *  11. spawnFromFixture LTF-F422S (fan) creates child + setLevel mutates manualSpeedLevel.
 *  12. canonicalDefaultState for unknown fixture returns empty map (defensive).
 *
 * Architecture note:
 *   The virtual parent driver is loaded as a Groovy script (same as real drivers).
 *   sendBypassRequest constructs a `groovy.util.Expando` as a sandbox-safe stand-in
 *   for the HttpResponseDecorator that children's closures receive in production
 *   (Hubitat's Groovy sandbox does not support inner class declarations in driver
 *   scripts). Expando supports the same property-access pattern (`resp.status`,
 *   `resp.data`) that Core 200S's checkHttpResponse() uses.
 *
 *   The driver uses `addChildDevice`, `getChildDevice`, `getChildDevices`, and
 *   `deleteChildDevice` — Hubitat sandbox globals. We wire these via metaClass to
 *   operate on a local Map of TestDevice instances.
 */
class VeSyncIntegrationVirtualSpec extends HubitatSpec {

    // In-memory child device registry: DNI -> TestDevice
    // Wired into the driver via metaClass overrides of addChildDevice/getChildDevice/etc.
    Map<String, TestDevice> childRegistry = [:]

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/VeSyncIntegrationVirtual.groovy"
    }

    @Override
    Map defaultSettings() {
        return [
            descriptionTextEnable: true,
            debugOutput: true,       // on so we can assert log.debug calls
            verboseDebug: false
        ]
    }

    @Override
    void wireSandbox(def driverInstance) {
        super.wireSandbox(driverInstance)

        def mc = driverInstance.metaClass

        // Override runIn to be a no-op (base HubitatSpec registers it, but we also need
        // to accept the [data: ...] overload used by the virtual parent's deliverFixtureResponse call)
        mc.runIn = { Object[] args ->
            // no-op: don't actually schedule; tests call deliverFixtureResponse manually
        }

        // Wire child device management APIs
        mc.addChildDevice = { String namespace, String driverName, String dni, Map options = [:] ->
            def child = new TestDevice()
            child.deviceNetworkId = dni
            child.name = driverName
            child.label = options?.label ?: driverName
            childRegistry[dni] = child
            return child
        }

        mc.getChildDevice = { String dni ->
            childRegistry[dni]
        }

        mc.getChildDevices = { ->
            childRegistry.values().toList()
        }

        mc.deleteChildDevice = { String dni ->
            childRegistry.remove(dni)
        }

        // Wire sendEvent to also record in testDevice (already done by super) and
        // allow device.updateSetting to work correctly.
        // Note: the driver calls `sendEvent(name:..., value:...)` at top-level (not device.sendEvent)
        // HubitatSpec.wireSandbox already handles this via mc.sendEvent = { ... }
    }

    def setup() {
        // Closures wired in HubitatSpec.setup() reference `childRegistry` as a
        // field on this spec instance (Groovy resolves at call-time via property
        // dispatch, not capture-time). Reassigning the field here gives each
        // test a fresh empty registry without needing to re-wire the metaClass.
        childRegistry = [:]
    }

    // -------------------------------------------------------------------------
    // Shared fixture helper
    // -------------------------------------------------------------------------

    private Map makeCore200SStatus(boolean enabled = true, int level = 1,
                                   String mode = "manual", int filterLife = 80) {
        return [
            code  : 0,
            result: [
                enabled    : enabled,
                level      : level,
                mode       : mode,
                filter_life: filterLife,
                night_light: "on",
                display    : true,
                child_lock : false,
                extension  : [timer_remain: 0]
            ]
        ]
    }

    // -------------------------------------------------------------------------
    // Test 1: spawnFromFixture creates child with correct metadata
    // -------------------------------------------------------------------------

    def "spawnFromFixture Core200S creates child with correct DNI, label, driver name, deviceType, configModule"() {
        given: "no real parent present"
        state.realParentDetected = false

        when:
        driver.spawnFromFixture("Core200S", "Test Air Purifier")

        then: "child device was created with the virtual DNI convention"
        def expectedDni = "VirtualVeSync-Core200S-Test-Air-Purifier"
        childRegistry.containsKey(expectedDni)

        and: "child label matches the requested label"
        childRegistry[expectedDni].label == "Test Air Purifier"

        and: "child driver name is the exact frozen name for Core 200S"
        childRegistry[expectedDni].name == "Levoit Core200S Air Purifier"

        and: "child deviceType data value is set"
        childRegistry[expectedDni].getDataValue("deviceType") == "Core200S"

        and: "child configModule data value is set to the pyvesync canonical value"
        childRegistry[expectedDni].getDataValue("configModule") == "WifiBTOnboardingNotificationsCore200S"

        and: "state.childFixtures records the binding"
        state.childFixtures[expectedDni] == "Core200S"

        and: "state.fixtureSnapshots has a default-state entry for the DNI"
        state.fixtureSnapshots[expectedDni] != null
        state.fixtureSnapshots[expectedDni].enabled == true
        state.fixtureSnapshots[expectedDni].level   == 1
        state.fixtureSnapshots[expectedDni].mode    == "manual"

        and: "no ERROR logs"
        testLog.errors.isEmpty()
    }

    def "spawnFromFixture emits fixtureMode=ready after successful spawn"() {
        given:
        state.realParentDetected = false

        when:
        driver.spawnFromFixture("Core200S", "MyPurifier")

        then:
        lastEventValue("fixtureMode") == "ready"
    }

    def "spawnFromFixture emits lastFixtureLoaded=Core200S after successful spawn"() {
        given:
        state.realParentDetected = false

        when:
        driver.spawnFromFixture("Core200S", "MyPurifier")

        then:
        lastEventValue("lastFixtureLoaded") == "Core200S"
    }

    // -------------------------------------------------------------------------
    // Test 2: spawnFromFixture WARNs but proceeds when real parent detected
    // -------------------------------------------------------------------------

    def "spawnFromFixture WARNs but proceeds when state.realParentDetected=true"() {
        given: "real parent simulated via state flag"
        state.realParentDetected = true

        when:
        driver.spawnFromFixture("Core200S", "CoexistChild")

        then: "child IS created despite real parent signal"
        def expectedDni = "VirtualVeSync-Core200S-CoexistChild"
        childRegistry.containsKey(expectedDni)

        and: "fixtureMode is 'ready' (spawn proceeded)"
        lastEventValue("fixtureMode") == "ready"

        and: "WARN logged mentioning real VeSync Integration parent"
        testLog.warns.any { it.contains("Real 'VeSync Integration' parent") }

        and: "no ERROR logged (not a hard block)"
        testLog.errors.isEmpty()
    }

    def "spawnFromFixture WARNs but proceeds when detectRealParent heuristic fires (non-virtual child exists)"() {
        given: "a pre-existing non-virtual child device"
        def realChild = new TestDevice()
        realChild.deviceNetworkId = "some-real-vesync-device-cid"
        childRegistry["some-real-vesync-device-cid"] = realChild

        // Don't set state.realParentDetected — let heuristic fire
        state.realParentDetected = null

        when:
        driver.spawnFromFixture("Core200S", "CoexistChild2")

        then: "virtual child created despite heuristic detecting real child"
        def virtualDni = "VirtualVeSync-Core200S-CoexistChild2"
        childRegistry.containsKey(virtualDni)

        and: "fixtureMode is 'ready'"
        lastEventValue("fixtureMode") == "ready"

        and: "WARN logged"
        testLog.warns.any { it.contains("Real 'VeSync Integration' parent") }

        and: "total children = original real child + new virtual child"
        childRegistry.size() == 2
    }

    // -------------------------------------------------------------------------
    // Test 3: sendBypassRequest with matching keys logs DEBUG not ERROR
    // -------------------------------------------------------------------------

    def "sendBypassRequest with matching setSwitch keys logs DEBUG (not WARN/ERROR)"() {
        given: "child bound to Core200S fixture"
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierA")
        String dni = "VirtualVeSync-Core200S-PurifierA"
        testLog.reset()  // clear spawn-time logs

        def childDevice = childRegistry[dni]
        settings.debugOutput = true

        when: "send setSwitch with canonical keys: [enabled, id]"
        def result = driver.sendBypassRequest(childDevice, [
            method: "setSwitch",
            source: "APP",
            data  : [enabled: false, id: 0]
        ], { resp -> /* no-op closure */ })

        then: "no ERROR logged"
        testLog.errors.isEmpty()

        and: "no WARN logged for key mismatch"
        !testLog.warns.any { it.contains("mismatch") }

        and: "DEBUG message logged confirming payload validated"
        testLog.debugs.any { it.contains("Payload validated") && it.contains("setSwitch") }

        and: "result is true (success)"
        result == true
    }

    // BP29: device-off injection harness. state.injectInnerCode lets a test (or a live
    // diagnostic) force VeSync's BYPASS_DEVICE_IS_OFF (11005000) inner result code so the
    // child's failure branch can be reproduced through the real sendBypassRequest flow.
    //
    // NON-VACUITY: asserts the closure receives data.result.code == 11005000 (the injected
    // value) AND that the injection is one-shot (cleared after use, next call is success
    // again). Reverting the injection block in VeSyncIntegrationVirtual.sendBypassRequest
    // makes the inner code stay 0, so both the "== 11005000" and the "injection consumed"
    // assertions go RED. (Orchestrator owns the both-ways proof.)
    def "sendBypassRequest with state.injectInnerCode forces a BYPASS_DEVICE_IS_OFF envelope, one-shot (BP29 harness)"() {
        given: "child bound to a humidifier fixture, device-off injection armed"
        state.realParentDetected = false
        driver.spawnFromFixture("Classic300S", "HumidA")
        String dni = "VirtualVeSync-Classic300S-HumidA"
        testLog.reset()
        def child = childRegistry[dni]
        settings.debugOutput = true
        state.injectInnerCode = 11005000

        Integer capturedFirst = null
        Integer capturedSecond = null

        when: "first write: the injected device-off code is delivered to the closure"
        driver.sendBypassRequest(child, [
            method: "setVirtualLevel",
            source: "APP",
            data  : [id: 0, level: 5, type: "mist"]
        ], { resp -> capturedFirst = resp?.data?.result?.code as Integer })

        then: "the child received VeSync's device-off inner code"
        capturedFirst == 11005000

        and: "the injection was consumed (one-shot): state cleared"
        state.injectInnerCode == null

        when: "second write with no fresh injection: back to success envelope"
        driver.sendBypassRequest(child, [
            method: "setVirtualLevel",
            source: "APP",
            data  : [id: 0, level: 5, type: "mist"]
        ], { resp -> capturedSecond = resp?.data?.result?.code as Integer })

        then: "default happy-path inner code 0 — injection did not bleed forward"
        capturedSecond == 0
    }

    def "sendBypassRequest with matching setLevel keys logs DEBUG (not WARN/ERROR)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierB")
        String dni = "VirtualVeSync-Core200S-PurifierB"
        testLog.reset()
        def child = childRegistry[dni]
        settings.debugOutput = true

        when: "send setLevel with canonical keys: [level, id, type]"
        driver.sendBypassRequest(child, [
            method: "setLevel",
            source: "APP",
            data  : [level: 3, id: 0, type: "wind"]
        ], { resp -> /* closure */ })

        then:
        testLog.errors.isEmpty()
        testLog.debugs.any { it.contains("Payload validated") && it.contains("setLevel") }
    }

    // -------------------------------------------------------------------------
    // Test 4: sendBypassRequest with mismatched keys logs ERROR
    // -------------------------------------------------------------------------

    def "sendBypassRequest with mismatched data keys logs ERROR with key diff"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierC")
        String dni = "VirtualVeSync-Core200S-PurifierC"
        testLog.reset()
        def child = childRegistry[dni]

        when: "send setSwitch but with a wrong key name (powerSwitch instead of enabled)"
        driver.sendBypassRequest(child, [
            method: "setSwitch",
            source: "APP",
            data  : [powerSwitch: 0, switchIdx: 0]  // V2-line keys, wrong for Core line
        ], { resp -> /* closure */ })

        then: "ERROR logged containing key diff info"
        testLog.errors.any { it.contains("mismatch") && it.contains("setSwitch") }

        and: "ERROR message contains our actual keys"
        testLog.errors.any { it.contains("powerSwitch") || it.contains("switchIdx") }
    }

    // -------------------------------------------------------------------------
    // Test 5: sendBypassRequest from unbound child logs ERROR
    // -------------------------------------------------------------------------

    def "sendBypassRequest from unbound child logs ERROR"() {
        given: "a child device that was never spawned via spawnFromFixture"
        def unboundChild = new TestDevice()
        unboundChild.deviceNetworkId = "some-unbound-device-dni"

        when:
        driver.sendBypassRequest(unboundChild, [
            method: "setSwitch",
            source: "APP",
            data  : [enabled: true, id: 0]
        ], { resp -> /* closure */ })

        then: "ERROR logged about unbound child"
        testLog.errors.any { it.contains("unbound") || it.contains("no fixture mapping") }
    }

    // -------------------------------------------------------------------------
    // Test 6: resetAllChildren
    // -------------------------------------------------------------------------

    def "resetAllChildren removes all spawned children and clears state.childFixtures"() {
        given: "two children spawned"
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "Purifier1")
        driver.spawnFromFixture("Core200S", "Purifier2")
        assert childRegistry.size() == 2
        assert (state.childFixtures ?: [:]).size() == 2

        when:
        driver.resetAllChildren()

        then: "child registry empty"
        childRegistry.isEmpty()

        and: "state.childFixtures cleared"
        (state.childFixtures ?: [:]).isEmpty()

        and: "fixtureMode reset to ready"
        lastEventValue("fixtureMode") == "ready"

        and: "no errors"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Test 7: synthesizeStatusResponse returns correct envelope + state mutations
    // -------------------------------------------------------------------------

    def "synthesizeStatusResponse returns Core200S default state in correct envelope"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierD")
        String dni = "VirtualVeSync-Core200S-PurifierD"

        when:
        Map response = driver.synthesizeStatusResponse(dni, "Core200S")

        then: "outer envelope has code:0"
        response.code == 0

        and: "result map contains Core200S device fields"
        response.result != null
        response.result.enabled == true
        response.result.level   == 1
        response.result.mode    == "manual"
        response.result.filter_life == 80
    }

    def "synthesizeStatusResponse reflects setSwitch mutation (enabled=false)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierE")
        String dni = "VirtualVeSync-Core200S-PurifierE"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send setSwitch(enabled=false)"
        driver.sendBypassRequest(child, [
            method: "setSwitch",
            source: "APP",
            data  : [enabled: false, id: 0]
        ], { resp -> /* closure */ })

        then: "canonical snapshot now has enabled=false"
        state.fixtureSnapshots[dni]?.enabled == false

        and: "synthesizeStatusResponse reflects mutation"
        def response = driver.synthesizeStatusResponse(dni, "Core200S")
        response.result.enabled == false
    }

    def "synthesizeStatusResponse reflects setLevel mutation (level=3, mode=manual)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierF")
        String dni = "VirtualVeSync-Core200S-PurifierF"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send setLevel(level=3)"
        driver.sendBypassRequest(child, [
            method: "setLevel",
            source: "APP",
            data  : [level: 3, id: 0, type: "wind"]
        ], { resp -> /* closure */ })

        then: "canonical snapshot updated"
        state.fixtureSnapshots[dni]?.level == 3
        state.fixtureSnapshots[dni]?.mode  == "manual"

        and: "response reflects mutation"
        def response = driver.synthesizeStatusResponse(dni, "Core200S")
        response.result.level == 3
    }

    def "synthesizeStatusResponse reflects setPurifierMode mutation (mode=sleep)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierG")
        String dni = "VirtualVeSync-Core200S-PurifierG"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send setPurifierMode(mode=sleep)"
        driver.sendBypassRequest(child, [
            method: "setPurifierMode",
            source: "APP",
            data  : [mode: "sleep"]
        ], { resp -> /* closure */ })

        then: "snapshot mode updated"
        state.fixtureSnapshots[dni]?.mode == "sleep"
    }

    def "synthesizeStatusResponse reflects resetFilter mutation (filter_life=100)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierH")
        String dni = "VirtualVeSync-Core200S-PurifierH"
        // Manually lower filter life in snapshot
        Map snaps = new HashMap(state.fixtureSnapshots ?: [:])
        Map snap = new HashMap(snaps[dni] ?: [:])
        snap.filter_life = 8
        snaps[dni] = snap
        state.fixtureSnapshots = snaps

        def child = childRegistry[dni]
        testLog.reset()

        when: "send resetFilter"
        driver.sendBypassRequest(child, [
            method: "resetFilter",
            source: "APP",
            data  : [:]
        ], { resp -> /* closure */ })

        then: "filter life reset to 100"
        state.fixtureSnapshots[dni]?.filter_life == 100
    }

    // -------------------------------------------------------------------------
    // BP12: pref-seed fires in updated()
    // -------------------------------------------------------------------------

    def "pref-seed fires in updated() when descriptionTextEnable is null (BP12)"() {
        given:
        settings.descriptionTextEnable = null
        state.prefsSeeded = null

        when:
        driver.updated()

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite user-set false in updated() (BP12)"() {
        given:
        settings.descriptionTextEnable = false
        state.prefsSeeded = null

        when:
        driver.updated()

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
    }

    // -------------------------------------------------------------------------
    // BP16: ensureDebugWatchdog auto-disables stuck debugOutput
    // -------------------------------------------------------------------------

    def "ensureDebugWatchdog disables stuck debugOutput after 30 min (BP16)"() {
        given: "debug enabled 35 min ago"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (35 * 60 * 1000)

        when:
        driver.ensureDebugWatchdog()

        then: "debug disabled"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall != null
        debugCall.value == false

        and: "state.debugEnabledAt cleared"
        !state.containsKey("debugEnabledAt")
    }

    def "ensureDebugWatchdog no-ops within 30 min window (BP16)"() {
        given: "debug enabled 5 min ago"
        settings.debugOutput = true
        state.debugEnabledAt = driver.now() - (5 * 60 * 1000)

        when:
        driver.ensureDebugWatchdog()

        then: "no updateSetting call"
        testDevice.settingsUpdates.find { it.name == "debugOutput" } == null
    }

    // -------------------------------------------------------------------------
    // sendBypassRequest: closure receives Expando response with status=200
    // -------------------------------------------------------------------------

    def "sendBypassRequest closure receives a response with status 200"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierClosure")
        String dni = "VirtualVeSync-Core200S-PurifierClosure"
        def child = childRegistry[dni]
        testLog.reset()

        int capturedStatus = -1

        when:
        driver.sendBypassRequest(child, [
            method: "setSwitch",
            source: "APP",
            data  : [enabled: true, id: 0]
        ], { resp ->
            capturedStatus = resp.status
        })

        then:
        capturedStatus == 200
    }

    // -------------------------------------------------------------------------
    // sendBypassRequest: unknown method logs WARN but does NOT log ERROR
    // -------------------------------------------------------------------------

    def "sendBypassRequest with unknown method logs WARN but not ERROR"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierUnknown")
        def child = childRegistry["VirtualVeSync-Core200S-PurifierUnknown"]
        testLog.reset()

        when:
        driver.sendBypassRequest(child, [
            method: "someUnknownMethod",
            source: "APP",
            data  : [foo: "bar"]
        ], { resp -> /* closure */ })

        then: "WARN logged (fixture op not found)"
        testLog.warns.any { it.contains("No fixture op") || it.contains("someUnknownMethod") }

        and: "no ERROR for unknown method (only WARN)"
        !testLog.errors.any { it.contains("someUnknownMethod") }
    }

    // -------------------------------------------------------------------------
    // detectRealParent false-negative — known limitation test
    // -------------------------------------------------------------------------

    def "detectRealParent returns false when getChildDevices is empty and no flag set (known false-negative limitation)"() {
        // KNOWN LIMITATION: detectRealParent() cannot detect a real VeSync Integration
        // parent that has not yet spawned any children. If the real parent is installed
        // but Resync Equipment has not been clicked, this returns false and spawnFromFixture()
        // will proceed — potentially putting virtual and real children on the same hub.
        // Users must fully uninstall the real parent before using the virtual test parent.
        // This test documents the gap; it is NOT asserting correct safety behavior.
        given: "no state flag and no children in the registry (empty hub)"
        state.realParentDetected = null
        assert childRegistry.isEmpty()

        when:
        boolean result = driver.detectRealParent()

        then: "known false-negative: returns false even though real parent may be installed"
        result == false
    }

    // -------------------------------------------------------------------------
    // addTimer via sendBypassRequest uses canonicalDefaultState path
    // Exercises the deep-copy fix — would throw UnsupportedOperationException
    // without it, because V1_PURIFIER_DEFAULT_STATE.extension is immutable.
    // -------------------------------------------------------------------------

    def "addTimer via sendBypassRequest does not throw when called via canonicalDefaultState path"() {
        given: "child spawned fresh (uses canonicalDefaultState, not patched snapshot)"
        state.realParentDetected = false
        driver.spawnFromFixture("Core200S", "PurifierAddTimer")
        String dni = "VirtualVeSync-Core200S-PurifierAddTimer"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send addTimer — mutator writes to snap.extension.timer_remain"
        driver.sendBypassRequest(child, [
            method: "addTimer",
            source: "APP",
            data  : [action: "off", total: 3600]
        ], { resp -> /* closure */ })

        then: "no exception thrown (UnsupportedOperationException would fire here without deep-copy fix)"
        noExceptionThrown()

        and: "canonical snapshot reflects timer set"
        state.fixtureSnapshots[dni]?.extension?.timer_remain == 3600

        and: "no errors logged"
        testLog.errors.isEmpty()
    }

    // =========================================================================
    // Phase 1.7: Family-template specs
    // One end-to-end spec per family (v2_purifier, v1_humidifier, v2_humidifier, fan).
    // v1_purifier is covered above via Core200S (same family).
    // =========================================================================

    // -------------------------------------------------------------------------
    // Test 8: v2_purifier — LAP-V201S (Vital 200S Air Purifier)
    // -------------------------------------------------------------------------

    def "spawnFromFixture LAP-V201S creates Vital 200S child + setSwitch updates powerSwitch in canonical state"() {
        given: "no real parent present"
        state.realParentDetected = false

        when: "spawn Vital 200S child"
        driver.spawnFromFixture("LAP-V201S", "My Vital 200S")

        then: "child created with correct metadata"
        def expectedDni = "VirtualVeSync-LAP-V201S-My-Vital-200S"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit Vital 200S Air Purifier"
        childRegistry[expectedDni].getDataValue("deviceType") == "LAP-V201S-WUS"

        and: "v2_purifier family default state seeded (powerSwitch=1, workMode=manual)"
        state.fixtureSnapshots[expectedDni] != null
        state.fixtureSnapshots[expectedDni].powerSwitch == 1
        state.fixtureSnapshots[expectedDni].workMode    == "manual"
        state.fixtureSnapshots[expectedDni].manualSpeedLevel == 2

        and: "synthesizeStatusResponse uses double-wrapped v2 envelope"
        def response = driver.synthesizeStatusResponse(expectedDni, "LAP-V201S")
        response.code == 0
        response.result != null
        response.result.code == 0
        response.result.result != null
        response.result.result.powerSwitch == 1

        when: "send setSwitch (powerSwitch=0) — v2_purifier mutator"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setSwitch",
            source: "APP",
            data  : [powerSwitch: 0, switchIdx: 0]
        ], { resp -> /* closure */ })

        then: "canonical snapshot reflects powerSwitch=0"
        state.fixtureSnapshots[expectedDni]?.powerSwitch == 0

        and: "double-wrapped response carries updated powerSwitch"
        def updatedResponse = driver.synthesizeStatusResponse(expectedDni, "LAP-V201S")
        updatedResponse.result.result.powerSwitch == 0

        and: "no errors"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Test 9: v1_humidifier — Classic300S (Classic 300S Humidifier)
    // -------------------------------------------------------------------------

    def "spawnFromFixture Classic300S creates Classic 300S child + setHumidityMode updates mode in canonical state"() {
        given:
        state.realParentDetected = false

        when: "spawn Classic 300S child"
        driver.spawnFromFixture("Classic300S", "My Classic 300S")

        then: "child created with correct metadata"
        def expectedDni = "VirtualVeSync-Classic300S-My-Classic-300S"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit Classic 300S Humidifier"
        childRegistry[expectedDni].getDataValue("deviceType") == "LUH-A601S-WUSB"

        and: "v1_humidifier family default state seeded (enabled=true, mode=manual)"
        def snap = state.fixtureSnapshots[expectedDni]
        snap != null
        snap.enabled == true
        snap.mode    == "manual"
        snap.mist_virtual_level == 5

        and: "synthesizeStatusResponse uses single-wrapped v1 envelope"
        def response = driver.synthesizeStatusResponse(expectedDni, "Classic300S")
        response.code == 0
        response.result != null
        response.result.enabled == true
        response.result.mode    == "manual"
        // v1 envelope is single-wrapped — no nested result.result
        !(response.result instanceof Map && response.result.containsKey("result"))

        when: "send setHumidityMode (mode=auto) — v1_humidifier mutator"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setHumidityMode",
            source: "APP",
            data  : [mode: "auto"]
        ], { resp -> /* closure */ })

        then: "canonical snapshot reflects mode=auto"
        state.fixtureSnapshots[expectedDni]?.mode == "auto"

        and: "response carries updated mode"
        driver.synthesizeStatusResponse(expectedDni, "Classic300S").result.mode == "auto"

        and: "no errors"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Test 10: v2_humidifier — LEH-S601S (Superior 6000S Humidifier)
    // -------------------------------------------------------------------------

    def "spawnFromFixture LEH-S601S creates Superior 6000S child + setHumidityMode updates workMode in canonical state"() {
        given:
        state.realParentDetected = false

        when: "spawn Superior 6000S child"
        driver.spawnFromFixture("LEH-S601S", "My Superior 6000S")

        then: "child created with correct metadata"
        def expectedDni = "VirtualVeSync-LEH-S601S-My-Superior-6000S"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit Superior 6000S Humidifier"
        childRegistry[expectedDni].getDataValue("deviceType") == "LEH-S601S-WUS"

        and: "v2_humidifier family default state seeded (powerSwitch=1, workMode=manual)"
        def snap = state.fixtureSnapshots[expectedDni]
        snap != null
        snap.powerSwitch == 1
        snap.workMode    == "manual"
        snap.virtualLevel == 3

        and: "synthesizeStatusResponse uses double-wrapped v2 envelope"
        def response = driver.synthesizeStatusResponse(expectedDni, "LEH-S601S")
        response.code == 0
        response.result?.code == 0
        response.result?.result?.workMode == "manual"

        when: "send setHumidityMode (workMode=autoPro) — v2_humidifier mutator"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setHumidityMode",
            source: "APP",
            data  : [workMode: "autoPro"]
        ], { resp -> /* closure */ })

        then: "canonical snapshot reflects workMode=autoPro"
        state.fixtureSnapshots[expectedDni]?.workMode == "autoPro"

        and: "double-wrapped response carries updated workMode"
        driver.synthesizeStatusResponse(expectedDni, "LEH-S601S").result.result.workMode == "autoPro"

        and: "no errors"
        testLog.errors.isEmpty()
    }

    // LEH-S601S drying simulator, matching the live captures (2026-12-13/14). setDryingMode has
    // three legitimate key-sets: {autoDryingSwitch} (Dry Mode: Power Off), {dryingLevel} (start),
    // {dryingLevel, exitDryState} (stop). Each must validate without a mismatch ERROR.
    def "LEH-S601S drying simulator: start, pause by mode / power-off, stop, and all three setDryingMode key-sets validate"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LEH-S601S", "Dryer")
        String dni = "VirtualVeSync-LEH-S601S-Dryer"
        def child = childRegistry[dni]
        testLog.reset()
        def send = { String method, Map data -> driver.sendBypassRequest(child, [method: method, source: "APP", data: data], { r -> }) }
        def dry = { -> state.fixtureSnapshots[dni].dryingMode }
        def power = { -> state.fixtureSnapshots[dni].powerSwitch }

        when: "Dry Mode: Power Off is turned off ({autoDryingSwitch})"
        send("setDryingMode", [autoDryingSwitch: 0])
        then:
        dry().autoDryingSwitch == 0

        when: "a 2-hour cycle starts from off ({dryingLevel})"
        send("setSwitch", [powerSwitch: 0, switchIdx: 0])
        send("setDryingMode", [dryingLevel: 1])
        then: "it runs and the unit powers itself on"
        dry().dryingState == 1
        dry().dryingRemain == 7200
        power() == 1

        when: "a mode write during the cycle"
        send("setHumidityMode", [workMode: "manual"])
        then: "the cycle pauses and the unit stays on"
        dry().dryingState == 2
        power() == 1

        when: "a 30-minute cycle starts, then the unit is powered on, then off"
        send("setDryingMode", [dryingLevel: 2])
        send("setSwitch", [powerSwitch: 1, switchIdx: 0])
        def afterOn = dry().dryingState
        send("setSwitch", [powerSwitch: 0, switchIdx: 0])
        then: "power-on leaves it running; power-off pauses it"
        afterOn == 1
        dry().dryingRemain == 1800
        dry().dryingState == 2
        power() == 0

        when: "a stop with no cycle running, unit on ({dryingLevel, exitDryState})"
        send("setSwitch", [powerSwitch: 1, switchIdx: 0])
        send("setDryingMode", [dryingLevel: 0, exitDryState: 1])
        then: "the unit turns off; the drying state is unchanged"
        power() == 0
        dry().dryingState == 2

        when: "a stop with a cycle running"
        send("setDryingMode", [dryingLevel: 1])
        send("setDryingMode", [dryingLevel: 0, exitDryState: 1])
        then: "the cycle pauses and the unit ends off"
        dry().dryingState == 2
        power() == 0

        and: "every key-set validated: no mismatch ERROR"
        testLog.errors.isEmpty()
    }

    def "state.injectInnerCode delivers the live drying-start refusal shape (result code 11017000 under top-level code 0)"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LEH-S601S", "Refuser")
        def child = childRegistry["VirtualVeSync-LEH-S601S-Refuser"]
        state.injectInnerCode = 11017000
        Map got = null

        when:
        driver.sendBypassRequest(child, [method: "setDryingMode", source: "APP", data: [dryingLevel: 2]], { r -> got = r.data as Map })

        then:
        got.code == 0
        got.result.code == 11017000
        state.injectInnerCode == null
    }

    // LEH-S601S Dry Mode: Water Shortage. The request body is a boolean (live-verified
    // 2026-12-20); the status reports a top-level 0/1 waterShortageDryingSwitch.
    def "a freshly spawned LEH-S601S reports waterShortageDryingSwitch 0 in its first status"() {
        given:
        state.realParentDetected = false

        when:
        driver.spawnFromFixture("LEH-S601S", "WaterSeed")
        String dni = "VirtualVeSync-LEH-S601S-WaterSeed"

        then:
        state.fixtureSnapshots[dni].waterShortageDryingSwitch == 0
        driver.synthesizeStatusResponse(dni, "LEH-S601S").result.result.waterShortageDryingSwitch == 0
    }

    @Unroll
    def "a freshly spawned #fixture has no waterShortageDryingSwitch (Superior 6000S only)"() {
        given:
        state.realParentDetected = false

        when:
        driver.spawnFromFixture(fixture, "NoWater")
        String dni = "VirtualVeSync-${fixture}-NoWater"

        then:
        state.fixtureSnapshots[dni] != null
        !state.fixtureSnapshots[dni].containsKey("waterShortageDryingSwitch")
        !driver.synthesizeStatusResponse(dni, fixture).result.result.containsKey("waterShortageDryingSwitch")

        where:
        fixture << ["LEH-B381S", "LUH-A603S-WUS", "LUH-M101S-WUS"]
    }

    @Unroll
    def "setWaterShortageDrying {waterShortageDryingSwitch: #sent} sets status #expected and validates"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LEH-S601S", "Water-${sent}")
        String dni = "VirtualVeSync-LEH-S601S-Water-${sent}"
        def child = childRegistry[dni]
        // start from the opposite value so the write is observable
        Map snap = new HashMap(state.fixtureSnapshots[dni])
        snap.waterShortageDryingSwitch = expected == 1 ? 0 : 1
        state.fixtureSnapshots = new HashMap(state.fixtureSnapshots) + [(dni): snap]
        testLog.reset()

        when:
        driver.sendBypassRequest(child, [method: "setWaterShortageDrying", source: "APP",
                                         data: [waterShortageDryingSwitch: sent]], { r -> })

        then: "the snapshot and the next status carry the 0/1 value"
        state.fixtureSnapshots[dni].waterShortageDryingSwitch == expected
        driver.synthesizeStatusResponse(dni, "LEH-S601S").result.result.waterShortageDryingSwitch == expected

        and: "the {waterShortageDryingSwitch} key-set validates: no mismatch ERROR"
        testLog.errors.isEmpty()

        where:
        sent  | expected
        true  | 1
        false | 0
    }

    def "setWaterShortageDrying with a wrong key-set logs a mismatch ERROR"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LEH-S601S", "WaterBadKeys")
        def child = childRegistry["VirtualVeSync-LEH-S601S-WaterBadKeys"]
        testLog.reset()

        when: "the 0|1 switch-style key used by other Superior settings is sent instead"
        driver.sendBypassRequest(child, [method: "setWaterShortageDrying", source: "APP",
                                         data: [autoDryingSwitch: 1]], { r -> })

        then:
        testLog.errors.any { it.contains("mismatch") && it.contains("setWaterShortageDrying") }
    }

    // -------------------------------------------------------------------------
    // Test 11: fan — LTF-F422S (Tower Fan)
    // -------------------------------------------------------------------------

    def "spawnFromFixture LTF-F422S creates Tower Fan child + setLevel updates manualSpeedLevel in canonical state"() {
        given:
        state.realParentDetected = false

        when: "spawn Tower Fan child"
        driver.spawnFromFixture("LTF-F422S", "My Tower Fan")

        then: "child created with correct metadata"
        def expectedDni = "VirtualVeSync-LTF-F422S-My-Tower-Fan"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit Tower Fan"
        childRegistry[expectedDni].getDataValue("deviceType") == "LTF-F422S-WUS"

        and: "fan family default state seeded (powerSwitch=1, workMode=normal, manualSpeedLevel=5)"
        def snap = state.fixtureSnapshots[expectedDni]
        snap != null
        snap.powerSwitch      == 1
        snap.workMode         == "normal"
        snap.manualSpeedLevel == 5

        and: "synthesizeStatusResponse uses single-wrapped fan envelope"
        def response = driver.synthesizeStatusResponse(expectedDni, "LTF-F422S")
        response.code == 0
        response.result != null
        response.result.powerSwitch == 1
        // fan is single-wrapped — no nested result.result
        !(response.result instanceof Map && response.result.containsKey("result"))

        when: "send setLevel (manualSpeedLevel=10) — fan mutator"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setLevel",
            source: "APP",
            data  : [levelIdx: 0, levelType: "wind", manualSpeedLevel: 10]
        ], { resp -> /* closure */ })

        then: "canonical snapshot reflects manualSpeedLevel=10"
        state.fixtureSnapshots[expectedDni]?.manualSpeedLevel == 10

        and: "response carries updated manualSpeedLevel"
        driver.synthesizeStatusResponse(expectedDni, "LTF-F422S").result.manualSpeedLevel == 10

        and: "no errors"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Test 11a: v2_humidifier nightlight — LEH-B381S (Sprout Humidifier) setLightStatus
    // Exercises the SproutNightlight setLightStatus op (supplied by pyvesync's canonical
    // LEH-B381S.yaml since pyvesync 3.5.1).
    // Verifies the key-set validates (no mismatch ERROR) and the nightLight sub-object
    // is present in the canned getHumidifierStatus response so a spawned child can read it.
    // -------------------------------------------------------------------------

    def "spawnFromFixture LEH-B381S creates Sprout child + setLightStatus updates nightLight sub-object in canonical state"() {
        given:
        state.realParentDetected = false

        when: "spawn Sprout Humidifier child"
        driver.spawnFromFixture("LEH-B381S", "My Sprout")

        then: "child created with correct metadata"
        def expectedDni = "VirtualVeSync-LEH-B381S-My-Sprout"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit Sprout Humidifier"
        childRegistry[expectedDni].getDataValue("deviceType") == "LEH-B381S-WUS"

        and: "v2_humidifier family default state seeded with nightLight ON sub-object"
        def snap = state.fixtureSnapshots[expectedDni]
        snap != null
        snap.powerSwitch == 1
        snap.nightLight != null
        snap.nightLight.nightLightSwitch == 1
        snap.nightLight.brightness == 80
        snap.nightLight.colorTemperature == 3000

        and: "double-wrapped v2 response carries the nightLight sub-object"
        def response = driver.synthesizeStatusResponse(expectedDni, "LEH-B381S")
        response.code == 0
        response.result?.code == 0
        response.result?.result?.nightLight?.nightLightSwitch == 1
        response.result?.result?.nightLight?.brightness == 80

        when: "send setLightStatus turning nightlight off with new brightness/colorTemp"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setLightStatus",
            source: "APP",
            data  : [brightness: 50, colorTemperature: 2500, nightLightSwitch: 0]
        ], { resp -> /* closure */ })

        then: "key-set validates — no mismatch ERROR"
        testLog.errors.isEmpty()

        and: "canonical snapshot reflects the write"
        state.fixtureSnapshots[expectedDni]?.nightLight?.nightLightSwitch == 0
        state.fixtureSnapshots[expectedDni]?.nightLight?.brightness == 50
        state.fixtureSnapshots[expectedDni]?.nightLight?.colorTemperature == 2500

        and: "double-wrapped response carries the updated nightLight sub-object"
        def after = driver.synthesizeStatusResponse(expectedDni, "LEH-B381S")
        after.result.result.nightLight.nightLightSwitch == 0
        after.result.result.nightLight.brightness == 50
    }

    // -------------------------------------------------------------------------
    // Test 11b: v1_humidifier RGB nightlight — LUH-O451S-WEU (OasisMist 450S EU variant)
    // Exercises the RGB-nightlight setLightStatus op (supplied by pyvesync's canonical
    // LUH-O451S-WEU.yaml set_rgb_nightlight since pyvesync 3.5.0).
    // The WEU fixture maps to deviceType LUH-O451S-WEU so the driver's runtime RGB gate
    // engages on a real hub; here we verify the parent-side key-set validation + the
    // rgbNightLight sub-object in the canned getHumidifierStatus response.
    // -------------------------------------------------------------------------

    def "spawnFromFixture LUH-O451S-WEU creates 450S child + setLightStatus updates rgbNightLight sub-object in canonical state"() {
        given:
        state.realParentDetected = false

        when: "spawn OasisMist 450S WEU child"
        driver.spawnFromFixture("LUH-O451S-WEU", "My 450S WEU")

        then: "child created with correct metadata + WEU deviceType (passes the driver's RGB gate)"
        def expectedDni = "VirtualVeSync-LUH-O451S-WEU-My-450S-WEU"
        childRegistry.containsKey(expectedDni)
        childRegistry[expectedDni].name == "Levoit OasisMist 450S Humidifier"
        childRegistry[expectedDni].getDataValue("deviceType") == "LUH-O451S-WEU"

        and: "v1_humidifier family default state seeded with rgbNightLight ON sub-object"
        def snap = state.fixtureSnapshots[expectedDni]
        snap != null
        snap.enabled == true
        snap.rgbNightLight != null
        snap.rgbNightLight.action == "on"
        snap.rgbNightLight.brightness == 80
        snap.rgbNightLight.red == 255

        and: "single-wrapped v1 response carries the rgbNightLight sub-object"
        def response = driver.synthesizeStatusResponse(expectedDni, "LUH-O451S-WEU")
        response.code == 0
        response.result?.rgbNightLight?.action == "on"
        response.result?.rgbNightLight?.red == 255
        // v1 envelope is single-wrapped — no nested result.result
        !(response.result instanceof Map && response.result.containsKey("result"))

        when: "send setLightStatus setting a green color at brightness 60"
        testLog.reset()
        def child = childRegistry[expectedDni]
        driver.sendBypassRequest(child, [
            method: "setLightStatus",
            source: "APP",
            data  : [action: "on", brightness: 60, red: 0, green: 255, blue: 0,
                     colorMode: "color", speed: 0, colorSliderLocation: 50]
        ], { resp -> /* closure */ })

        then: "key-set validates (all 8 keys) — no mismatch ERROR"
        testLog.errors.isEmpty()

        and: "canonical snapshot reflects the write"
        state.fixtureSnapshots[expectedDni]?.rgbNightLight?.red == 0
        state.fixtureSnapshots[expectedDni]?.rgbNightLight?.green == 255
        state.fixtureSnapshots[expectedDni]?.rgbNightLight?.brightness == 60

        and: "single-wrapped response carries the updated rgbNightLight sub-object"
        def after = driver.synthesizeStatusResponse(expectedDni, "LUH-O451S-WEU")
        after.result.rgbNightLight.green == 255
        after.result.rgbNightLight.brightness == 60
    }

    // -------------------------------------------------------------------------
    // Test 12: canonicalDefaultState for unknown fixture returns empty map
    // (defensive guard — updateCanonicalState also logs WARN on unknown family)
    // -------------------------------------------------------------------------

    def "spawnFromFixture with unknown fixture logs ERROR and creates no child"() {
        given:
        state.realParentDetected = false

        when:
        driver.spawnFromFixture("NoSuchFixture", "ShouldFail")

        then: "no child created"
        childRegistry.isEmpty()

        and: "ERROR logged mentioning unknown fixture"
        testLog.errors.any { it.contains("Unknown fixture") && it.contains("NoSuchFixture") }
    }

    // -------------------------------------------------------------------------
    // Tests 13 & 14: fan mode-setter round-trips (driver-side extensions absent
    // from pyvesync's upstream YAML; reachable through FIXTURE_OPS via
    // virtual_parent_extensions.json). Regression guard for the toggle-vs-brightness split fix.
    // Both cases share an identical assertion shape — snapshot.workMode mutated,
    // synthesizeStatusResponse carries it in the single-wrapped fan envelope,
    // no ERROR, DEBUG "Payload validated" naming the method — and vary only in
    // (fixture, label, method, workMode), so they collapse into one @Unroll.
    // -------------------------------------------------------------------------

    @Unroll
    def "sendBypassRequest #method on #fixture updates workMode and logs DEBUG not ERROR"() {
        given: "fan child spawned"
        state.realParentDetected = false
        driver.spawnFromFixture(fixture, label)
        String dni = "VirtualVeSync-${fixture}-${label}"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send the fan-mode setter — extension method added in virtual_parent_extensions.json"
        driver.sendBypassRequest(child, [
            method: method,
            source: "APP",
            data  : [workMode: workMode]
        ], { resp -> /* closure */ })

        then: "canonical snapshot reflects the new workMode"
        state.fixtureSnapshots[dni]?.workMode == workMode

        and: "synthesizeStatusResponse carries updated workMode in fan envelope"
        def response = driver.synthesizeStatusResponse(dni, fixture)
        response.result.workMode == workMode

        and: "no ERROR logged (method is now found in FIXTURE_OPS)"
        testLog.errors.isEmpty()

        and: "DEBUG logged confirming payload validated"
        testLog.debugs.any { it.contains("Payload validated") && it.contains(method) }

        where:
        fixture     | label             | method            | workMode
        "LTF-F422S" | "FanModeTest"     | "setTowerFanMode" | "sleep"
        "LPF-R423S" | "PedestalModeTest"| "setFanMode"      | "auto"
    }

    // -------------------------------------------------------------------------
    // Multi-variant payload validation: setOscillationStatus on the Pedestal Fan
    // sends FOUR distinct legitimate key-sets depending on the caller
    // (setHorizontalOscillation / setVerticalOscillation / setHorizontalRange /
    // setVerticalRange). FIXTURE_OPS therefore carries dataKeyVariants (a list of
    // allowed key-Sets) for this op rather than a single union dataKeys Set.
    //
    // Regression guard for the strict union-exact-match bug: the old validator
    // compared ourKeys against the 7-key UNION as a single Set, so EVERY one of
    // the four real variants mismatched and ERRORed — the harness never actually
    // validated this op and silently masked any genuine payload regression.
    //
    // If someone reverts fixtureKeyVariants / the validator back to strict
    // exact-match against the union Set, the "validates cleanly" cases below go
    // RED (they would log the mismatch ERROR and lack the "Payload validated"
    // DEBUG), and the wrong-key cases would still pass — proving the guard's
    // direction.
    // -------------------------------------------------------------------------

    @Unroll
    def "sendBypassRequest setOscillationStatus variant '#variantName' validates cleanly (no mismatch ERROR)"() {
        given: "Pedestal Fan child spawned"
        state.realParentDetected = false
        driver.spawnFromFixture("LPF-R423S", "PedestalOsc-${variantName}")
        String dni = "VirtualVeSync-LPF-R423S-PedestalOsc-${variantName}"
        def child = childRegistry[dni]
        settings.debugOutput = true
        testLog.reset()

        when: "send setOscillationStatus with one of the four legitimate Pedestal payload variants"
        driver.sendBypassRequest(child, [
            method: "setOscillationStatus",
            source: "APP",
            data  : data
        ], { resp -> /* no-op closure */ })

        then: "no key-mismatch ERROR logged for this legitimate variant"
        !testLog.errors.any { it.contains("mismatch") }

        and: "DEBUG confirms the payload validated against a key-set variant"
        testLog.debugs.any { it.contains("Payload validated") && it.contains("setOscillationStatus") }

        where:
        variantName | data
        "H-toggle"  | [horizontalOscillationState: 1, actType: "default"]
        "V-toggle"  | [verticalOscillationState: 1, actType: "default"]
        "H-range"   | [horizontalOscillationState: 1, actType: "default", left: 30, right: 30]
        "V-range"   | [verticalOscillationState: 1, actType: "default", top: 30, bottom: 30]
    }

    def "sendBypassRequest setOscillationStatus with a bogus extra key still logs mismatch ERROR"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LPF-R423S", "PedestalOscBogus")
        String dni = "VirtualVeSync-LPF-R423S-PedestalOscBogus"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send a variant-shaped payload plus an unexpected key"
        driver.sendBypassRequest(child, [
            method: "setOscillationStatus",
            source: "APP",
            data  : [horizontalOscillationState: 1, actType: "default", bogusKey: 99]
        ], { resp -> /* closure */ })

        then: "no variant matches → mismatch ERROR logged naming the method"
        testLog.errors.any { it.contains("mismatch") && it.contains("setOscillationStatus") }
    }

    def "sendBypassRequest setOscillationStatus with an illegal cross-axis combo still logs mismatch ERROR"() {
        given:
        state.realParentDetected = false
        driver.spawnFromFixture("LPF-R423S", "PedestalOscCross")
        String dni = "VirtualVeSync-LPF-R423S-PedestalOscCross"
        def child = childRegistry[dni]
        testLog.reset()

        when: "send horizontal state with vertical-range top/bottom keys — a combo no real caller sends"
        // [horizontalOscillationState, actType, top, bottom] matches none of the four
        // legitimate variants: H-toggle is [horizontalOscillationState, actType],
        // H-range is [horizontalOscillationState, actType, left, right], and the
        // top/bottom keys only ever accompany verticalOscillationState. The fix must
        // reject this plausible-but-illegal cross-axis combination.
        driver.sendBypassRequest(child, [
            method: "setOscillationStatus",
            source: "APP",
            data  : [horizontalOscillationState: 1, actType: "default", top: 30, bottom: 30]
        ], { resp -> /* closure */ })

        then: "illegal combo matches no variant → mismatch ERROR logged"
        testLog.errors.any { it.contains("mismatch") && it.contains("setOscillationStatus") }
    }
}
