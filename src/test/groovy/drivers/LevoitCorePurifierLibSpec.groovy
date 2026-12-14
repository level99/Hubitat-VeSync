package drivers

import spock.lang.Unroll
import spock.lang.Shared
import support.HubitatSpec

/**
 * Unit tests for LevoitCorePurifierLib.groovy + LevoitCoreAQPurifierLib.groovy.
 *
 * Loaded through LevoitCore400S.groovy — an AQ-capable 4-band driver that
 * includes both LevoitCorePurifier (Group 1 shared methods incl. handleEvent) AND
 * LevoitCoreAQPurifier (update() + update(status, nightLight) plus the auto-mode
 * commands + AQI/filter parsing relocated in Phase 2b-cleanup). HubitatSpec.loadDriverClass()
 * resolves all four #include directives, inlining the library bodies before
 * compiling.
 *
 * Empirical baseline established BEFORE Phase 2c parameterizes the per-driver
 * speed-mapping hooks (mapSpeedToInteger / mapIntegerStringToSpeed /
 * mapIntegerToSpeed). Phase 2c migrations must not regress these tests.
 *
 * Covers (judgment-driven scope; per-driver specs cover the rest):
 *
 * Group 1 lifecycle (Phase 2a-extracted):
 *   on()                 — re-entrance guard via state.turningOn
 *   off()                — re-entrance guard via state.turningOff
 *   updated()            — state-clear + BP16 debug-watchdog wiring
 *   setLevel(value, dur) — 2-arg overload delegates to per-driver 1-arg
 *
 * Group 1 dispatch-to-host helpers (load-bearing for Phase 2c):
 *   toggle()             — resolves the switch direction (BP30 power-on intent gate, else
 *                          currentValue("switch")) + dispatches on/off
 *   handleSpeed(speed)   — calls host's mapSpeedToInteger; sendBypassRequest
 *   handleMode(mode)     — sends setPurifierMode with raw mode string
 *   handlePower(on)      — sends setSwitch with enabled bool
 *
 * AQ-group setAutoMode (relocated to LevoitCoreAQPurifier in Phase 2b-cleanup):
 *   setAutoMode(mode)               — 1-arg form reuses state.room_size
 *   setAutoMode(mode, roomSize)     — 2-arg form, mode-aware handler dispatch
 *   setAutoMode no-200S-guard       — guard dropped; 200S can no longer reach this method
 *
 * AQ Group update() + update(status, nightLight) (Phase 2b-extracted):
 *   update() 0-arg       — bypassV2 envelope + dispatch to 2-arg
 *   update() null-status — logs error + recordError
 *   update(status, nl)   — emits switch/mode/speed/filter events
 *   update(status, nl)   — emits AQ fields (pm25, airQualityIndex)
 *   update(status, nl)   — auto mode state-machine
 *   update(status, nl)   — nightLight parameter is intentionally unused
 */
class LevoitCorePurifierLibSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        // Core 400S includes all four libs (Diagnostics, ChildBase,
        // CorePurifier, CoreAQPurifier) and exercises both Group 1 and AQ
        // Group code paths. Picking 400S also means we get the 4-band
        // mapSpeedToInteger / mapIntegerToSpeed host hooks (low/medium/high/max).
        "Drivers/Levoit/LevoitCore400S.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: true, debugOutput: false]
    }

    // Parsing a driver + its libraries via GroovyClassLoader is ~1.4s; the 3-band /
    // no-auto helpers below are called from dozens of feature methods, so the parsed
    // CLASS is memoized once per spec (@Shared) and only a fresh INSTANCE is made per
    // call (state isolation is per-instance, not per-parse). Without this the two
    // helpers re-parsed on every call and dominated the whole suite's execution time.
    @Shared Class band3DriverClass
    @Shared Class noAutoDriverClass

    // -------------------------------------------------------------------------
    // Group 1: on() re-entrance guard (Phase 2a)
    // -------------------------------------------------------------------------

    def "on() sets state.turningOn while dispatching and clears it in finally"() {
        given: "device is off; state has no speed/mode (forces update() fallback)"
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        state.remove("speed")
        state.remove("mode")

        when:
        driver.on()

        then: "handlePower(true) was sent as setSwitch enabled=true"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req?.data?.enabled == true

        and: "state.turningOn was cleared by the finally block"
        state.turningOn == null

        and: "switch event was emitted via handleEvent"
        testDevice.events.any { it.name == "switch" && it.value == "on" }
    }

    def "on() skips body when state.turningOn is already set (re-entrance guard)"() {
        given: "state.turningOn is set — simulating recursive entry"
        state.turningOn = true
        testDevice.events.add([name: "switch", value: "off"])

        when:
        driver.on()

        then: "no setSwitch request was sent — body skipped"
        !testParent.allRequests.any { it.method == "setSwitch" }

        and: "state.turningOn is still true (not cleared — we didn't enter the try/finally)"
        state.turningOn == true
    }

    def "on() with state.speed set re-uses last speed instead of defaulting to low"() {
        given: "state.speed is 'high' from a prior session"
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        state.speed = "high"
        state.mode = "manual"

        when:
        driver.on()

        then: "the speed command sent was for 'high' (level 3 per Core 400S 4-band mapping)"
        def speedReq = testParent.allRequests.find { it.method == "setLevel" }
        speedReq?.data?.level == 3
    }

    // -------------------------------------------------------------------------
    // Group 1: off() re-entrance guard (Phase 2a)
    // -------------------------------------------------------------------------

    def "off() sets state.turningOff while dispatching and clears it in finally"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.remove("turningOff")

        when:
        driver.off()

        then: "handlePower(false) was sent as setSwitch enabled=false"
        def req = testParent.allRequests.find { it.method == "setSwitch" }
        req?.data?.enabled == false

        and: "state.turningOff was cleared by finally"
        state.turningOff == null

        and: "switch + speed events emitted: switch=off, speed=off"
        testDevice.events.any { it.name == "switch" && it.value == "off" }
        testDevice.events.any { it.name == "speed" && it.value == "off" }
    }

    def "off() skips body when state.turningOff is already set (re-entrance guard)"() {
        given:
        state.turningOff = true
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.off()

        then: "no setSwitch request was sent"
        !testParent.allRequests.any { it.method == "setSwitch" }

        and: "state.turningOff still set"
        state.turningOff == true
    }

    def "off() emits speed:off in addition to switch:off (capability parity)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.remove("turningOff")

        when:
        driver.off()

        then: "the speed=off event is the D2 fix — dashboards see speed go to off on power-down"
        testDevice.events.any { it.name == "speed" && it.value == "off" }
    }

    // -------------------------------------------------------------------------
    // Group 1: updated() lifecycle + BP16 wiring (Phase 2a)
    // -------------------------------------------------------------------------

    def "updated() clears state and (re)initializes"() {
        given: "stale state from prior session"
        state.foo = "bar"
        state.bedded = "down"

        when:
        driver.updated()

        then: "state is cleared (note: state.clear() runs INSIDE updated() before runIn)"
        state.foo == null
        state.bedded == null
    }

    def "updated() with debugOutput=true sets state.debugEnabledAt to now()"() {
        given:
        settings.debugOutput = true
        state.remove("debugEnabledAt")

        when:
        driver.updated()

        then: "BP16 wiring stamped state.debugEnabledAt with current epoch"
        state.debugEnabledAt == 1745000000000L
    }

    def "updated() with debugOutput=false removes state.debugEnabledAt"() {
        given:
        settings.debugOutput = false
        state.debugEnabledAt = 1745000000000L - (5L * 60 * 1000)

        when:
        driver.updated()

        then: "stale debugEnabledAt removed"
        state.debugEnabledAt == null
    }

    // -------------------------------------------------------------------------
    // Group 1: setLevel(value, duration) 2-arg overload (Phase 2a)
    // -------------------------------------------------------------------------

    def "setLevel(value, duration) 2-arg overload delegates to 1-arg setLevel"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "Hubitat dashboard / Rule Machine calls setLevel(75, 30) — duration ignored"
        driver.setLevel(75, 30)

        then: "75% maps to Core 400S 4-band: pct >= 75 → speed 4 (max); duration silently dropped"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req != null
        req.data.level == 4
    }

    // -------------------------------------------------------------------------
    // Group 1: toggle() — resolves switch direction (BP30 intent gate / currentValue) + dispatches
    // -------------------------------------------------------------------------

    def "toggle() when switch is on dispatches to off()"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.toggle()

        then: "setSwitch enabled=false sent (off() path)"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == false }
    }

    def "toggle() when switch is off dispatches to on()"() {
        given:
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")

        when:
        driver.toggle()

        then: "setSwitch enabled=true sent (on() path)"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == true }
    }

    // WI-1: toggle() must decide direction from the freshest available state, never the
    // request-cached device.currentValue("switch"). The canonical bug: a 1st tap from off calls
    // on() (opening the BP30 power-on window); the switch attribute is still async-stale "off"; a
    // 2nd rapid tap read that stale "off" via currentValue and called on() AGAIN, which the storm
    // window then swallowed — leaving the device stuck ON when the 2nd tap meant OFF. The fix
    // treats an in-flight power-on intent (state.turningOn / state.powerOnPending) as "on" so the
    // 2nd tap turns the device off.
    // NON-VACUITY: reverting to `device.currentValue("switch")` makes the read return the stale
    // "off"; on() is then re-invoked and the open storm window suppresses it, so NO power-off is
    // issued — the first assertion goes RED.
    def "toggle() with an in-flight power-on (BP30 window open) turns OFF, not a swallowed 2nd on (WI-1)"() {
        given: "a power-on is in flight (window open) while the switch attribute still reads stale 'off'"
        testDevice.events.add([name: "switch", value: "off"])
        state.powerOnPending = true
        state.powerOnWindowAt = 1745000000000L   // now() in-harness -> window is open
        state.remove("turningOn")
        state.remove("turningOff")
        testParent.allRequests.clear()

        when: "a 2nd rapid tap arrives"
        driver.toggle()

        then: "toggle resolves the direction from the pending intent and issues a power-OFF"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == false }

        and: "no redundant power-ON is issued (the cached-read bug would call on(), swallowed by the window -> stuck on)"
        !testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == true }
    }

    def "toggle() ignores a STALE powerOnPending (window elapsed) and toggles from the real switch state (WI-1)"() {
        given: "powerOnPending is left true but its window opened longer ago than POWER_ON_WINDOW_MS"
        // Repro: the clearPowerOnWindow timer was lost (async boundary) or the hub rebooted mid-window
        // (Core has no Initialize capability to clear persisted state); the device was then turned OFF
        // externally, which never clears the flag. The switch attribute now correctly reads 'off'.
        testDevice.events.add([name: "switch", value: "off"])
        state.powerOnPending = true
        state.powerOnWindowAt = 1745000000000L - 5000L   // opened 5s ago — stale (> POWER_ON_WINDOW_MS = 4000ms)
        state.remove("turningOn")
        state.remove("turningOff")
        testParent.allRequests.clear()

        when: "the user taps toggle intending ON"
        driver.toggle()

        then: "the stale pending is disregarded (bounded like beginPowerOnWindow) -> direction from switch='off' -> power-ON"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == true }

        and: "no wrong-direction power-OFF is issued (the unbounded gate would have read 'on' and called off())"
        !testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == false }
    }

    // toggle() reads state.lastSwitchSet first, like every other family: on()/off() set it on a
    // successful write, so a 2nd quick tap sees the 1st tap's result even when
    // device.currentValue("switch") still returns the previous value.
    def "two quick toggles from ON with a stale switch read end ON (off, then on)"() {
        given: "the device is on"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        state.remove("turningOn"); state.remove("turningOff")
        testParent.allRequests.clear()

        when: "tap 1 turns it off, but the switch attribute read still returns the old 'on'; then tap 2"
        driver.toggle()
        testDevice.events.add([name: "switch", value: "on"])   // stale read before the event lands
        driver.toggle()

        then: "tap 1 sent power off and tap 2 sent power on, in that order"
        def power = testParent.allRequests.findAll { it.method == "setSwitch" }*.data*.enabled
        power == [false, true]
    }

    def "on() and off() record lastSwitchSet on a successful write only"() {
        given: "a known mode and speed, so on() re-asserts them rather than polling"
        state.remove("turningOn"); state.remove("turningOff")
        state.mode = "manual"; state.speed = "low"
        testDevice.events.add([name: "switch", value: "off"])
        if (fail) testParent.requestResponses = [support.TestParent.innerErrorResponse()]

        when:
        if (command == "on") driver.on() else driver.off()

        then:
        state.lastSwitchSet == expected

        where:
        command | fail  | expected
        "on"    | false | "on"
        "off"   | false | "off"
        "on"    | true  | null
        "off"   | true  | null
    }

    def "a poll syncs lastSwitchSet, so toggle follows a power change made outside Hubitat (RULE54)"() {
        given: "Hubitat last turned it on; the poll then reports it off (turned off in the VeSync app)"
        state.lastSwitchSet = "on"
        def status = loadYamlFixture("Core400S.yaml").responses.device_on_manual_speed2 as Map
        def offStatus = [result: (status.result as Map) + [enabled: false]]
        driver.update(offStatus, null)
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.toggle()

        then:
        state.lastSwitchSet == "on"
        testParent.allRequests.findAll { it.method == "setSwitch" }*.data*.enabled == [true]
    }

    // -------------------------------------------------------------------------
    // setLevel / setMode / setSpeed dedup consistency (BP30 Layer 3)
    // -------------------------------------------------------------------------

    private List<Integer> speedWrites() {
        testParent.allRequests.findAll { it.method == "setLevel" }*.data*.level
    }

    def "setLevel within the dedup window still writes the speed when a poll has overwritten state.mode"() {
        given: "on, manual; setLevel(60) wrote manual + high"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        driver.setLevel(60)
        assert speedWrites() == [3]

        and: "a poll inside the window reports the device's previous mode"
        state.mode = "auto"
        testParent.allRequests.clear()

        when: "setLevel(30): its manual write is a storm duplicate of the one just sent"
        driver.setLevel(30)

        then: "the speed for 30% (band 2) is still written and the level reported"
        speedWrites() == [2]
        lastEventValue("level") == 30
    }

    def "setLevel(60) -> setMode('sleep') -> setLevel(55) re-asserts the speed after the mode change"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        testParent.allRequests.clear()

        when:
        driver.setLevel(60)
        driver.setMode("sleep")
        driver.setLevel(55)

        then: "both level commands wrote speed 3 (high); the second is not a 'duplicate' of the first"
        speedWrites() == [3, 3]
        lastEventValue("level") == 55
    }

    def "setLevel(60) -> setAutoMode('default') -> setLevel(55) re-asserts manual mode and the speed"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        testParent.allRequests.clear()

        when:
        driver.setLevel(60)
        driver.setAutoMode("default")
        driver.setLevel(55)

        then:
        speedWrites() == [3, 3]
        testParent.allRequests.findAll { it.method == "setPurifierMode" }*.data*.mode == ["manual", "auto", "manual"]
    }

    def "consecutive same-band level commands still coalesce to one speed write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        testParent.allRequests.clear()

        when:
        driver.setLevel(60)
        driver.setLevel(55)

        then: "one manual write and one speed write; the level event follows the latest command"
        speedWrites() == [3]
        testParent.allRequests.findAll { it.method == "setPurifierMode" }.size() == 1
        lastEventValue("level") == 55
    }

    def "setMode returns true for a storm duplicate and false for a refusal"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        def first = driver.setMode("sleep")
        def dup = driver.setMode("sleep")
        testParent.requestResponses = [support.TestParent.innerErrorResponse()]
        def refused = driver.setMode("auto")

        then:
        first == true
        dup == true
        refused == false
        testParent.allRequests.findAll { it.method == "setPurifierMode" }*.data*.mode == ["sleep", "auto"]
    }

    def "setLevel stops when its manual mode write is refused"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        testParent.requestResponses = [support.TestParent.innerErrorResponse()]

        when:
        driver.setLevel(60)

        then:
        speedWrites().isEmpty()
        lastEventValue("level") == null
    }

    // After setSpeed("auto"), state.speed holds "auto", which is not a manual speed: a manual mode
    // write must not keep the "speed" slot on it, or a setSpeed("auto") right after is dropped.
    def "setSpeed('auto') -> setMode('manual') -> setSpeed('auto') sends the second auto write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"; state.speed = "low"
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.setSpeed("auto")
        driver.setMode("manual")
        driver.setSpeed("auto")

        then:
        testParent.allRequests.findAll { it.method == "setPurifierMode" }*.data*.mode == ["auto", "manual", "auto"]
        lastEventValue("mode") == "auto"
    }

    // setSpeed's recovery branch (state.mode not manual/sleep, e.g. auto) writes manual mode
    // directly (handleMode, bypassing setMode's dedup). It aligns the "mode" slot, so a setMode
    // back to auto right after is a change, not a duplicate of the first.
    def "setMode('auto') -> setSpeed('low') -> setMode('auto') sends all three mode writes"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.speed = "low"
        state.remove("turningOn")
        testParent.allRequests.clear()

        when:
        driver.setMode("auto")
        driver.setSpeed("low")
        driver.setMode("auto")

        then:
        testParent.allRequests.findAll { it.method == "setPurifierMode" }*.data*.mode == ["auto", "manual", "auto"]
        speedWrites() == [1]
        lastEventValue("mode") == "auto"
    }

    // -------------------------------------------------------------------------
    // WI-3: Core NO-ON setters detect device-off inner rejections (BP29)
    //
    // checkHttpResponse() inspected HTTP status only, so a device-off inner code (11005000)
    // arriving as HTTP 200 was treated as SUCCESS — the setter emitted the attribute and logged
    // success for a write the device actually rejected. The NO-ON setters now use httpOk() +
    // reportWriteFailure(), matching the blessed Vital pattern: device-off -> one WARN, no ERROR,
    // and NO attribute emit.
    // NON-VACUITY: reverting setChildLock to the checkHttpResponse form makes the HTTP-200
    // device-off response read as success -> childLock='on' IS emitted and no WARN fires -> both
    // the no-emit and the WARN assertions go RED.
    // -------------------------------------------------------------------------

    private Map deviceOffResponse() {
        // HTTP 200 + inner result.code == BYPASS_DEVICE_IS_OFF (11005000)
        return [status: 200, data: [code: 0, result: [code: 11005000, result: [:], traceId: "t"], traceId: "t"]]
    }

    def "setChildLock device-off rejection (inner 11005000) does NOT emit childLock and WARNs, not ERRORs (WI-3 BP29)"() {
        given: "childLock currently off; the cloud will reject with BYPASS_DEVICE_IS_OFF"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "childLock", value: "off"])
        testParent.cannedResponse = deviceOffResponse()
        testParent.allRequests.clear()

        when:
        driver.setChildLock("on")

        then: "the write was attempted"
        testParent.allRequests.any { it.method == "setChildLock" }

        and: "no childLock='on' event emitted — a device-off rejection is NOT a success"
        !testDevice.events.any { it.name == "childLock" && it.value == "on" }

        and: "exactly the BP29 device-off signalling: one WARN, no ERROR"
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "setChildLock success still emits childLock and logs info (WI-3 happy path unchanged)"() {
        given: "childLock off; default OK response"
        settings.descriptionTextEnable = true
        testDevice.events.add([name: "childLock", value: "off"])
        testParent.allRequests.clear()

        when:
        driver.setChildLock("on")

        then: "the attribute is emitted on a genuine success"
        testDevice.events.any { it.name == "childLock" && it.value == "on" }
        testLog.errors.isEmpty()
    }

    // Per-site device-off regression guards for the OTHER 4 migrated NO-ON setters (handleDisplayOn,
    // setTimer, cancelTimer, resetFilter) — the whole point of the WI-3 migration was that
    // checkHttpResponse (HTTP-status-only) treated a device-off inner rejection (11005000, arriving
    // as HTTP 200) as SUCCESS. Each pair proves: (device-off) NO state/attribute change + one WARN
    // "device is off" + no ERROR; (success) the state/attribute change fires + no ERROR.
    // NON-VACUITY: each device-off test goes RED if its setter is reverted to the checkHttpResponse
    // form — HTTP 200 would then read as success, so the emit/state-change would happen and no WARN
    // would fire.

    def "handleDisplayOn device-off rejection does NOT emit display and WARNs, not ERRORs (WI-3 BP29)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.cannedResponse = deviceOffResponse()
        testParent.allRequests.clear()

        when:
        driver.handleDisplayOn("on")

        then: "the setDisplay write was attempted"
        testParent.allRequests.any { it.method == "setDisplay" }

        and: "no display event emitted — device-off is not a success"
        !testDevice.events.any { it.name == "display" }

        and: "one WARN (device off), no ERROR"
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "handleDisplayOn success emits display and logs info (WI-3 happy path)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.allRequests.clear()

        when:
        driver.handleDisplayOn("on")

        then:
        testDevice.events.any { it.name == "display" && it.value == "on" }
        testLog.errors.isEmpty()
    }

    def "setTimer device-off rejection does NOT set state.timerId and WARNs, not ERRORs (WI-3 BP29)"() {
        given:
        settings.descriptionTextEnable = true
        state.remove("timerId")
        testParent.cannedResponse = deviceOffResponse()
        testParent.allRequests.clear()

        when:
        driver.setTimer(300)

        then: "the addTimer write was attempted"
        testParent.allRequests.any { it.method == "addTimer" }

        and: "state.timerId was NOT set — device-off is not a success"
        state.timerId == null

        and: "one WARN (device off), no ERROR"
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "setTimer success sets state.timerId and logs info (WI-3 happy path)"() {
        given: "success envelope carrying a timer id at data.result.id (Core single-wrap shape)"
        settings.descriptionTextEnable = true
        state.remove("timerId")
        testParent.cannedResponse = [status: 200, data: [code: 0, result: [code: 0, id: 42, result: [:], traceId: "t"], traceId: "t"]]
        testParent.allRequests.clear()

        when:
        driver.setTimer(300)

        then:
        state.timerId == 42
        testLog.errors.isEmpty()
    }

    def "cancelTimer device-off rejection retains state.timerId and WARNs, not ERRORs (WI-3 BP29)"() {
        given: "an active timer to cancel"
        settings.descriptionTextEnable = true
        state.timerId = 99
        testParent.cannedResponse = deviceOffResponse()
        testParent.allRequests.clear()

        when:
        driver.cancelTimer()

        then: "the delTimer write was attempted"
        testParent.allRequests.any { it.method == "delTimer" }

        and: "state.timerId is retained — device-off is not a success"
        state.timerId == 99

        and: "one WARN (device off), no ERROR"
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "cancelTimer success removes state.timerId (WI-3 happy path)"() {
        given:
        settings.descriptionTextEnable = true
        state.timerId = 99
        testParent.allRequests.clear()

        when:
        driver.cancelTimer()

        then:
        state.timerId == null
        testLog.errors.isEmpty()
    }

    def "resetFilter device-off rejection does NOT log success and WARNs, not ERRORs (WI-3 BP29)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.cannedResponse = deviceOffResponse()
        testParent.allRequests.clear()

        when:
        driver.resetFilter()

        then: "the resetFilter write was attempted"
        testParent.allRequests.any { it.method == "resetFilter" }

        and: "no success info logged — device-off is not a success"
        !testLog.infos.any { it.contains("Filter life reset") }

        and: "one WARN (device off), no ERROR"
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "resetFilter success logs 'Filter life reset' (WI-3 happy path)"() {
        given:
        settings.descriptionTextEnable = true
        testParent.allRequests.clear()

        when:
        driver.resetFilter()

        then:
        testLog.infos.any { it.contains("Filter life reset") }
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // Group 1: handleSpeed → host's mapSpeedToInteger (dispatch-to-host hook)
    // -------------------------------------------------------------------------

    def "handleSpeed('medium') calls host mapSpeedToInteger and sends Core-line setLevel payload"() {
        when:
        driver.handleSpeed("medium")

        then: "Core 400S's mapSpeedToInteger('medium') returns 2; sent as data.level"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == 2
        req?.data?.id == 0
        req?.data?.type == "wind"
    }

    def "handleSpeed('max') uses Core 400S 4-band mapSpeedToInteger returning 4"() {
        when:
        driver.handleSpeed("max")

        then:
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == 4
    }

    def "handleMode('auto') sends setPurifierMode with mode:'auto'"() {
        when:
        driver.handleMode("auto")

        then:
        def req = testParent.allRequests.find { it.method == "setPurifierMode" }
        req?.data?.mode == "auto"
    }

    // -------------------------------------------------------------------------
    // setAutoMode — 1-arg + 2-arg (LevoitCoreAQPurifier; AQ trio only)
    // -------------------------------------------------------------------------

    def "setAutoMode(mode) 1-arg form re-uses state.room_size as fallback"() {
        given: "device has a previously-set room_size (300 sq ft)"
        state.room_size = 300

        when:
        driver.setAutoMode("efficient")

        then: "setAutoPreference call includes the re-used 300 sq ft + mode:'efficient'"
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req?.data?.type == "efficient"
        req?.data?.room_size == 300
    }

    def "setAutoMode(mode) 1-arg form falls back to 800 sq ft when state.room_size is null"() {
        given: "no prior room_size stored (pyvesync canonical default = 800)"
        state.remove("room_size")

        when:
        driver.setAutoMode("efficient")

        then:
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req?.data?.room_size == 800
    }

    def "setAutoMode('efficient', size) routes to 2-arg handleAutoMode (mode + size)"() {
        when:
        driver.setAutoMode("efficient", 500)

        then: "setAutoPreference includes both type and room_size"
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req?.data?.type == "efficient"
        req?.data?.room_size == 500
    }

    // pyvesync set_auto_preference always sends {type, room_size}; a non-efficient preference
    // used to send {type} only.
    def "setAutoMode('#mode', #size) sends room_size #expected with every preference type (pyvesync parity)"() {
        given:
        if (stored != null) state.room_size = stored else state.remove("room_size")

        when:
        if (size == null) driver.setAutoMode(mode) else driver.setAutoMode(mode, size)

        then:
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req?.data == [type: mode, room_size: expected]

        where:
        mode      | size | stored | expected
        "default" | 500  | null   | 500
        "quiet"   | null | 350    | 350
        "default" | null | null   | 800
    }

    def "Phase 2b-cleanup: setAutoMode has no 200S typeName guard (relocated to AQ-only lib; 200S can't reach it)"() {
        // setAutoMode now lives in LevoitCoreAQPurifier, which only the AQ trio
        // (300S/400S/600S) #includes. Core 200S has no path to this method at all,
        // so the former typeName-based runtime guard was dead and was dropped.
        // On an AQ-capable driver the typeName is irrelevant: the call proceeds normally.
        given: "device typeName set to a 200S-looking value — must NOT short-circuit anything now"
        testDevice.typeName = "Levoit Core200S Air Purifier"

        when:
        driver.setAutoMode("efficient", 300)

        then: "setAutoPreference IS sent — no guard short-circuits the body any more"
        def req = testParent.allRequests.find { it.method == "setAutoPreference" }
        req?.data?.type == "efficient"
        req?.data?.room_size == 300

        and: "setPurifierMode auto is also sent — full body executed"
        testParent.allRequests.any { it.method == "setPurifierMode" && it.data?.mode == "auto" }
    }

    def "setAutoMode happy-path emits auto_mode + mode:auto + speed:auto events"() {
        when:
        driver.setAutoMode("efficient", 200)

        then: "three handleEvent emissions: auto_mode preference, mode=auto, speed=auto"
        testDevice.events.any { it.name == "auto_mode" && it.value == "efficient" }
        testDevice.events.any { it.name == "mode" && it.value == "auto" }
        testDevice.events.any { it.name == "speed" && it.value == "auto" }
    }

    // -------------------------------------------------------------------------
    // AQ Group: update() 0-arg — bypassV2 envelope (Phase 2b)
    // -------------------------------------------------------------------------

    def "update() 0-arg dispatches to 2-arg update(status, null) on successful response"() {
        given: "canned getPurifierStatus response with on/manual/level=2 device state"
        def fixture = loadYamlFixture("Core400S.yaml")
        def deviceData = fixture.responses.device_on_manual_speed2 as Map
        // Response shape: data.result.<device-fields-direct>
        testParent.cannedResponse = [
            status: 200,
            data: [
                code: 0,
                result: deviceData,  // direct device fields
                traceId: "test-trace"
            ]
        ]

        when:
        driver.update()

        then: "getPurifierStatus was the API call sent"
        def req = testParent.allRequests.find { it.method == "getPurifierStatus" }
        req != null

        and: "the 2-arg path fired — switch event was emitted from the parsed status"
        testDevice.events.any { it.name == "switch" && it.value == "on" }
    }

    def "update() 0-arg logs error + recordError when status is null"() {
        given: "canned response with null result (simulating device-side bad data)"
        testParent.cannedResponse = [
            status: 200,
            data: [
                code: 0,
                result: null,
                traceId: "test-trace"
            ],
            msg: "no data"
        ]

        when:
        driver.update()

        then: "error log emitted naming the empty-status condition"
        testLog.errors.any { it.contains("No status returned from getPurifierStatus") }

        and: "no switch/mode events emitted — 2-arg path was not reached"
        !testDevice.events.any { it.name == "switch" }
    }

    // -------------------------------------------------------------------------
    // AQ Group: update(status, nightLight) — 51-line dispatcher (Phase 2b)
    // -------------------------------------------------------------------------

    def "update(status, nightLight) emits expected events on canonical manual/speed2 fixture"() {
        given:
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when: "nightLight is null (AQ-trio does not propagate to a nightlight child)"
        driver.update(status, null)

        then: "switch event = on (status.result.enabled == true)"
        testDevice.events.any { it.name == "switch" && it.value == "on" }

        and: "mode event = manual"
        testDevice.events.any { it.name == "mode" && it.value == "manual" }

        and: "speed event = 'medium' (manual mode + level=2 → 4-band mapping)"
        testDevice.events.any { it.name == "speed" && it.value == "medium" }
    }

    def "update(status, nightLight) emits AQ fields (pm25, airQualityIndex) from device fields"() {
        given:
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_manual_speed1 as Map
        // device_on_manual_speed1: air_quality=1, air_quality_value=3 (canonical pyvesync)

        when:
        driver.update(status, null)

        then: "pm25 = 3 (from air_quality_value)"
        testDevice.events.any { it.name == "pm25" && it.value == 3 }

        and: "airQualityIndex = 1 (from air_quality)"
        testDevice.events.any { it.name == "airQualityIndex" && it.value == 1 }
    }

    def "update(status, nightLight) emits exact US-AQI aqi/airQuality from PM2.5 via shared helper"() {
        // Guards the v2.10 extraction of the PM2.5->US-AQI ladder into the shared
        // LevoitChildBase.usAqiFromPm25 helper. The emitted aqi/airQuality MUST be the
        // exact US-AQI for the fixture's PM2.5 — proves the refactor stayed byte-identical
        // and that the Core path actually depends on the helper.
        // NON-VACUITY: mutating usAqiFromPm25's output makes these exact-value assertions
        // go RED (the pre-existing "between 0 and 500" test only checks >=0 and would NOT).
        // PM2.5 = 3 (air_quality_value) -> EPA band 0-12 -> US-AQI 13.
        given: "prevPM cleared so the updateAQIandFilter change-gate does not suppress the emit"
        // updateAQIandFilter only re-emits when PM/filter changed since the last poll
        // (state.prevPM gate). Clear it so this test is order-independent regardless of
        // which fixture a prior test in the spec left in state.
        state.remove("prevPM")
        state.remove("prevFilter")
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_manual_speed1 as Map

        when:
        driver.update(status, null)

        then: "aqi = 13 (US-AQI for PM2.5=3)"
        testDevice.events.any { it.name == "aqi" && (it.value as BigDecimal) == 13 }

        and: "airQuality = aqi = 13 (standard capability attribute, same US-AQI)"
        testDevice.events.any { it.name == "airQuality" && (it.value as BigDecimal) == 13 }
    }

    def "update(status, nightLight) auto-mode emits speed='auto' (state machine)"() {
        given: "auto-mode fixture (mode = auto)"
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_auto_mode as Map

        when:
        driver.update(status, null)

        then: "switch reflects on"
        testDevice.events.any { it.name == "switch" && it.value == "on" }

        and: "switch/mode mapping puts speed at 'auto' (the state-machine branch for auto mode)"
        testDevice.events.any { it.name == "speed" && it.value == "auto" }
    }

    def "update(status, nightLight) updates state.speed, state.mode, state.auto_mode, state.room_size"() {
        given:
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map
        // status.result.configuration.auto_preference: {type:"default", room_size:600}

        when:
        driver.update(status, null)

        then: "state caches the four key fields for later use (setAutoMode reuse, etc.)"
        state.speed == "medium"        // mapIntegerToSpeed(2) on 4-band Core 400S
        state.mode == "manual"
        state.auto_mode == "default"
        state.room_size == 600
    }

    def "update(status, nightLight) ignores nightLight parameter (Phase 2b — AQ-trio convention)"() {
        given: "two calls — one with null nightLight, one with a non-null Object"
        def fixture = loadYamlFixture("Core400S.yaml")
        def status = fixture.responses.device_on_manual_speed2 as Map

        when: "call with null nightLight"
        driver.update(status, null)

        and: "capture switch event count after first call"
        int eventsAfterNullCall = testDevice.events.count { it.name == "switch" }

        and: "reset and call with a non-null object as nightLight"
        testDevice.reset()
        state.clear()
        driver.update(status, new Object())

        then: "switch event still emitted — the nightLight parameter is unused on AQ-trio"
        testDevice.events.any { it.name == "switch" && it.value == "on" }

        and: "behavior is identical to null nightLight (BP1 3-signature compatibility only)"
        eventsAfterNullCall > 0
    }

    // -------------------------------------------------------------------------
    // Bucket B1 (#142 Phase 2c): table-driven speed mapping
    //
    // The primary spec loads through Core 400S (4-band). For 3-band coverage we
    // load a REAL Core 300S driver instance (which declares its own 3-band
    // getSpeedBands()) and wire it with the same sandbox globals. This tests the
    // production 3-band declaration, not a test-injected closure — and avoids the
    // Groovy metaClass-vs-internal-dispatch fragility that a getSpeedBands()
    // override would introduce (the lib's mapSpeedToInteger calls getSpeedBands()
    // as an unqualified self-call, which does not reliably honour a per-instance
    // metaClass override).
    //
    // This is the regression baseline that proves the Phase 2c parameterization
    // preserves the prior per-driver behavior tables for both band counts.
    // -------------------------------------------------------------------------

    // Lazily-loaded, sandbox-wired Core 300S instance for 3-band assertions.
    private def band3Driver() {
        if (band3DriverClass == null) band3DriverClass = loadDriverClass("Drivers/Levoit/LevoitCore300S.groovy")
        def d = band3DriverClass.getDeclaredConstructor().newInstance()
        wireSandbox(d)
        return d
    }

    // ---- 4-band (default Core 400S loader) mapSpeedToInteger ----

    @Unroll
    def "4-band mapSpeedToInteger: #input -> #expected"() {
        expect:
        driver.mapSpeedToInteger(input) == expected

        where:
        input      | expected
        "low"      | 1
        "medium"   | 2
        "high"     | 3
        "max"      | 4
        "1"        | 1
        "2"        | 2
        "3"        | 3
        "4"        | 4
        "auto"     | 4   // unknown name -> max key (4-band fallback)
        "garbage"  | 4   // unknown name -> max key
        null       | 4   // null -> max key
    }

    @Unroll
    def "4-band mapIntegerToSpeed: #input -> #expected"() {
        expect:
        driver.mapIntegerToSpeed(input) == expected

        where:
        input | expected
        1     | "low"
        2     | "medium"
        3     | "high"
        4     | "max"
        5     | "max"   // out-of-range -> max band name (4-band fallback)
        0     | "max"   // out-of-range -> max band name
        255   | "max"   // API "off" sentinel -> max band name (matches old switch default)
        null  | "max"   // null -> max band name
    }

    @Unroll
    def "4-band mapIntegerStringToSpeed: #input -> #expected (delegates to mapIntegerToSpeed)"() {
        expect:
        driver.mapIntegerStringToSpeed(input) == expected

        where:
        input | expected
        "1"   | "low"
        "2"   | "medium"
        "3"   | "high"
        "4"   | "max"
    }

    // ---- 3-band (injected table) mapSpeedToInteger ----

    @Unroll
    def "3-band mapSpeedToInteger: #input -> #expected"() {
        given:
        def driver3 = band3Driver()

        expect:
        driver3.mapSpeedToInteger(input) == expected

        where:
        input      | expected
        "low"      | 1
        "medium"   | 2
        "high"     | 3
        "1"        | 1
        "2"        | 2
        "3"        | 3
        "4"        | 3   // 4 not in 3-band table -> max key 3 (matches old 200S/300S `return 3`)
        "max"      | 3   // "max" not a 3-band name -> max key 3 (old behavior)
        "auto"     | 3   // unknown -> max key
        null       | 3   // null -> max key
    }

    @Unroll
    def "3-band mapIntegerToSpeed: #input -> #expected"() {
        given:
        def driver3 = band3Driver()

        expect:
        driver3.mapIntegerToSpeed(input) == expected

        where:
        input | expected
        1     | "low"
        2     | "medium"
        3     | "high"
        4     | "high"   // out-of-range -> max band name "high" (matches old 200S/300S default)
        0     | "high"
        255   | "high"
        null  | "high"
    }

    @Unroll
    def "3-band mapIntegerStringToSpeed: #input -> #expected"() {
        given:
        def driver3 = band3Driver()

        expect:
        driver3.mapIntegerStringToSpeed(input) == expected

        where:
        input | expected
        "1"   | "low"
        "2"   | "medium"
        "3"   | "high"
    }

    // ---- round-trip integrity (the CRITICAL invariant: no v2.5-style "all land on high") ----

    def "4-band round-trip: every band name maps to int and back to itself"() {
        expect:
        ["low", "medium", "high", "max"].every { name ->
            driver.mapIntegerToSpeed(driver.mapSpeedToInteger(name)) == name
        }
    }

    def "3-band round-trip: every band name maps to int and back to itself"() {
        given:
        def driver3 = band3Driver()

        expect:
        ["low", "medium", "high"].every { name ->
            driver3.mapIntegerToSpeed(driver3.mapSpeedToInteger(name)) == name
        }
    }

    def "4-band distinctness: low/medium/high/max map to DISTINCT integers (regression guard for v2.5 'all-land-on-high' bug)"() {
        when:
        def ints = ["low", "medium", "high", "max"].collect { driver.mapSpeedToInteger(it) }

        then: "all four integers are distinct — no two bands collapse to the same level"
        ints == [1, 2, 3, 4]
        ints.toSet().size() == 4
    }

    def "3-band distinctness: low/medium/high map to DISTINCT integers"() {
        given:
        def driver3 = band3Driver()

        when:
        def ints = ["low", "medium", "high"].collect { driver3.mapSpeedToInteger(it) }

        then:
        ints == [1, 2, 3]
        ints.toSet().size() == 3
    }

    // -------------------------------------------------------------------------
    // Bucket B2/B3 (#142 Phase 2d): parameterized setSpeed + setMode
    //
    // The default driver (Core 400S) is the auto-supporting / 4-band case.
    // For the no-auto case we load a REAL Core 200S instance (supportsAutoMode()
    // returns false, 3-band table) and wire it. This proves the auto-support
    // dimension is correctly gated by the host hook — the only difference between
    // 200S and 300S/400S/600S for these two methods.
    // -------------------------------------------------------------------------

    // Lazily-loaded, sandbox-wired Core 200S instance for no-auto assertions.
    private def noAutoDriver() {
        if (noAutoDriverClass == null) noAutoDriverClass = loadDriverClass("Drivers/Levoit/LevoitCore200S.groovy")
        def d = noAutoDriverClass.getDeclaredConstructor().newInstance()
        wireSandbox(d)
        return d
    }

    // ---- setSpeed: auto-supporting (Core 400S default loader) ----

    def "setSpeed('auto') on auto-supporting driver routes to setMode + emits speed=auto"() {
        given: "device on, switch on so ensureSwitchOn is a no-op"
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setSpeed("auto")

        then: "setPurifierMode auto sent (via setMode('auto'))"
        testParent.allRequests.any { it.method == "setPurifierMode" && it.data.mode == "auto" }

        and: "speed event = auto"
        testDevice.events.any { it.name == "speed" && it.value == "auto" }
    }

    def "setSpeed('off') short-circuits to off() before ensureSwitchOn (does NOT auto-on)"() {
        given: "device is off"
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")

        when:
        driver.setSpeed("off")

        then: "setSwitch enabled=false sent (off path)"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == false }

        and: "no setSwitch enabled=true (must NOT auto-on for an explicit off)"
        !testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == true }
    }

    def "setSpeed('3') integer-string remaps to 'high' then sends 4-band level 3"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when:
        driver.setSpeed("3")

        then: "setLevel level=3 (high on 4-band Core 400S)"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == 3

        and: "speed event emitted as named 'high', not '3'"
        testDevice.events.any { it.name == "speed" && it.value == "high" }
    }

    def "setSpeed('4') integer-string remaps to 'max' on 4-band driver"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when:
        driver.setSpeed("4")

        then:
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == 4
        testDevice.events.any { it.name == "speed" && it.value == "max" }
    }

    def "setSpeed(null) is rejected by BP18 null/empty-guard (no API call)"() {
        when:
        driver.setSpeed(null)

        then: "no setLevel / setPurifierMode request — guard returned false"
        !testParent.allRequests.any { it.method in ["setLevel", "setPurifierMode"] }
    }

    // Unknown-speed rejection from an OFF device: an unrecognized band name (e.g. "turbo") must be
    // rejected BEFORE ensureSwitchOn() and before any cloud write — it must NOT auto-power-on the
    // device nor widen the garbage value to the MAX band.
    // Regression guard: this test FAILS if the unknown-speed validation is removed (the device would
    // then auto-on via ensureSwitchOn and send a setLevel at the MAX band).
    def "setSpeed('turbo') from off-state does NOT auto-on and sends NO cloud command (unknown speed rejected)"() {
        given: "device is off, no in-flight turn-on"
        testDevice.events.add([name: "switch", value: "off"])
        state.remove("turningOn")
        state.mode = "auto"

        when:
        driver.setSpeed("turbo")

        then: "no power-on (ensureSwitchOn never fired): no setSwitch enabled=true"
        !testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == true }

        and: "no speed/mode cloud command was sent"
        !testParent.allRequests.any { it.method in ["setLevel", "setPurifierMode"] }
    }

    // ---- setSpeed: no-auto (Core 200S loader) ----

    def "setSpeed('auto') on no-auto Core 200S is rejected as unknown speed (no API call)"() {
        given: "Core 200S (supportsAutoMode=false), switch on, manual mode"
        def d = noAutoDriver()
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "setSpeed('auto') — 'auto' is not a valid band name, not off/sleep, and auto is unsupported"
        d.setSpeed("auto")

        then: "no setPurifierMode auto (supportsAutoMode=false)"
        !testParent.allRequests.any { it.method == "setPurifierMode" && it.data.mode == "auto" }

        // Unknown-speed rejection: 'auto' is not in the valid-speed set on a no-auto model, so it is
        // rejected BEFORE any cloud write instead of falling through to mapSpeedToInteger -> max band.
        and: "no setLevel was sent (unknown speed rejected, not widened to max band)"
        !testParent.allRequests.any { it.method == "setLevel" }
    }

    // ---- setMode: auto-supporting (Core 400S default loader) ----

    def "setMode('auto') on auto-supporting driver is accepted + sends setPurifierMode auto"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setMode("auto")

        then:
        testParent.allRequests.any { it.method == "setPurifierMode" && it.data.mode == "auto" }
        testDevice.events.any { it.name == "mode" && it.value == "auto" }
        testDevice.events.any { it.name == "speed" && it.value == "auto" }
    }

    def "setMode('manual') accepted on both driver types; emits mode=manual"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.speed = "medium"

        when:
        driver.setMode("manual")

        then:
        testParent.allRequests.any { it.method == "setPurifierMode" && it.data.mode == "manual" }
        testDevice.events.any { it.name == "mode" && it.value == "manual" }

        and: "manual switch-case emits the cached speed"
        testDevice.events.any { it.name == "speed" && it.value == "medium" }
    }

    def "setMode('garbage') rejected on auto-supporting driver (invalid mode, no API call)"() {
        when:
        driver.setMode("garbage")

        then: "invalid mode rejected before any API call"
        !testParent.allRequests.any { it.method == "setPurifierMode" }

        and: "a WARN names the valid modes including auto"
        testLog.warns.any { it.contains("setMode") && it.contains("auto") }
    }

    def "setMode(null) rejected by BP18 null/empty-guard"() {
        when:
        driver.setMode(null)

        then:
        !testParent.allRequests.any { it.method == "setPurifierMode" }
    }

    // ---- setMode: no-auto (Core 200S loader) — the auto-support gate ----

    def "setMode('auto') on no-auto Core 200S is REJECTED (auto not in allowed set)"() {
        given:
        def d = noAutoDriver()
        testDevice.events.add([name: "switch", value: "on"])

        when:
        d.setMode("auto")

        then: "auto is not an allowed mode on 200S — rejected, no API call"
        !testParent.allRequests.any { it.method == "setPurifierMode" }

        and: "the WARN's allowed-modes list is exactly 'manual, sleep' (auto absent from the allowed set)"
        // Note: the rejected input 'auto' is echoed in the message; we assert on the
        // allowed-list portion after 'must be one of:' which must NOT include auto.
        testLog.warns.any { it.contains("setMode") && it.contains("must be one of: manual, sleep;") }
    }

    def "setMode('sleep') on no-auto Core 200S is accepted"() {
        given:
        def d = noAutoDriver()
        testDevice.events.add([name: "switch", value: "on"])

        when:
        d.setMode("sleep")

        then: "sleep is allowed on 200S"
        testParent.allRequests.any { it.method == "setPurifierMode" && it.data.mode == "sleep" }
        testDevice.events.any { it.name == "mode" && it.value == "sleep" }
    }

    // -------------------------------------------------------------------------
    // Bucket B4/B5 (#142 Phase 2e): parameterized setLevel(value) + cycleSpeed
    //
    // setLevel thresholds are derived from the band count: (i*100).intdiv(N) for
    // i in 1..N-1 — proven byte-exact vs the prior hardcoded thresholds (3-band
    // [33,66], 4-band [25,50,75]) across the full 0..100 domain. cycleSpeed order
    // derives from getSpeedBands().values(). Default loader = Core 400S (4-band);
    // 3-band coverage via band3Driver() (Core 300S).
    //
    // The boundary tests lock the EXACT band edges — this is the v2.5 "all land on
    // high" bug regression guard for the threshold path.
    // -------------------------------------------------------------------------

    // ---- setLevel 4-band threshold boundaries (Core 400S: [25,50,75]) ----

    @Unroll
    def "4-band setLevel(#pct) maps to speed level #lvl (boundary lock)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when:
        driver.setLevel(pct)

        then: "setLevel API call carries the expected band level"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == lvl

        and: "the level attribute reflects the raw percentage"
        testDevice.events.any { it.name == "level" && it.value == pct }

        where:
        pct | lvl
        1   | 1    // <25 -> 1
        24  | 1    // boundary just below 25
        25  | 2    // boundary at 25 -> 2
        49  | 2    // just below 50
        50  | 3    // boundary at 50 -> 3
        74  | 3    // just below 75
        75  | 4    // boundary at 75 -> 4
        100 | 4    // top
    }

    // ---- setLevel 3-band threshold boundaries (Core 300S: [33,66]) ----

    @Unroll
    def "3-band setLevel(#pct) maps to speed level #lvl (boundary lock)"() {
        given:
        def d = band3Driver()
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when:
        d.setLevel(pct)

        then:
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == lvl

        where:
        pct | lvl
        1   | 1    // <33 -> 1
        32  | 1    // just below 33
        33  | 2    // boundary at 33 -> 2
        65  | 2    // just below 66
        66  | 3    // boundary at 66 -> 3
        100 | 3    // top
    }

    def "setLevel(0) short-circuits to off() (no speed command)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(0)

        then: "off path: setSwitch enabled=false"
        testParent.allRequests.any { it.method == "setSwitch" && it.data.enabled == false }

        and: "no setLevel speed command sent"
        !testParent.allRequests.any { it.method == "setLevel" }
    }

    def "setLevel(null) is ignored — no off(), no speed command, no NPE (BP28)"() {
        // BP28 contract change: parseLevelOrNull(null) -> null -> ignore (device unchanged).
        // Previously safeIntArg(null,0,0,100) -> 0 -> off(); BP28 makes null/empty/garbage
        // a no-op (device stays as-is) while explicit 0 still routes to off().
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel(null)

        then: "no off() and no speed command — null is ignored, device left unchanged"
        !testParent.allRequests.any { it.method == "setSwitch" }
        !testParent.allRequests.any { it.method == "setLevel" }
        noExceptionThrown()
    }

    def "setLevel('garbage') is ignored — no off(), no speed command (BP28)"() {
        // Non-vacuity: FAILS on pre-fix (safeIntArg("garbage",0,0,100)->0->off());
        // PASSES post-fix (parseLevelOrNull->null->ignore).
        given:
        testDevice.events.add([name: "switch", value: "on"])

        when:
        driver.setLevel("garbage")

        then: "non-numeric typo ignored: no off(), no speed command"
        !testParent.allRequests.any { it.method == "setSwitch" }
        !testParent.allRequests.any { it.method == "setLevel" }
    }

    def "4-band setLevel boundary-distinctness: the threshold set maps to all 4 distinct bands (v2.5 regression guard)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when: "one representative percentage from each band"
        def levels = [10, 35, 60, 90].collect { pct ->
            testParent.reset()
            driver.setLevel(pct)
            testParent.allRequests.find { it.method == "setLevel" }?.data?.level
        }

        then: "each band maps to a DISTINCT level — no collapse to a single speed"
        levels == [1, 2, 3, 4]
        levels.toSet().size() == 4
    }

    def "3-band setLevel boundary-distinctness: maps to 3 distinct bands"() {
        given:
        def d = band3Driver()
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"

        when:
        def levels = [10, 50, 90].collect { pct ->
            testParent.reset()
            d.setLevel(pct)
            testParent.allRequests.find { it.method == "setLevel" }?.data?.level
        }

        then:
        levels == [1, 2, 3]
        levels.toSet().size() == 3
    }

    // ---- cycleSpeed wraparound (4-band Core 400S) ----

    @Unroll
    def "4-band cycleSpeed from #from advances to level #toLevel"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.speed = from
        state.mode = "manual"

        when:
        driver.cycleSpeed()

        then: "the next band's setLevel level is sent"
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == toLevel

        where:
        from     | toLevel
        "low"    | 2
        "medium" | 3
        "high"   | 4
        "max"    | 1   // wraps to first band
        null     | 1   // unrecognized/null wraps to first band
    }

    // ---- cycleSpeed wraparound (3-band Core 300S) ----

    @Unroll
    def "3-band cycleSpeed from #from advances to level #toLevel"() {
        given:
        def d = band3Driver()
        testDevice.events.add([name: "switch", value: "on"])
        state.speed = from
        state.mode = "manual"

        when:
        d.cycleSpeed()

        then:
        def req = testParent.allRequests.find { it.method == "setLevel" }
        req?.data?.level == toLevel

        where:
        from     | toLevel
        "low"    | 2
        "medium" | 3
        "high"   | 1   // 3-band wraps high -> low
        "max"    | 1   // 'max' not in 3-band table -> wraps to first
        null     | 1
    }

    // -------------------------------------------------------------------------
    // Core write paths decide success from VeSync's inner result code, not the HTTP status.
    //
    // VeSync refuses a change with HTTP 200 + a non-zero inner code at data.result.code. The power,
    // speed, mode and auto-preference writes used an HTTP-status-only check, so a refusal was
    // committed to state, emitted as an event and logged as applied. Each pair below: (refusal)
    // no state commit, no event, an ERROR plus a diagnostics record; (success, the live Core 200S
    // reply shape) the change is applied.
    // -------------------------------------------------------------------------

    /** HTTP 200 whose inner result code is a refusal. */
    private static Map innerRefusal(int innerCode = -1) {
        return [status: 200, data: [code: 0, msg: "request success",
                                    result: [code: innerCode, traceId: "t-inner"], traceId: "t-outer"]]
    }

    /** The success reply captured live from a Core 200S setPurifierMode: inner code at data.result.code. */
    private static Map liveSuccess() {
        return [status: 200, data: [traceId: "t-outer", msg: "request success",
                                    result: [traceId: "t-inner", code: 0], code: 0]]
    }

    private boolean errorRecorded(String fragment, String method) {
        ((state.errorHistory ?: [:]) as Map).values().flatten().any {
            it.msg.contains(fragment) && it.ctx?.method == method
        }
    }

    def "setMode('sleep') refused by VeSync (HTTP 200, inner -1) returns false, keeps mode, emits nothing, records the error"() {
        given: "device on in manual mode"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [innerRefusal()]

        when:
        def ok = driver.setMode("sleep")

        then: "the write was sent and reported as failed"
        testParent.allRequests*.method == ["setPurifierMode"]
        ok == false

        and: "no state commit and no mode/speed event"
        state.mode == "manual"
        !testDevice.events.any { it.name == "mode" }
        !testDevice.events.any { it.name == "speed" }

        and: "an ERROR and a diagnostics record"
        testLog.errors.any { it.contains("Mode write failed: sleep") }
        errorRecorded("Mode write failed: sleep", "setMode")
    }

    def "setMode('auto') on an auto-capable model refused by VeSync returns false and keeps mode"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [innerRefusal(-11000000)]

        when:
        def ok = driver.setMode("auto")

        then:
        ok == false
        state.mode == "manual"
        !testDevice.events.any { it.name == "mode" }
        testLog.errors.any { it.contains("Mode write failed: auto") }
        errorRecorded("Mode write failed: auto", "setMode")
    }

    def "setMode('#mode') with the live success shape commits the mode"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [liveSuccess()]

        when:
        def ok = driver.setMode(mode)

        then:
        ok == true
        state.mode == mode
        testDevice.events.any { it.name == "mode" && it.value == mode }
        testLog.errors.isEmpty()

        where:
        mode << ["sleep", "auto"]
    }

    // BP29: setMode / setSpeed are SHOULD-ON (ensureSwitchOn runs first), so a device-off refusal
    // after that is a genuine failure: ERROR + record, reported once, not the NO-ON single WARN.

    def "setMode device-off refusal (inner 11005000) is an ERROR + record, reported once, and commits nothing"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [innerRefusal(11005000)]

        when:
        def ok = driver.setMode("sleep")

        then:
        ok == false
        state.mode == "manual"
        !testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.findAll { it.contains("Mode write failed: sleep") }.size() == 1
        ((state.errorHistory ?: [:]) as Map).values().flatten()
            .findAll { it.msg.contains("Mode write failed: sleep") && it.ctx?.method == "setMode" }.size() == 1
    }

    def "setSpeed device-off refusal (inner 11005000) is an ERROR + record, reported once, and keeps the speed"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.speed = "low"
        testParent.requestResponses = [innerRefusal(11005000)]

        when:
        driver.setSpeed("high")

        then:
        state.speed == "low"
        !testDevice.events.any { it.name == "speed" }
        !testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.findAll { it.contains("Speed write failed: high") }.size() == 1
        ((state.errorHistory ?: [:]) as Map).values().flatten()
            .findAll { it.msg.contains("Speed write failed: high") && it.ctx?.method == "setSpeed" }.size() == 1
    }

    def "setAutoMode device-off on the auto-preference leg is an ERROR + record, reported once (SHOULD-ON)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.auto_mode = "default"
        testParent.requestResponses = [innerRefusal(11005000), liveSuccess()]

        when:
        driver.setAutoMode("quiet")

        then:
        state.auto_mode == "default"
        !testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.findAll { it.contains("Auto preference write failed: quiet") }.size() == 1
        ((state.errorHistory ?: [:]) as Map).values().flatten()
            .findAll { it.msg.contains("Auto preference write failed: quiet") && it.ctx?.method == "setAutoMode" }.size() == 1
    }

    def "setSpeed in manual mode: a refused speed write keeps state.speed and emits no speed"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.speed = "low"
        testParent.requestResponses = [innerRefusal()]

        when:
        driver.setSpeed("medium")

        then:
        testParent.allRequests*.method == ["setLevel"]
        state.speed == "low"
        !testDevice.events.any { it.name == "speed" }
        testLog.errors.any { it.contains("Speed write failed: medium") }
        errorRecorded("Speed write failed: medium", "setSpeed")
    }

    def "setSpeed in manual mode with the live success shape commits the speed"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.speed = "low"
        testParent.requestResponses = [liveSuccess()]

        when:
        driver.setSpeed("medium")

        then:
        state.speed == "medium"
        testDevice.events.any { it.name == "speed" && it.value == "medium" }
        testLog.errors.isEmpty()
    }

    def "setSpeed from sleep: a refused sleep->manual mode write sends no speed and commits nothing"() {
        given: "device on in sleep mode"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        state.speed = "low"
        testParent.requestResponses = [innerRefusal()]

        when:
        driver.setSpeed("high")

        then: "only the mode write was attempted; the speed write is gated on it"
        testParent.allRequests*.method == ["setPurifierMode"]
        testParent.allRequests[0].data.mode == "manual"

        and: "mode stays sleep, speed unchanged, no events"
        state.mode == "sleep"
        state.speed == "low"
        !testDevice.events.any { it.name == "mode" || it.name == "speed" }
        testLog.errors.any { it.contains("Mode write failed: manual") }
        errorRecorded("Mode write failed: manual", "setMode")
    }

    def "setSpeed from sleep with the live success shape switches to manual and commits the speed"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        state.speed = "low"
        testParent.requestResponses = [liveSuccess(), liveSuccess()]

        when:
        driver.setSpeed("high")

        then:
        testParent.allRequests*.method == ["setPurifierMode", "setLevel"]
        state.mode == "manual"
        state.speed == "high"
        testDevice.events.any { it.name == "speed" && it.value == "high" }
        testLog.errors.isEmpty()
    }

    // BP30: the sleep -> manual transition inside setSpeed must not leave the "speed" slot cleared.
    // setMode("manual") aligns the slot to the old manual speed ("low"), clearing the "high" this
    // call recorded; setSpeed records it again after its write, so the repeat is dropped.
    def "setSpeed from sleep then the same setSpeed within the window sends one speed write"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        state.speed = "low"
        testParent.requestResponses = [liveSuccess(), liveSuccess(), liveSuccess()]

        when:
        def first = driver.setSpeed("high")
        def second = driver.setSpeed("high")

        then: "one mode write and one speed write; the repeat is a storm duplicate"
        first == true
        second == true
        testParent.allRequests*.method == ["setPurifierMode", "setLevel"]
        testParent.allRequests.count { it.method == "setLevel" } == 1
        state.speed == "high"
    }

    def "setLevel from sleep: a refused sleep->manual write is one mode write, one ERROR, one record, no level/speed event"() {
        given: "device on in sleep mode"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        state.speed = "low"
        testParent.requestResponses = [innerRefusal()]

        when:
        driver.setLevel(60)

        then: "exactly one mode write; setSpeed never re-attempted it and no speed write went out"
        testParent.allRequests*.method == ["setPurifierMode"]

        and: "mode, speed and level untouched"
        state.mode == "sleep"
        state.speed == "low"
        !testDevice.events.any { it.name in ["mode", "speed", "level"] }

        and: "reported exactly once"
        testLog.errors.findAll { it.contains("Mode write failed: manual") }.size() == 1
        ((state.errorHistory ?: [:]) as Map).values().flatten()
            .findAll { it.msg.contains("Mode write failed: manual") }.size() == 1
    }

    def "setLevel in manual: a refused speed write emits no level event"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.speed = "low"
        testParent.requestResponses = [liveSuccess(), innerRefusal()]

        when:
        driver.setLevel(60)

        then:
        testParent.allRequests*.method == ["setPurifierMode", "setLevel"]
        state.speed == "low"
        !testDevice.events.any { it.name == "level" }
        // the accepted setMode("manual") re-emits the unchanged speed ("low"); the refused "high" never appears
        !testDevice.events.any { it.name == "speed" && it.value == "high" }
        testLog.errors.findAll { it.contains("Speed write failed") }.size() == 1
    }

    def "setLevel from sleep with the live success shape switches to manual, sets the speed and emits level"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "sleep"
        state.speed = "low"
        testParent.requestResponses = [liveSuccess(), liveSuccess()]

        when:
        driver.setLevel(60)

        then:
        testParent.allRequests*.method == ["setPurifierMode", "setLevel"]
        state.mode == "manual"
        state.speed == "high"
        testDevice.events.any { it.name == "level" && it.value == 60 }
        testLog.errors.isEmpty()
    }

    def "setLevel twice on the same band inside the dedup window: one speed write, level still emitted the second time"() {
        given: "device on in manual mode"
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.speed = "low"

        when: "60 then 55 — both map to band 3 ('high') on the 4-band 400S"
        driver.setLevel(60)
        driver.setLevel(55)

        then: "the second call's mode and speed writes are storm duplicates: one setLevel request in total"
        testParent.allRequests.findAll { it.method == "setLevel" }.size() == 1
        testParent.allRequests.findAll { it.method == "setPurifierMode" }.size() == 1

        and: "setSpeed's duplicate returns true, so the second level is still emitted"
        testDevice.events.findAll { it.name == "level" }*.value == [60, 55]
        testLog.errors.isEmpty()
    }

    def "setSpeed('off') returns #expected and passes off()'s result through (#label)"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.requestResponses = [resp]

        when:
        def ok = driver.setSpeed("off")

        then:
        ok == expected
        testParent.allRequests*.method == ["setSwitch"]
        testDevice.events.any { it.name == "switch" && it.value == "off" } == expected

        where:
        label              | resp            | expected
        "power-off OK"     | liveSuccess()   | true
        "power-off refused"| innerRefusal()  | false
    }

    def "a write refused in the outer code logs the same two lines as a non-2xx failure"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [[status: 200, data: [code: -11300030, result: null, traceId: "t"]]]

        when:
        def ok = driver.setMode("sleep")

        then: "httpOk's transport line, then the command's own line"
        ok == false
        state.mode == "manual"
        testLog.errors*.toString() == ["HTTP 200, outer code -11300030", "Mode write failed: sleep"]
    }

    def "setSpeed with unknown mode: a refused manual-mode establishment does not commit mode"() {
        given: "fresh device: state.mode unknown"
        testDevice.events.add([name: "switch", value: "on"])
        state.remove("mode")
        testParent.requestResponses = [innerRefusal(), liveSuccess()]

        when:
        driver.setSpeed("low")

        then:
        testParent.allRequests*.method == ["setPurifierMode", "setLevel"]
        state.mode == null
        !testDevice.events.any { it.name == "mode" }
        testLog.errors.any { it.contains("Mode write failed: manual") }
        errorRecorded("Mode write failed: manual", "setSpeed")
    }

    def "on() refused by VeSync (HTTP 200, inner -1) does not report the switch on and records the error"() {
        given:
        testDevice.events.add([name: "switch", value: "off"])
        state.mode = "manual"
        state.speed = "low"
        testParent.requestResponses = [innerRefusal()]

        when:
        driver.on()

        then: "only the power write was sent; no speed/mode burst followed a refused power-on"
        testParent.allRequests*.method == ["setSwitch"]
        !testDevice.events.any { it.name == "switch" && it.value == "on" }
        testLog.errors.any { it.contains("Failed to turn on device") }
        errorRecorded("Failed to turn on device", "on")
        state.powerOnPending == null
    }

    def "off() refused by VeSync does not report the switch off"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        testParent.requestResponses = [innerRefusal()]

        when:
        driver.off()

        then:
        !testDevice.events.any { it.name == "switch" && it.value == "off" }
        !testDevice.events.any { it.name == "speed" && it.value == "off" }
        testLog.errors.any { it.contains("Failed to turn off device") }
        errorRecorded("Failed to turn off device", "off")
    }

    def "handlePower returns #expected for #label"() {
        given:
        testParent.requestResponses = [resp]

        expect:
        driver.handlePower(true) == expected

        where:
        label              | resp             | expected
        "an inner refusal" | innerRefusal()   | false
        "the live success" | liveSuccess()    | true
    }

    def "setAutoMode: a refused auto-preference write does not commit auto_mode; the accepted mode leg still applies"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        state.auto_mode = "default"
        testParent.requestResponses = [innerRefusal(), liveSuccess()]

        when:
        driver.setAutoMode("quiet")

        then:
        testParent.allRequests*.method == ["setAutoPreference", "setPurifierMode"]
        state.auto_mode == "default"
        !testDevice.events.any { it.name == "auto_mode" }
        testLog.errors.any { it.contains("Auto preference write failed: quiet") }
        errorRecorded("Auto preference write failed: quiet", "setAutoMode")
        state.mode == "auto"
    }

    def "setAutoMode: a refused auto-mode write does not commit mode"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.mode = "manual"
        testParent.requestResponses = [liveSuccess(), innerRefusal()]

        when:
        driver.setAutoMode("quiet")

        then:
        state.auto_mode == "quiet"
        state.mode == "manual"
        !testDevice.events.any { it.name == "mode" }
        testLog.errors.any { it.contains("Auto mode write failed: quiet") }
        errorRecorded("Auto mode write failed: quiet", "setAutoMode")
    }

    def "setAutoMode('efficient', 600): a refused room-size preference write does not commit room_size"() {
        given:
        testDevice.events.add([name: "switch", value: "on"])
        state.room_size = 800
        testParent.requestResponses = [innerRefusal(), liveSuccess()]

        when:
        driver.setAutoMode("efficient", 600)

        then:
        testParent.allRequests[0].data.room_size == 600
        state.room_size == 800
        testLog.errors.any { it.contains("Auto preference write failed: efficient") }
    }
}
