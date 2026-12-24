package drivers

import spock.lang.Unroll
import support.HubitatSpec

/**
 * Unit tests for "LevoitCore200S Light.groovy" (Core 200S Night Light child driver).
 *
 * Covers:
 *   Bug Pattern #12 — pref-seed in update(status) (1-arg, night-light driver has no 2-arg)
 *   Happy path      — update(status) parses night_light field and fires level+switch events
 *
 * NOTE: The Core 200S Light is a SPECIAL CASE:
 *   - It has a 1-arg update(status) but NO 2-arg update(status, nightLight).
 *   - The parent calls nightLight.update(status) (with the FULL status map from the main purifier).
 *   - The driver reads status.result.night_light ("on" | "off" | "dim").
 *   - Bug Pattern #1 does NOT apply here — this driver intentionally has only a 1-arg signature
 *     because the parent calls it explicitly, not through the generic 2-arg callback path.
 *
 * NOTE: REGRESSION GUARD — these tests also indirectly verify that
 *   `def result = null` remains declared at the top of `update(status)` in
 *   Drivers/Levoit/LevoitCore200S Light.groovy:156. Removing that declaration
 *   reintroduces the latent undeclared-variable bug, which surfaces here as
 *   MissingPropertyException on `return result` and breaks every test in this
 *   spec that calls driver.update(status). If a future contributor sees these
 *   tests fail with that exception, the fix is to restore the `def result = null`
 *   line — not to modify the spec.
 *
 * The filename has a space in it ("LevoitCore200S Light.groovy"). The GroovyClassLoader
 * handles this fine; we just need to use the correct path string.
 */
class LevoitCore200SLightSpec extends HubitatSpec {

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/LevoitCore200S Light.groovy"
    }

    @Override
    Map defaultSettings() {
        return [descriptionTextEnable: null, debugOutput: false]
    }

    // -------------------------------------------------------------------------
    // Cov1: night-light SwitchLevel capability presence (v2.9 typo-fix guard)
    // -------------------------------------------------------------------------

    def "driver declares capability SwitchLevel (night-light dimmer registers on dashboards/RM)"() {
        // A typo in the capability declaration (e.g. 'Switch Level' with a space) silently
        // unregisters the dimmer, so the dashboard level slider and the Rule Machine
        // "Set Level" binding for the night light never appear. RULE42 lint catches the
        // malformed-space form; this presence assertion closes the test layer.
        when: "the driver source is read"
        def source = new File(driverSourcePath()).text

        then: "it declares the canonical one-word SwitchLevel capability"
        source =~ /capability\s+["']SwitchLevel["']/
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed
    // -------------------------------------------------------------------------

    def "pref-seed fires in update(status) when descriptionTextEnable is null (Bug Pattern #12)"() {
        given: "settings has descriptionTextEnable=null"
        settings.descriptionTextEnable = null
        assert !state.prefsSeeded

        // Core 200S Light's update(status) receives the full status map
        // The driver reads status.result.night_light
        def status = [
            result: [
                night_light: "off",
                level: 2,
                mode: "manual",
                enabled: false,
                filter_life: 90
            ],
            code: 0
        ]

        when:
        driver.update(status)

        then: "updateSetting called to seed descriptionTextEnable=true"
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
        state.prefsSeeded == true
    }

    def "pref-seed does NOT overwrite user-set false (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = false

        def status = [result: [night_light: "off"], code: 0]

        when:
        driver.update(status)

        then:
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall == null
        state.prefsSeeded == true
    }

    // -------------------------------------------------------------------------
    // Happy path: night light parsing
    // -------------------------------------------------------------------------

    @Unroll
    def "update(status) with night_light='#nl' emits switch=#expectedSwitch and level=#expectedLevel"() {
        given:
        settings.descriptionTextEnable = true
        def status = [result: [night_light: nl], code: 0]

        when:
        driver.update(status)

        then:
        lastEventValue("switch") == expectedSwitch
        lastEventValue("level") == expectedLevel
        testLog.errors.isEmpty()

        where:
        nl    | expectedSwitch | expectedLevel
        "on"  | "on"           | 100
        "off" | "off"          | 0
        "dim" | "on"           | 50
    }

    def "setNightLight sends correct payload to parent.sendBypassRequest"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightLight("dim")

        then:
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == "dim"
    }

    def "setNightLight emits the mode attribute on success (was stale until next poll)"() {
        // The command path emitted level + switch via sendLevelEvent but not the `mode` attribute,
        // so mode lagged the actual night-light state until the next poll. It now emits immediately.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setNightLight("dim")

        then: "mode reflects the new night-light mode right away"
        lastEventValue("mode") == "dim"
        state.mode == "dim"
    }

    def "on() delegates to setNightLight('on')"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.on()

        then:
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == "on"
    }

    def "off() delegates to setNightLight('off')"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.off()

        then:
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == "off"
    }

    @Unroll
    def "setLevel(#level) routes to setNightLight('#expected') (level-band routing)"() {
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setLevel(level)

        then:
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == expected

        where:
        level | expected
        90    | "on"      // level > 75 -> on
        5     | "off"     // level < 10 -> off
    }

    def "setLevel(90, 30) 2-arg form delegates to 1-arg (SwitchLevel standard signature)"() {
        // Hubitat SwitchLevel capability advertises setLevel(level, duration). Without the 2-arg
        // overload, callers (Rule Machine with duration, dashboards, MCP) throw MissingMethodException.
        given:
        settings.descriptionTextEnable = false

        when: "setLevel is called with two args (level=90, duration=30)"
        driver.setLevel(90, 30)

        then: "same routing as setLevel(90) -- routes to setNightLight('on') since level > 75"
        noExceptionThrown()
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == "on"
    }

    // -------------------------------------------------------------------------
    // BP18 regression guard: setLevel(null) does not throw NPE
    // -------------------------------------------------------------------------

    def "BP18: setLevel(null) does not throw and logs a warn (Core 200S Light)"() {
        // Regression guard: before this fix, null < 10 threw NPE (Groovy null arithmetic),
        // which the Hubitat sandbox swallowed silently. Core 200S Light's setLevel routing
        // (to setNightLight on/off/dim) has different semantics than the purifier's off() path,
        // so we use an explicit null early-return with a logWarn instead of the coerce-to-0 idiom.
        given:
        settings.descriptionTextEnable = false

        when:
        driver.setLevel(null)

        then: "no NPE thrown"
        noExceptionThrown()

        and: "no setNightLight API call was made"
        testParent.allRequests.findAll { it.method == "setNightLight" }.isEmpty()

        and: "a warning was logged"
        testLog.warns.any { it.contains("setLevel") }
    }

    // ---- BP25: setNightLight passes raw string to API as 'night_light' field ----

    // Pre-fix: mode passed raw → API receives the uppercase value which the VeSync
    // cloud may reject. Post-fix: m = mode.toLowerCase() → API receives lowercase.
    @Unroll
    def "BP25: setNightLight('#raw') sends night_light:'#expected' (lowercase) (BP25 regression guard)"() {
        when:
        driver.setNightLight(raw)

        then: "setNightLight API call made with the lowercased night_light value"
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == expected

        where:
        raw   | expected
        "ON"  | "on"
        "DIM" | "dim"
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #26 (D2 variant): comparison-operator implicit coercion on
    // blank Rule Machine slot — setLevel("") and setLevel("abc") must not throw
    // -------------------------------------------------------------------------

    // Before D2 fix, `level < 10` on a blank-slot "" / non-numeric string threw
    // GroovyCastException (swallowed silently by the Hubitat sandbox — no log entry,
    // no effect). Under BP28: parseLevelOrNull returns null → setLevel ignores it
    // (no night-light command, no exception, no error log).
    @Unroll
    def "BP26: setLevel('#raw') does not throw on #desc (Core 200S Light)"() {
        given:
        settings.descriptionTextEnable = false

        when: "setLevel called with the non-numeric Rule Machine input"
        driver.setLevel(raw)

        then: "no exception thrown"
        noExceptionThrown()

        and: "no error logged"
        testLog.errors.isEmpty()

        where:
        raw   | desc
        ""    | "empty-string input from Rule Machine blank slot"
        "abc" | "non-numeric string"
    }

    // -------------------------------------------------------------------------
    // BP28 regression guard: a non-numeric setLevel value must NOT switch the
    // night-light off. Core 200S Light's off-form is setNightLight("off"), reached
    // via the `pct < 10` threshold — the broadened off-form RULE40 now covers.
    // Non-vacuity: (a) FAILS on pre-fix (safeIntArg("garbage",0,0,100)->0->`<10`->
    // setNightLight("off")); PASSES post-fix (parseLevelOrNull->null->ignore).
    // (b) guards the explicit-0/low contract so the fix can't over-correct.
    // -------------------------------------------------------------------------

    def "BP28: setLevel('garbage') is ignored — no setNightLight command (Core 200S Light)"() {
        given:
        settings.descriptionTextEnable = false
        testParent.allRequests.clear()

        when: "setLevel called with a non-numeric typo"
        driver.setLevel("garbage")

        then: "no setNightLight command was sent — non-numeric input ignored"
        testParent.allRequests.findAll { it.method == "setNightLight" }.isEmpty()
    }

    def "BP28: setLevel(0) still sends setNightLight('off') (Core 200S Light low/0 contract preserved)"() {
        given:
        settings.descriptionTextEnable = false
        testParent.allRequests.clear()

        when: "setLevel(0) is called — genuine numeric 0 routes through the < 10 band"
        driver.setLevel(0)

        then: "setNightLight('off') was sent (explicit-low off-form still fires)"
        def req = testParent.allRequests.find { it.method == "setNightLight" }
        req != null
        req.data.night_light == "off"
    }

    // -------------------------------------------------------------------------
    // `mode` reflects the cloud night_light value and is a DECLARED attribute — the
    // platform drops same-value emits (isStateChange:false), which is the churn fix
    // (the declaration, not any driver-side gate). update() emits unconditionally,
    // matching every sibling driver.
    // -------------------------------------------------------------------------

    def "update(status) emits the mode reflecting night_light"() {
        given:
        settings.descriptionTextEnable = true

        when: "a status update arrives with a night_light value"
        driver.update([result: [night_light: "dim"], code: 0])

        then: "a mode event was emitted reflecting night_light"
        eventEmitted("mode", "dim")
    }

    // -------------------------------------------------------------------------
    // setNightLight decides success from VeSync's inner result code (data.result.code), not the
    // HTTP status: a refusal (HTTP 200 + non-zero inner code) must not be applied.
    // -------------------------------------------------------------------------

    def "setNightLight refused by VeSync (HTTP 200, inner -1) returns false, emits nothing and records the error"() {
        given:
        settings.descriptionTextEnable = true
        state.mode = "off"
        testParent.requestResponses = [[status: 200, data: [code: 0, msg: "request success",
                                                            result: [code: -1, traceId: "t-inner"], traceId: "t-outer"]]]

        when:
        def ok = driver.setNightLight("on")

        then:
        testParent.allRequests*.method == ["setNightLight"]
        ok == false
        state.mode == "off"
        !testDevice.events.any { it.name in ["mode", "level", "switch"] }
        testLog.errors.any { it.contains("Night light write failed: on") }
        ((state.errorHistory ?: [:]) as Map).values().flatten().any {
            it.msg.contains("Night light write failed: on") && it.ctx?.method == "setNightLight"
        }
    }

    def "setNightLight device-off refusal (inner 11005000) is one WARN, not an ERROR"() {
        given:
        testParent.requestResponses = [[status: 200, data: [code: 0, result: [code: 11005000, traceId: "t"], traceId: "t"]]]

        when:
        def ok = driver.setNightLight("dim")

        then:
        ok == false
        !testDevice.events.any { it.name == "mode" }
        testLog.warns.any { it.toLowerCase().contains("device is off") }
        testLog.errors.isEmpty()
    }

    def "setNightLight with the live success reply shape applies the change"() {
        given:
        testParent.requestResponses = [[status: 200, data: [traceId: "t-outer", msg: "request success",
                                                            result: [traceId: "t-inner", code: 0], code: 0]]]

        when:
        def ok = driver.setNightLight("dim")

        then:
        ok == true
        state.mode == "dim"
        eventEmitted("mode", "dim")
        testLog.errors.isEmpty()
    }
}
