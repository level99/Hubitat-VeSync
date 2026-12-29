package drivers

import spock.lang.Unroll
import support.HubitatSpec
import support.TestDevice

/**
 * Unit tests for VeSyncIntegration.groovy (parent driver).
 *
 * Covers:
 *   Bug Pattern #2  — updateDevices() branches on device type name:
 *                     "Humidifier" in typeName -> getHumidifierStatus
 *                     otherwise              -> getPurifierStatus
 *   Bug Pattern #12 — pref-seed at top of updateDevices()
 *   Bug Pattern #13 — getDevices() re-auth on HTTP 401 / inner auth codes (Issue 3)
 *   sanitize()      — PII redaction: email, accountID, token, password all redacted
 *   deviceType()    — switch recognizes V201S regional variants
 *   Issue 2         — updateDevices() no longer throws MissingPropertyException
 *                     (removed unused `result =` assignment)
 *   Pattern 2       — sendBypassRequest body.deviceRegion reads from getDeviceRegion()
 *                     (preference-backed, Elvis fallback "US" for backwards compat; v2.2)
 *   Section I       — Bug Pattern #14 (schedule()-based poll-cycle recovery + cron-syntax fix):
 *                     setupPollSchedule() seconds-cron (30s, 59s, null-default),
 *                     minutes-cron (60s, 120s, 300s boundaries), non-multiple WARN (90s),
 *                     ensurePollWatchdog() migration + idempotency,
 *                     updateDevices() + sendBypassRequest() integration paths
 *   Section J       — EU region support (v2.2 preview):
 *                     getDeviceRegion() default, EU setting, getApiHost() routing,
 *                     updated() region-change clears token, no-op on same-region save,
 *                     bypassV2 body reflects preference value
 *   Section K       — Model code routing v2.2 audit additions (6 new codes):
 *                     LUH-O451S-WEU, LAP-V201S-AEUR, LAP-V201-AUSR (no-S typo SKU),
 *                     LAP-C202S-WUSR, LAP-V201S-WJP, LAP-C302S-WUSB
 *   Section L       — Bug Pattern #16 (debug auto-disable watchdog, parent):
 *                     updated() timestamp set/clear, ensureDebugWatchdog() no-op below
 *                     threshold, fires above threshold, called from updateDevices()
 *   Section P       — Bug Pattern #19 (existing-child configModule refresh on Resync):
 *                     Core 200S else-branch refreshes configModule/cid/uuid (P1),
 *                     Superior 6000S same coverage (P2), Core 200S Light equip2 (P3),
 *                     name+label preserved (P4), deviceType backfill preserved (P5)
 *
 * ARCHITECTURE NOTE: The parent driver is NOT a child — it runs differently.
 * It calls httpPost (for login/getDevices), not parent.sendBypassRequest.
 * For testing its pure helper methods, we load it as a script and call
 * private/package-accessible methods via Groovy reflection or by invoking
 * them through their public interfaces.
 *
 * We CANNOT easily test the full updateDevices() → httpPost flow here because
 * updateDevices() makes real HTTP calls via httpPost. Instead we:
 *   1. Test deviceType() by calling it directly.
 *   2. Test sanitize() by calling it via logInfo/logDebug which route through it.
 *   3. Test pref-seed in updateDevices() by prepping state and calling it directly,
 *      with httpPost wired to a no-op (it will short-circuit when state.driverReloading is set).
 *
 * For the updateDevices() branching test, we use a targeted approach:
 *   - Wire two mock child devices (one humidifier, one purifier) into state.deviceList
 *   - Wire httpPost (called by sendBypassRequest inside updateDevices) to capture method
 *   - Verify the payload.method differs per device type
 *
 * IMPORTANT: The parent driver calls sendBypassRequest (not parent.sendBypassRequest).
 * Its httpPost is a top-level sandbox global. We wire it via metaClass in HubitatSpec.
 * For the parent driver spec, we OVERRIDE the httpPost mock to capture calls instead
 * of throwing.
 */
// NOTE: deviceType() tests rely on Groovy 3 dynamic dispatch ignoring 'private'.
// Do NOT add @CompileStatic to VeSyncIntegration.groovy or these 12 tests will break.
class VeSyncIntegrationSpec extends HubitatSpec {

    // Captured HTTP POST calls for verifying updateDevices() branching
    List<Map> capturedHttpPosts = []
    List<Map> capturedBypassBodies = []

    /**
     * Minimal stand-in for Hubitat's groovyx.net.http.HttpResponseException.
     * Real Hubitat httpPost THROWS this (it does NOT invoke the success closure)
     * on any non-2xx status, exposing the HTTP status via getResponse()?.status.
     * The BP13 re-auth code detects a thrown 401 through exactly that accessor,
     * so a representative test must THROW this (not call the callback with a 401).
     */
    static class FakeHttpResponseException extends SandboxedException {
        private final int httpStatus
        FakeHttpResponseException(int s) { super("HTTP ${s}"); this.httpStatus = s }
        def getResponse() { return [status: httpStatus] }
    }

    /**
     * Bug Pattern #31: newer Hubitat firmware rejects any metaClass read from driver code at
     * run time. The harness does not enforce the sandbox, so the exceptions these specs throw
     * at the driver reject the read themselves, with the hub's message. A driver catch block
     * that probes e.metaClass then throws, as it does on the hub.
     */
    static class SandboxedException extends RuntimeException {
        SandboxedException(String m) { super(m) }
        @Override
        Object getProperty(String name) {
            if (name == 'metaClass') {
                throw new SecurityException("Subscript property 'metaClass' is not allowed from app or driver code")
            }
            return getMetaClass().getProperty(this, name)
        }
    }

    /** A thrown exception with no getResponse() (a parse error, a driver bug, a reset). */
    static class FakePlainException extends SandboxedException {
        FakePlainException(String m) { super(m) }
    }

    @Override
    String driverSourcePath() {
        "Drivers/Levoit/VeSyncIntegration.groovy"
    }

    @Override
    Map defaultSettings() {
        return [
            descriptionTextEnable: true,
            debugOutput: false,
            verboseDebug: false,
            refreshInterval: 30,
            email: "test@example.com",
            password: "testpassword"
        ]
    }

    /**
     * Override sandbox wiring to customize httpPost for parent driver tests.
     * The parent uses httpPost directly (not via parent.sendBypassRequest),
     * so we need to capture calls without throwing.
     */
    @Override
    protected void wireSandbox(def driverInstance) {
        super.wireSandbox(driverInstance)
        def mc = driverInstance.metaClass
        def self = this

        // Override httpPost to capture the request body (for bypass method verification)
        // and call the closure with a minimal success response.
        mc.httpPost = { Map params, Closure callback ->
            self.capturedHttpPosts << params.clone()
            // Extract the bypass body if present
            if (params.body?.payload) {
                self.capturedBypassBodies << (params.body.clone() as Map)
            }
            // Simulate a minimal success response so the driver's closure body runs
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [
                code: 0,
                result: [
                    code: 0,
                    result: [:],
                    traceId: "test-trace"
                ],
                traceId: "test-trace"
            ]
            callback(fakeResp)
        }

        // getChildDevice: used by updateDevices() to find the child driver object
        // Return a mock child device keyed by DNI from state.deviceList
        mc.getChildDevice = { String dni ->
            self.childDevices[dni]
        }

        // getChildDevices: used by getDevices() cleanup pass
        mc.getChildDevices = { -> [] }

        // addChildDevice: no-op in these tests
        mc.addChildDevice = { String typeName, String dni, Map props ->
            def dev = new TestDevice()
            dev.name = typeName
            self.childDevices[dni] = dev
            dev
        }

        // deleteChildDevice: no-op
        mc.deleteChildDevice = { String dni -> }

        // sendEvent: parent fires heartbeat events
        mc.sendEvent = { Map args -> testDevice.sendEvent(args) }
    }

    // Child device registry for parent test — keyed by DNI
    Map<String, TestDevice> childDevices = [:]

    def setup() {
        capturedHttpPosts = []
        capturedBypassBodies = []
        childDevices = [:]
    }

    // -------------------------------------------------------------------------
    // sanitize() PII redaction
    // -------------------------------------------------------------------------

    def "sanitize() redacts email address from log messages"() {
        given: "driver has a settings.email to redact"
        settings.email = "user@example.com"
        settings.descriptionTextEnable = true

        when: "logInfo is called with a message containing the email"
        // We call logInfo which routes through sanitize().
        // The redacted message goes to testLog.infos.
        driver.logInfo("Login successful for user@example.com")

        then: "log message has email redacted"
        testLog.infos.any { it.contains("[email-redacted]") }
        !testLog.infos.any { it.contains("user@example.com") }
    }

    def "sanitize() redacts state.accountID from log messages"() {
        given:
        settings.descriptionTextEnable = true
        state.accountID = "ACC12345"

        when:
        driver.logInfo("AccountID is ACC12345 and token is XYZ")

        then:
        testLog.infos.any { it.contains("[accountID-redacted]") }
        !testLog.infos.any { it.contains("ACC12345") }
    }

    def "sanitize() redacts state.token from log messages"() {
        given:
        settings.descriptionTextEnable = true
        state.token = "mySecretToken999"

        when:
        driver.logInfo("Token: mySecretToken999")

        then:
        testLog.infos.any { it.contains("[token-redacted]") }
        !testLog.infos.any { it.contains("mySecretToken999") }
    }

    def "sanitize() redacts state.terminalId from log messages (v2.7 — consistent with captureDiagnostics truncation)"() {
        // The captureDiagnosticsFor path truncates terminalId to first 8 chars + ellipsis
        // for privacy. sanitize() must do equivalent redaction in log lines so the two
        // privacy paths stay consistent — a verboseDebug dump of an auth-request body
        // would otherwise leak the full 33-char identifier into shared log captures.
        given:
        settings.descriptionTextEnable = true
        state.terminalId = "2abcdef0123456789abcdef0123456789"

        when:
        driver.logInfo("Outgoing auth body: terminalId=2abcdef0123456789abcdef0123456789 traceId=APP00001")

        then: "the log line contains the redaction marker"
        testLog.infos.any { it.contains("[terminalId-redacted]") }

        and: "the full terminalId does NOT appear verbatim anywhere in the log line"
        !testLog.infos.any { it.contains("2abcdef0123456789abcdef0123456789") }
    }

    def "sanitize() redacts settings.password from log messages"() {
        given:
        settings.descriptionTextEnable = true
        settings.password = "hunter2"

        when:
        driver.logError("Auth failed, password was hunter2")

        then:
        testLog.errors.any { it.contains("[password-redacted]") }
        !testLog.errors.any { it.contains("hunter2") }
    }

    def "sanitize() handles null message gracefully"() {
        when:
        driver.logInfo(null)

        then:
        noExceptionThrown()
    }

    def "sanitize() does not corrupt message when no PII present"() {
        given:
        settings.descriptionTextEnable = true

        when:
        driver.logInfo("Login successful, 3 devices discovered")

        then:
        testLog.infos.any { it.contains("Login successful") && it.contains("3 devices discovered") }
    }

    // -------------------------------------------------------------------------
    // deviceType() — regional variant recognition
    // -------------------------------------------------------------------------

    @Unroll
    def "deviceType() recognizes #code as #expected"() {
        // Single-assertion model-code → dtype recognition. Each row is one model code
        // and its expected internal dtype string. The where: table is the single source
        // of truth for this routing contract; per-row notes preserved from the original
        // individual specs. (The GENERIC fall-through row replaces the former separate
        // method: unknown codes route to the Generic Levoit Diagnostic Driver per v2.0+
        // behavior — was "N/A" pre-Generic, now "GENERIC" so unknown devices get a working
        // Hubitat presence + captureDiagnostics() self-service instead of silent skip.)
        expect:
        driver.deviceType(code) == expected

        where:
        code                | expected
        "LAP-V201S-WUS"     | "V200S"
        "LAP-V201S-WUSR"    | "V200S"
        "LAP-V201S-AASR"    | "V200S"
        "LAP-V201S-WEU"     | "V200S"
        "LAP-V201S-AUSR"    | "V200S"     // Australia variant from TODO
        "Vital200S"         | "V200S"
        "Core200S"          | "200S"
        "Core400S"          | "400S"
        "LEH-S601S-WUS"     | "V601S"     // Superior 6000S
        "LEH-S601S-WUSR"    | "V601S"
        "LEH-S602S-WUS"     | "V601S"     // variant
        "UnknownModel-XYZ"  | "GENERIC"   // unknown → Generic fall-through (LevoitGeneric driver)
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #2: updateDevices() dtype-based routing via deviceMethodFor()
    // (v2.3: routing moved from typeName substring-matching to deviceMethodFor(),
    //  which reads child's stored raw model code via getDataValue("deviceType").)
    // Issue 2: `result = dev.update(...)` was dropped — no longer throws
    //          MissingPropertyException on every poll cycle.
    // -------------------------------------------------------------------------

    def "updateDevices() uses getPurifierStatus for purifier device (Bug Pattern #2)"() {
        given: "state has a purifier device with deviceType data value set"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = ["PURIFIER-CID": "test-config-module"]

        // deviceMethodFor() reads getDataValue("deviceType"), not typeName.
        // Must set the raw model code explicitly so routing resolves correctly.
        def purifierDevice = new TestDevice()
        purifierDevice.typeName = "Levoit Vital 200S Air Purifier"
        purifierDevice.updateDataValue("deviceType", "LAP-V201S-WUS")  // dtype → V200S → getPurifierStatus
        purifierDevice.metaClass.update = { Map st, nl -> true }
        childDevices["PURIFIER-CID"] = purifierDevice

        when:
        driver.updateDevices()

        then: "deviceMethodFor() resolved V200S dtype → getPurifierStatus"
        def purifierBody = capturedBypassBodies.find { b ->
            b.payload?.method == "getPurifierStatus"
        }
        purifierBody != null
    }

    def "updateDevices() uses getHumidifierStatus for humidifier device (Bug Pattern #2)"() {
        given: "state has a humidifier device with deviceType data value set"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = ["HUMIDIFIER-CID": "test-config-module"]

        // deviceMethodFor() reads getDataValue("deviceType") — must set raw model code.
        def humDevice = new TestDevice()
        humDevice.typeName = "Levoit Superior 6000S Humidifier"
        humDevice.updateDataValue("deviceType", "LEH-S601S-WUS")  // dtype → V601S → getHumidifierStatus
        humDevice.metaClass.update = { Map st, nl -> true }
        childDevices["HUMIDIFIER-CID"] = humDevice

        when:
        driver.updateDevices()

        then: "deviceMethodFor() resolved V601S dtype → getHumidifierStatus"
        def humBody = capturedBypassBodies.find { b ->
            b.payload?.method == "getHumidifierStatus"
        }
        humBody != null
    }

    def "updateDevices() correctly branches both devices in same deviceList (Bug Pattern #2)"() {
        given: "state has both a purifier and a humidifier, each with deviceType data value set"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = [
            "PURIFIER-CID":   "config-module-p",
            "HUMIDIFIER-CID": "config-module-h"
        ]

        def purifierDevice = new TestDevice()
        purifierDevice.typeName = "Levoit Core 400S Air Purifier"
        purifierDevice.updateDataValue("deviceType", "LAP-C401S-WJP")  // dtype → 400S → getPurifierStatus
        purifierDevice.metaClass.update = { Map st, nl -> true }
        childDevices["PURIFIER-CID"] = purifierDevice

        def humDevice = new TestDevice()
        humDevice.typeName = "Levoit Superior 6000S Humidifier"
        humDevice.updateDataValue("deviceType", "LEH-S601S-WUS")  // dtype → V601S → getHumidifierStatus
        humDevice.metaClass.update = { Map st, nl -> true }
        childDevices["HUMIDIFIER-CID"] = humDevice

        when:
        driver.updateDevices()

        then: "deviceMethodFor() sent getPurifierStatus for the purifier"
        capturedBypassBodies.any { it.payload?.method == "getPurifierStatus" }

        and: "deviceMethodFor() sent getHumidifierStatus for the humidifier"
        capturedBypassBodies.any { it.payload?.method == "getHumidifierStatus" }
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #12: pref-seed in updateDevices()
    // -------------------------------------------------------------------------

    def "pref-seed fires at top of updateDevices() when descriptionTextEnable is null (Bug Pattern #12)"() {
        given:
        settings.descriptionTextEnable = null
        settings.refreshInterval = 30
        state.deviceList = [:]   // empty — no HTTP calls to sendBypassRequest
        assert !state.prefsSeeded

        when:
        driver.updateDevices()

        then: "pref-seed ran"
        state.prefsSeeded == true
        def seedCall = testDevice.settingsUpdates.find { it.name == "descriptionTextEnable" }
        seedCall != null
        seedCall.value == true
    }

    // -------------------------------------------------------------------------
    // Bug Pattern #13: token-expiry re-auth in sendBypassRequest()
    //
    // Architecture note:
    //   sendBypassRequest() is a method on the parent driver itself. It calls
    //   httpPost() and login() as bare top-level calls (sandbox globals / driver
    //   methods). We override both via the driver's metaClass inside each test's
    //   given: block to inject controlled responses.
    //
    //   login() is a private method on the parent driver. Groovy 3 ignores
    //   private on dynamic dispatch, so we can override it via metaClass the
    //   same way we override httpPost.
    //
    //   Equipment mock: we use a TestDevice as the 'equipment' arg (it provides
    //   getDataValue("cid") and getDataValue("configModule") via the TestDevice
    //   default values).
    //
    //   Closure tracking: sendBypassRequest takes a caller-provided Closure.
    //   We capture what response that closure received by storing it in a local
    //   list that the closure writes to.
    // -------------------------------------------------------------------------

    /**
     * Helper: build a minimal Expando response for httpPost callback.
     * status + data.code shape mirrors what Hubitat's httpPost callback receives.
     */
    private Expando makeResponse(int httpStatus, Integer outerCode, Map resultData = [:]) {
        def r = new Expando()
        r.status = httpStatus
        r.data = [
            code: outerCode,
            result: [code: 0, result: resultData, traceId: "test-trace"],
            traceId: "test-trace"
        ]
        return r
    }

    /** Auth-failure response: HTTP 200, outer code -11001000 (TOKEN_EXPIRED). */
    private Expando authFailure_11001000() {
        def r = new Expando()
        r.status = 200
        r.data = [code: -11001000, result: [:], traceId: "test-trace"]
        return r
    }

    /** Auth-failure response: HTTP 200, outer code -11201000 (PASSWORD_ERROR). */
    private Expando authFailure_11201000() {
        def r = new Expando()
        r.status = 200
        r.data = [code: -11201000, result: [:], traceId: "test-trace"]
        return r
    }

    /** Auth-failure response: HTTP 401 (transport-level). */
    private Expando authFailure_401() {
        def r = new Expando()
        r.status = 401
        r.data = null
        return r
    }

    /** Normal success response used as the retry response. */
    private Expando successResp(Map deviceData = [powerSwitch: 1]) {
        def r = new Expando()
        r.status = 200
        r.data = [
            code: 0,
            result: [code: 0, result: deviceData, traceId: "test-trace"],
            traceId: "test-trace"
        ]
        return r
    }

    def "sendBypassRequest detects HTTP 401 and re-authenticates (Bug Pattern #13)"() {
        given: "httpPost returns 401 on first call, then success on retry"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        // Wire login() to succeed and update state token
        driver.metaClass.login = { ->
            state.token     = "new-token"
            state.accountID = "acc-001"
            true
        }

        // Wire httpPost: first call returns 401, second call returns success
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                callback(authFailure_401())
            } else {
                callback(successResp())
            }
        }

        // The caller's closure records what it receives
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "login() was called once"
        // We can't count login calls directly, but we can verify the token was refreshed
        state.token == "new-token"

        and: "httpPost was called twice (initial + retry)"
        httpPostCallCount == 2

        and: "the caller's closure received the retry's success response (not the 401)"
        closureReceivedResponses.size() == 1
        closureReceivedResponses[0].status == 200
        closureReceivedResponses[0].data?.code == 0

        and: "an info log about re-authentication was emitted"
        testLog.infos.any { it.contains("re-authenticating") }

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')
    }

    def "sendBypassRequest re-authenticates when httpPost THROWS HTTP 401 (Bug Pattern #13 — real Hubitat throw path)"() {
        // The test above delivers a 401 by CALLING the callback with status=401.
        // Real Hubitat httpPost does NOT do that — it THROWS HttpResponseException on
        // a non-2xx status, so effectiveClosure (which only runs on 2xx) never sees the
        // 401. This test throws (representative), proving the catch-block detects the
        // thrown 401 and routes a synthetic response through the same re-auth path.
        // Discriminating: without that catch-block handling, the thrown 401 is logged as
        // a generic error, login() never runs, and state.token stays "old-token".
        given: "httpPost THROWS a 401 on the first call (as real Hubitat does), succeeds on retry"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            state.token = "new-token"; state.accountID = "acc-001"; true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                throw new FakeHttpResponseException(401)  // real Hubitat: throw, do NOT call callback
            }
            callback(successResp())
        }
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "the THROWN 401 triggered re-auth (token refreshed by login())"
        state.token == "new-token"

        and: "httpPost was called twice (initial throw + retry after re-auth)"
        httpPostCallCount == 2

        and: "the caller's closure received the retry's success response"
        closureReceivedResponses.size() == 1
        (closureReceivedResponses[0].status as Integer) == 200

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')
    }

    def "sendBypassRequest does NOT re-auth on a THROWN non-401 (e.g. HTTP 500) (Bug Pattern #13 negative control)"() {
        // A thrown 500 (or any non-401) must NOT trigger re-auth — only a genuine 401 does.
        given: "httpPost throws HTTP 500 on the first call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        int loginCallCount    = 0
        def equip = new TestDevice()

        driver.metaClass.login = { -> loginCallCount++; state.token = "new-token"; true }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            throw new FakeHttpResponseException(500)
        }
        Closure callerClosure = { resp -> }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "login() was never called (500 is not an auth failure)"
        loginCallCount == 0

        and: "no retry occurred"
        httpPostCallCount == 1

        and: "token unchanged"
        state.token == "old-token"
    }

    def "sendBypassRequest detects inner code -11001000 and re-authenticates (Bug Pattern #13)"() {
        given: "httpPost returns HTTP 200 with inner code -11001000 on first call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            state.token = "new-token"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                callback(authFailure_11001000())
            } else {
                callback(successResp())
            }
        }
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "getHumidifierStatus", source: "APP", data: [:]], callerClosure)

        then: "re-auth was triggered"
        state.token == "new-token"

        and: "httpPost was called twice"
        httpPostCallCount == 2

        and: "caller's closure received the retry's success response"
        closureReceivedResponses.size() == 1
        closureReceivedResponses[0].status == 200
        closureReceivedResponses[0].data?.code == 0

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')
    }

    def "sendBypassRequest detects inner code -11201000 and re-authenticates (Bug Pattern #13)"() {
        given: "httpPost returns HTTP 200 with inner code -11201000 (PASSWORD_ERROR) on first call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            state.token = "refreshed-token"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                callback(authFailure_11201000())
            } else {
                callback(successResp())
            }
        }
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "setSwitch", source: "APP", data: [powerSwitch: 1, switchIdx: 0]], callerClosure)

        then: "re-auth triggered and token refreshed"
        state.token == "refreshed-token"

        and: "httpPost called twice"
        httpPostCallCount == 2

        and: "caller's closure received retry success"
        closureReceivedResponses.size() == 1
        closureReceivedResponses[0].data?.code == 0

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')
    }

    def "sendBypassRequest does NOT re-authenticate on inner code -1 -- not an auth failure (Bug Pattern #13 negative control)"() {
        given: "httpPost returns inner code -1 (device-side rejection, e.g. wrong method on humidifier)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "my-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        int loginCallCount    = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            loginCallCount++
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            // Inner code -1: device rejected the method (not an auth failure)
            def r = new Expando()
            r.status = 200
            r.data = [code: -1, result: [:], traceId: "test-trace"]
            callback(r)
        }
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "login() was NOT called"
        loginCallCount == 0

        and: "httpPost was called exactly once (no retry)"
        httpPostCallCount == 1

        and: "caller's closure received the -1 response directly"
        closureReceivedResponses.size() == 1
        closureReceivedResponses[0].data?.code == -1

        and: "no info log about re-authentication"
        !testLog.infos.any { it.contains("re-authenticating") }
    }

    def "sendBypassRequest does NOT recurse when login fails (Bug Pattern #13)"() {
        given: "login() returns false; caller's closure should receive original auth-failure response"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-001"
        int httpPostCallCount = 0
        int loginCallCount    = 0
        List<Object> closureReceivedResponses = []
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            loginCallCount++
            false  // login fails
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            callback(authFailure_11001000())
        }
        Closure callerClosure = { resp -> closureReceivedResponses << resp }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "login() was attempted exactly once"
        loginCallCount == 1

        and: "httpPost was called exactly once (no retry after failed login)"
        httpPostCallCount == 1

        and: "caller's closure received the original auth-failure response"
        closureReceivedResponses.size() == 1
        closureReceivedResponses[0].data?.code == -11001000

        and: "an error log about re-auth failure was emitted"
        testLog.errors.any { it.contains("Re-auth failed") }

        and: "state.reAuthInProgress is cleared after login failure"
        !state.containsKey('reAuthInProgress')
    }

    // -------------------------------------------------------------------------
    // H1 re-auth cooldown at the sendBypassRequest site (distinct from the getDevices site).
    // The command path has its OWN effectiveClosure with its OWN `&& !reAuthCooldownActive()`
    // gate; the getDevices-path specs don't exercise it. While a recent login failure is on
    // record (cooldown active), an auth-failure command response must NOT trigger a re-login.
    // NON-VACUITY: removing the `&& !reAuthCooldownActive()` clause from the sendBypassRequest
    // effectiveClosure makes login() fire on the auth-failure below -> loginCallCount 1, RED.
    // -------------------------------------------------------------------------

    def "sendBypassRequest does NOT re-auth while within the cooldown after a failed login (H1)"() {
        given: "a recent login failure is on record (cooldown active) and the command hits an auth failure"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-cooldown-bp"
        state.lastAuthFailAt = driver.now()   // cooldown window active (elapsed 0 < 15 min)
        int loginCallCount    = 0
        int httpPostCallCount = 0
        def equip = new TestDevice()

        driver.metaClass.login = { -> loginCallCount++; false }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            callback(authFailure_401())
        }
        Closure callerClosure = { resp -> }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "login() was NOT called -- the cooldown suppressed the command-path re-auth"
        loginCallCount == 0

        and: "no retry httpPost fired (the request was not re-attempted)"
        httpPostCallCount == 1
    }

    def "state.reAuthInProgress is cleared after successful re-auth (Bug Pattern #13)"() {
        given: "normal re-auth flow"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "old-token"
        state.accountID = "acc-001"
        def equip = new TestDevice()
        Boolean reAuthInProgressDuringRetry = null  // captured mid-retry

        driver.metaClass.login = { ->
            state.token = "fresh-token"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (state.reAuthInProgress == null || !state.reAuthInProgress) {
                // First call (no guard yet, or guard cleared): trigger auth failure
                callback(authFailure_11001000())
            } else {
                // Second call happens while reAuthInProgress == true (guard is set inside the closure)
                reAuthInProgressDuringRetry = state.reAuthInProgress
                callback(successResp())
            }
        }
        Closure callerClosure = { resp -> /* consume */ }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "guard was set during the retry (confirms finally block timing)"
        // reAuthInProgress was true when the retry httpPost was executing
        reAuthInProgressDuringRetry == true

        and: "guard is cleared after sendBypassRequest returns"
        !state.containsKey('reAuthInProgress')
    }

    def "state.reAuthInProgress is cleared after login failure (Bug Pattern #13 finally semantics)"() {
        given:
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-001"
        def equip = new TestDevice()

        driver.metaClass.login = { ->
            // Simulate login throwing an unexpected exception
            throw new RuntimeException("Network unreachable")
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(authFailure_11001000())
        }
        Closure callerClosure = { resp -> /* consume */ }

        when: "login() throws — the finally block must still clear the flag"
        // The outer try/catch in sendBypassRequest wraps everything, so
        // an exception from login() inside the closure will bubble up.
        // We expect the finally in the effectiveClosure to clear the flag
        // even when login() throws.
        try {
            driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)
        } catch (ignored) { /* exception expected when login throws */ }

        then: "state.reAuthInProgress is cleared despite login() throwing"
        !state.containsKey('reAuthInProgress')
    }

    def "sendBypassRequest re-auth: retry request uses refreshed token in params (Bug Pattern #13)"() {
        given: "verify that params.body.token and params.headers.tk are updated before retry"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "token-v1"
        state.accountID = "acc-001"
        def equip = new TestDevice()
        String tokenUsedOnRetry = null
        String tkHeaderOnRetry  = null
        int callCount = 0

        driver.metaClass.login = { ->
            state.token     = "token-v2"
            state.accountID = "acc-001"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callCount++
            if (callCount == 1) {
                callback(authFailure_11001000())
            } else {
                // Capture what token was in the params on the retry call
                tokenUsedOnRetry = params.body?.token
                tkHeaderOnRetry  = params.headers?.tk
                callback(successResp())
            }
        }
        Closure callerClosure = { resp -> /* consume */ }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], callerClosure)

        then: "the retry used the refreshed token in both body and header"
        tokenUsedOnRetry == "token-v2"
        tkHeaderOnRetry  == "token-v2"
    }

    // -------------------------------------------------------------------------
    // getDevices() Bug Pattern #13 extension — auth-failure retry (Issue 3)
    //
    // Architecture note:
    //   getDevices() is non-private (package-default): it is invoked as a
    //   string-literal handler via runIn(2, "getDevices") by the BP17 self-heal,
    //   and Hubitat's scheduler cannot reach a private method through the MOP
    //   (enforced by RULE52). It is wrapped in retryableHttp("getDevices", 3)
    //   which simply invokes the closure — the wrapper does not complicate these
    //   auth-retry tests.
    //
    //   The success response must include resp.data.result.list or getDevices()
    //   will short-circuit with a "No list in response result" error log. We
    //   provide a minimal devices-list response (empty list) for the retry path.
    //
    //   state.accountID / state.token must be set so getDevices() can build
    //   its request body before calling httpPost. If either is null, the body
    //   will contain null values — not an error for these auth-retry specs.
    // -------------------------------------------------------------------------

    /** Minimal success response for getDevices() — includes the required result.list field. */
    private Expando getDevicesSuccess() {
        def r = new Expando()
        r.status = 200
        r.data = [
            code: 0,
            result: [
                code: 0,
                list: [],
                total: 0
            ],
            traceId: "test-trace"
        ]
        return r
    }

    def "getDevices() re-authenticates on HTTP 401 and retries (Issue 3 / Bug Pattern #13)"() {
        // A1: golden retry path — HTTP 401 triggers re-auth, retry succeeds
        given: "httpPost returns 401 on first call, then a valid devices-list response on second call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30  // success path calls runIn(5 * (int)settings.refreshInterval, ...) — must be non-null
        state.token     = "old-token"
        state.accountID = "acc-001"
        state.prefsSeeded = true
        int httpPostCallCount = 0
        int loginCallCount    = 0

        driver.metaClass.login = { ->
            loginCallCount++
            state.token     = "new-token"
            state.accountID = "acc-001"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                callback(authFailure_401())
            } else {
                callback(getDevicesSuccess())
            }
        }

        when:
        def result = driver.getDevices()

        then: "login() was invoked exactly once between the two httpPost calls"
        loginCallCount == 1

        and: "httpPost was called twice (initial + retry after re-auth)"
        httpPostCallCount == 2

        and: "the retry used the refreshed token in both body and header"
        // The driver mutates params.body.token and params.headers.tk before retry.
        // We verify the side-effect: state.token was updated by our login() mock.
        state.token == "new-token"

        and: "state.reAuthInProgress is cleared after successful retry"
        !state.containsKey('reAuthInProgress')

        and: "getDevices() returned true (retry succeeded)"
        result == true
    }

    def "getDevices() re-authenticates when httpPost THROWS HTTP 401 (Issue 3 / Bug Pattern #13 — real Hubitat throw path)"() {
        // As with sendBypassRequest, the A1 test above delivers a 401 by CALLING the
        // callback — real Hubitat THROWS on a non-2xx, so effectiveClosure never sees it.
        // This test throws (representative), proving the getDevices() catch-block detects
        // the thrown 401 and routes it through the re-auth path. Discriminating: without
        // that handling, the throw propagates to retryableHttp's catch, login() never runs,
        // and getDevices() returns false.
        given: "httpPost THROWS a 401 on the first call (as real Hubitat does), succeeds on retry"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "old-token"
        state.accountID = "acc-001"
        state.prefsSeeded = true
        int httpPostCallCount = 0
        int loginCallCount    = 0

        driver.metaClass.login = { ->
            loginCallCount++
            state.token = "new-token"; state.accountID = "acc-001"; true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                throw new FakeHttpResponseException(401)  // real Hubitat: throw, do NOT call callback
            }
            callback(getDevicesSuccess())
        }

        when:
        def result = driver.getDevices()

        then: "login() was invoked exactly once (re-auth triggered by the THROWN 401)"
        loginCallCount == 1

        and: "httpPost was called twice (initial throw + retry after re-auth)"
        httpPostCallCount == 2

        and: "the retry used the refreshed token"
        state.token == "new-token"

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')

        and: "getDevices() returned true (retry succeeded)"
        result == true
    }

    def "getDevices() re-throws a THROWN non-401 so retryableHttp handling is unchanged (Bug Pattern #13 negative control)"() {
        // A thrown non-401 (e.g. 500) must NOT be swallowed by the 401 handler — it must
        // propagate to retryableHttp's catch (which logs + returns false). login() must not run.
        given: "httpPost throws HTTP 500 on every call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "old-token"
        state.accountID = "acc-001"
        state.prefsSeeded = true
        int httpPostCallCount = 0
        int loginCallCount    = 0

        driver.metaClass.login = { -> loginCallCount++; state.token = "new-token"; true }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            throw new FakeHttpResponseException(500)
        }

        when:
        def result = driver.getDevices()

        then: "login() was never called (500 is not an auth failure)"
        loginCallCount == 0

        and: "token unchanged and getDevices returned false"
        state.token == "old-token"
        result == false
    }

    // -------------------------------------------------------------------------------------
    // Bug Pattern #31: the parent's exception handlers must not read e.metaClass. The thrown
    // exceptions below reject that read the way the hub sandbox does (SandboxedException),
    // so each spec checks the handler's behaviour with the read gone: the 401 re-auth path,
    // the plain-exception log + record path, and that nothing escapes.
    // -------------------------------------------------------------------------------------

    private List bp31Recorded() {
        ((state.errorHistory ?: [:]) as Map).values().flatten() as List
    }

    def "BP31 harness: the sandboxed fake exceptions reject a metaClass read like the hub"() {
        // Fidelity check for the specs below: if this stopped throwing, a handler that still
        // reads e.metaClass would pass them on the harness while failing on the hub.
        when:
        def ex = new FakePlainException("x")
        ex.metaClass
        then:
        def se = thrown(SecurityException)
        se.message.contains("Subscript property 'metaClass' is not allowed")

        when:
        def ex2 = new FakeHttpResponseException(401)
        ex2['metaClass']
        then:
        thrown(SecurityException)

        and: "ordinary reads still work"
        new FakePlainException("m").message == "m"
        new FakeHttpResponseException(401).getResponse().status == 401
    }

    def "BP31 sendBypassRequest: a thrown 401 still re-authenticates and retries"() {
        given:
        state.token = "old-token"; state.accountID = "acc-001"
        int posts = 0
        int logins = 0
        List got = []
        driver.metaClass.login = { -> logins++; state.token = "new-token"; true }
        driver.metaClass.httpPost = { Map params, Closure cb ->
            posts++
            if (posts == 1) throw new FakeHttpResponseException(401)
            cb(successResp())
        }

        when:
        def ok = driver.sendBypassRequest(new TestDevice(), [method: "getPurifierStatus", source: "APP", data: [:]], { r -> got << r })

        then: "no exception escaped, re-auth ran once, the retry's reply reached the caller"
        ok == true
        logins == 1
        posts == 2
        got.size() == 1
        state.token == "new-token"
        !state.containsKey('reAuthInProgress')
    }

    def "BP31 sendBypassRequest: a plain exception is logged and recorded, and nothing escapes"() {
        given:
        int logins = 0
        driver.metaClass.login = { -> logins++; true }
        driver.metaClass.httpPost = { Map params, Closure cb -> throw new FakePlainException("bp31-plain-boom") }

        when:
        def ok = driver.sendBypassRequest(new TestDevice(), [method: "getPurifierStatus", source: "APP", data: [:]], { r -> })

        then: "returns false without throwing, no re-auth"
        ok == false
        logins == 0

        and: "the ORIGINAL error is logged and recorded, not a sandbox rejection"
        testLog.errors.any { it.contains("sendBypassRequest:") && it.contains("bp31-plain-boom") }
        bp31Recorded().any { it.msg.contains("bp31-plain-boom") && it.ctx?.method == "sendBypassRequest" }
        !testLog.errors.any { it.contains("metaClass") }
    }

    def "BP31 sendBypassRequest: the recorded error is sanitized (email and token redacted)"() {
        // recordError's contract: the caller sanitizes. The exception text can carry
        // account data (a request echoed in an error), so the ring-buffer copy must not.
        given:
        state.token = "tok-bp31-secret"; state.accountID = "acc-bp31-id"
        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new FakePlainException("bad reply for user@example.com token=tok-bp31-secret acc=acc-bp31-id")
        }

        when:
        driver.sendBypassRequest(new TestDevice(), [method: "getPurifierStatus", source: "APP", data: [:]], { r -> })
        def recs = bp31Recorded().findAll { it.ctx?.method == "sendBypassRequest" }

        then:
        recs.size() == 1
        recs[0].msg.contains("[email-redacted]")
        recs[0].msg.contains("[token-redacted]")
        recs[0].msg.contains("[accountID-redacted]")
        !recs[0].msg.contains("user@example.com")
        !recs[0].msg.contains("tok-bp31-secret")
        !recs[0].msg.contains("acc-bp31-id")
    }

    def "BP31 retryableHttp: the recorded error is sanitized (email and token redacted)"() {
        given:
        state.token = "tok-bp31-secret"

        when:
        driver.retryableHttp("login", 1) { throw new FakePlainException("for user@example.com tk=tok-bp31-secret") }
        def recs = bp31Recorded().findAll { it.ctx?.method == "retryableHttp" }

        then:
        recs.size() == 1
        recs[0].msg.contains("[email-redacted]")
        recs[0].msg.contains("[token-redacted]")
        !recs[0].msg.contains("user@example.com")
        !recs[0].msg.contains("tok-bp31-secret")
    }

    def "BP31 getDevices: a thrown 401 still re-authenticates and retries"() {
        given:
        settings.refreshInterval = 30
        state.token = "old-token"; state.accountID = "acc-001"; state.prefsSeeded = true
        int posts = 0
        int logins = 0
        driver.metaClass.login = { -> logins++; state.token = "new-token"; true }
        driver.metaClass.httpPost = { Map params, Closure cb ->
            posts++
            if (posts == 1) throw new FakeHttpResponseException(401)
            cb(getDevicesSuccess())
        }

        when:
        def result = driver.getDevices()

        then:
        logins == 1
        posts == 2
        result == true
        state.token == "new-token"
        !state.containsKey('reAuthInProgress')
    }

    def "BP31 getDevices: a plain exception reaches retryableHttp and records the ORIGINAL error"() {
        given:
        settings.refreshInterval = 30
        state.token = "old-token"; state.accountID = "acc-001"; state.prefsSeeded = true
        int logins = 0
        driver.metaClass.login = { -> logins++; true }
        driver.metaClass.httpPost = { Map params, Closure cb -> throw new FakePlainException("bp31-getdevices-boom") }

        when:
        def result = driver.getDevices()

        then: "returns false, no re-auth"
        result == false
        logins == 0

        and: "the recorded error names the original exception, not a sandbox rejection"
        bp31Recorded().any { it.msg.startsWith("getDevices:") && it.msg.contains("bp31-getdevices-boom") }
        !bp31Recorded().any { it.msg.contains("metaClass") }
    }

    def "BP31 retryableHttp: an exception with getResponse() still hands the HTTP status to checkHttpResponse"() {
        given:
        List checked = []
        driver.metaClass.checkHttpResponse = { action, resp -> checked << [action, resp?.status]; false }

        when:
        def ok = driver.retryableHttp("login", 1) { throw new FakeHttpResponseException(401) }

        then: "returns false without throwing; the error is recorded; the 401 reached checkHttpResponse"
        ok == false
        bp31Recorded().any { it.msg.startsWith("login:") && it.ctx?.method == "retryableHttp" }
        checked == [["login", 401]]
    }

    def "BP31 retryableHttp: a plain exception is logged and recorded, with no response to check"() {
        given:
        List checked = []
        driver.metaClass.checkHttpResponse = { action, resp -> checked << [action, resp]; false }

        when:
        def ok = driver.retryableHttp("login", 1) { throw new FakePlainException("bp31-retry-boom") }

        then:
        ok == false
        testLog.errors.any { it.contains("login:") && it.contains("bp31-retry-boom") }
        bp31Recorded().any { it.msg.contains("bp31-retry-boom") && it.ctx?.method == "retryableHttp" }
        checked.isEmpty()
        !testLog.errors.any { it.contains("Could not parse error response") }
    }

    def "BP31 updateDevices: an exception escaping a device's poll is logged AND recorded for that device"() {
        given:
        settings.refreshInterval = 30
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        state.deviceList = ["esc-cid": "cm"]
        def dev = new TestDevice()
        dev.typeName = "Levoit Vital 200S Air Purifier"
        dev.updateDataValue("deviceType", "LAP-V201S-WUS")
        childDevices["esc-cid"] = dev
        driver.metaClass.sendBypassRequest = { equip, Map payload, Closure cb ->
            throw new FakePlainException("bp31-escaped-poll")
        }

        when:
        driver.updateDevices()

        then: "the log line is kept"
        testLog.errors.any { it.contains("bp31-escaped-poll") }

        and: "the error is recorded under the device's slot, so its captureDiagnostics shows it"
        def slot = (((state.errorHistory ?: [:]) as Map)["esc-cid"] ?: []) as List
        slot.any { it.msg.contains("bp31-escaped-poll") && it.ctx?.method == "updateDevices" }
    }

    def "getDevices() re-authenticates on inner code -11001000 and retries (Issue 3 / Bug Pattern #13)"() {
        // A2: inner-code auth failure — HTTP 200 with code -11001000 triggers re-auth + retry
        given: "httpPost returns HTTP 200 with inner code -11001000 (TOKEN_EXPIRED) on first call"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30  // success path calls runIn(5 * (int)settings.refreshInterval, ...) — must be non-null
        state.token     = "stale-token"
        state.accountID = "acc-002"
        state.prefsSeeded = true
        int httpPostCallCount = 0
        int loginCallCount    = 0

        driver.metaClass.login = { ->
            loginCallCount++
            state.token = "refreshed-token"
            true
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            if (httpPostCallCount == 1) {
                callback(authFailure_11001000())
            } else {
                callback(getDevicesSuccess())
            }
        }

        when:
        def result = driver.getDevices()

        then: "login() was invoked (isAuthFailure covers both HTTP-401 and inner -11001000)"
        loginCallCount == 1

        and: "httpPost was called twice"
        httpPostCallCount == 2

        and: "state.reAuthInProgress is cleared"
        !state.containsKey('reAuthInProgress')

        and: "getDevices() returned true"
        result == true
    }

    def "getDevices() does NOT retry when login() fails (Issue 3 / Bug Pattern #13)"() {
        // A3: re-auth failure — first call returns 401, login() returns false, no retry
        given: "login() returns false; no retry httpPost should occur"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-003"
        state.prefsSeeded = true
        int httpPostCallCount = 0
        int loginCallCount    = 0

        driver.metaClass.login = { ->
            loginCallCount++
            false  // re-auth fails
        }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            callback(authFailure_401())
        }

        when:
        def result = driver.getDevices()

        then: "login() was attempted exactly once"
        loginCallCount == 1

        and: "httpPost was called exactly once (no retry after failed login)"
        httpPostCallCount == 1

        and: "state.reAuthInProgress is cleared (finally semantics preserved)"
        !state.containsKey('reAuthInProgress')

        and: "getDevices() returned false (retry never happened)"
        result == false

        and: "an error log was emitted about re-auth failure"
        testLog.errors.any { it.contains("Re-auth failed") }
    }

    // -------------------------------------------------------------------------
    // Pattern 2 — deviceRegion in sendBypassRequest body (v2.2: preference-backed)
    // Regional routing is binary (US/EU). getDeviceRegion() reads settings?.deviceRegion
    // with "US" as the Elvis-fallback for backwards compatibility on existing installs.
    // The @Field DEVICE_REGION constant was removed in v2.2 -- this spec validates the
    // new preference-backed path still supplies "US" when preference is absent.
    // -------------------------------------------------------------------------

    def "sendBypassRequest body carries deviceRegion 'US' when preference is unset (Pattern 2 -- backwards compat)"() {
        // B: deviceRegion preference absent → getDeviceRegion() returns "US" via Elvis fallback.
        // Verifies backwards-compatibility for existing installs that were upgraded without
        // explicitly setting the new preference.
        given: "deviceRegion preference is absent (simulates pre-v2.2 install)"
        settings.remove('deviceRegion')
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.token     = "tok-b"
        state.accountID = "acc-b"
        def equip = new TestDevice()
        capturedBypassBodies.clear()

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "the request body carries deviceRegion 'US' (Elvis fallback -- no preference set)"
        capturedBypassBodies.size() == 1
        capturedBypassBodies[0].deviceRegion == "US"
    }

    def "sendBypassRequest body carries current APP_VERSION (regression guard against silent appVersion drift)"() {
        // Pins the contract that the bypassV2 request body carries the current APP_VERSION
        // constant. VeSync periodically tightens server-side appVersion validation; a silent
        // bump (or a drift across call-sites) is a class of regression worth pinning. The
        // canonical value lives in @Field static final APP_VERSION in the parent driver --
        // if that constant changes, this spec must be updated in the same diff.
        given: "a valid auth state and the bypassV2 capture wiring (from wireSandbox())"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.token     = "tok-appv"
        state.accountID = "acc-appv"
        def equip = new TestDevice()
        capturedBypassBodies.clear()

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "the request body carries the current APP_VERSION value"
        capturedBypassBodies.size() == 1
        capturedBypassBodies[0].appVersion == "5.6.60"
    }

    // -------------------------------------------------------------------------
    // Pattern 2 — getLocationTimeZone() honours hub timezone in sendBypassRequest
    // -------------------------------------------------------------------------

    def "sendBypassRequest uses hub timezone from location when available (Pattern 2 / getLocationTimeZone)"() {
        // C1: hub timezone is honoured — mock location.timeZone.ID to "America/Chicago"
        // and verify body.timeZone and headers.tz both carry the hub's zone, not the default.
        // Null-location fallback is exercised in spec C2 below.
        given: "hub's location exposes timezone 'America/Chicago'"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.token     = "tok-tz"
        state.accountID = "acc-tz"
        def equip = new TestDevice()

        // Override getLocation to return an object whose timeZone.ID is "America/Chicago"
        def fakeTimeZone = new Expando()
        fakeTimeZone.ID = "America/Chicago"
        def fakeLocation = new Expando()
        fakeLocation.timeZone = fakeTimeZone
        driver.metaClass.getLocation = { -> fakeLocation }

        // Capture the raw httpPost params so we can inspect both body and headers
        List<Map> rawPosts = []
        driver.metaClass.httpPost = { Map params, Closure callback ->
            rawPosts << params
            if (params.body?.payload) {
                capturedBypassBodies << (params.body.clone() as Map)
            }
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [
                code: 0,
                result: [code: 0, result: [:], traceId: "test-trace"],
                traceId: "test-trace"
            ]
            callback(fakeResp)
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "body.timeZone reflects the hub's configured timezone"
        rawPosts.size() == 1
        rawPosts[0].body?.timeZone == "America/Chicago"

        and: "headers.tz also reflects the hub's configured timezone"
        rawPosts[0].headers?.tz == "America/Chicago"
    }

    def "getLocationTimeZone() falls back to DEFAULT_TIME_ZONE when hub location is null (Pattern 2)"() {
        // C2: null-location fallback — getLocation() returns null → getLocationTimeZone()
        // must return DEFAULT_TIME_ZONE ("America/Los_Angeles").
        //
        // The parent driver is the only consumer of getLocation() in this file;
        // overriding it to return null does not cascade NPEs to child drivers.
        given: "hub location is null (no location configured)"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.token     = "tok-c2"
        state.accountID = "acc-c2"
        def equip = new TestDevice()

        // Override getLocation to simulate hub with no location configured
        driver.metaClass.getLocation = { -> null }

        // Capture raw httpPost params to inspect body and headers
        List<Map> rawPosts = []
        driver.metaClass.httpPost = { Map params, Closure callback ->
            rawPosts << params
            if (params.body?.payload) {
                capturedBypassBodies << (params.body.clone() as Map)
            }
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [
                code: 0,
                result: [code: 0, result: [:], traceId: "test-trace"],
                traceId: "test-trace"
            ]
            callback(fakeResp)
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "body.timeZone falls back to the DEFAULT_TIME_ZONE constant"
        rawPosts.size() == 1
        rawPosts[0].body?.timeZone == "America/Los_Angeles"

        and: "headers.tz also falls back to the DEFAULT_TIME_ZONE constant"
        rawPosts[0].headers?.tz == "America/Los_Angeles"
    }

    // -------------------------------------------------------------------------
    // D: isLevoitClimateDevice() — Generic-driver dispatch filter
    //
    // This filter prevents non-Levoit VeSync devices (Etekcity plugs, Cosori
    // air fryers, etc.) from getting a malfunctioning Generic Levoit child.
    // Only devices whose model codes carry LAP-/LEH-/LV- prefixes, or one of
    // the legacy literal names (Core200S etc.), are attached as Generic.
    // -------------------------------------------------------------------------

    def "isLevoitClimateDevice() returns true for Levoit purifier/humidifier codes (D1)"(String code) {
        // D1: positive path — all known Levoit climate-class prefixes and literals.
        expect:
        driver.isLevoitClimateDevice(code) == true

        where:
        code << [
            "LAP-V201S-WUS",    // Vital 200S (US)
            "LAP-C601S-WEU",    // Core 600S (EU)
            "LEH-S601S-WUS",    // Superior 6000S (US)
            "LEH-S602S-WUSR",   // Superior 6000S variant
            "LV-PUR131S",       // older Levoit purifier
            "LV-RH131S",        // older Levoit humidifier
            "Core200S",         // legacy literal recognized by deviceType()
            "Core400S",
            "Vital200S"
        ]
    }

    def "isLevoitClimateDevice() returns false for non-Levoit VeSync device codes (D2)"(String code) {
        // D2: negative path — Etekcity, Cosori, and non-prefix codes should be
        // skipped so they never receive a malfunctioning Generic Levoit child.
        expect:
        driver.isLevoitClimateDevice(code) == false

        where:
        code << [
            "WS-WHM01",     // Etekcity smart switch
            "ESW15-USA",    // Etekcity smart plug
            "ESO15-TB",     // Etekcity outdoor outlet
            "CS158-AF",     // Cosori air fryer
            null,
            "",
            "unknown-thing"
        ]
    }

    // D3 (v2.0): asserted fan prefixes (LTF-/LPF-) returned false from
    // isLevoitClimateDevice(). SUPERSEDED by G1 in v2.1 which asserts the
    // opposite (now returns true) since the v2.1 release adds proper fan
    // drivers and extends the whitelist. D3 deleted to avoid same-input/
    // opposite-assertion test contradiction.

    // -------------------------------------------------------------------------
    // E: Defensive addChildDevice validation + self-heal pass
    //
    // Live-test finding: addChildDevice may return a non-null phantom handle if
    // the DNI was recently deleted and Hubitat's platform purge has not yet
    // completed. The parent now re-fetches via getChildDevice to confirm the
    // device is actually queryable before calling updateDataValue.
    //
    // updateDevices() now runs a self-heal pass early in its body that removes
    // state.deviceList entries whose getChildDevice returns null, so orphaned
    // polls clean themselves up between forceReinitialize calls.
    //
    // Architecture note for wireSandbox:
    //   addChildDevice is wired in wireSandbox to return a TestDevice AND register
    //   it in childDevices[dni] so getChildDevice can find it. For the phantom test
    //   (E1) we need addChildDevice to return a TestDevice but getChildDevice to
    //   return null for that same DNI — simulating a phantom handle. We override
    //   both inside each spec's given: block.
    // -------------------------------------------------------------------------

    def "getDevices() phantom addChildDevice: logError emitted and updateDataValue skipped (E1)"() {
        // E1: addChildDevice returns a non-null TestDevice (phantom), but getChildDevice
        // subsequently returns null for the same cid. The parent must log an error
        // and skip updateDataValue (the phantom handle must not be written to).
        given: "VeSync account returns one V601S device"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-e1"
        state.accountID = "acc-e1"
        state.prefsSeeded = true
        def phantomDevice = new TestDevice()
        int updateDataValueCallCount = 0
        phantomDevice.metaClass.updateDataValue = { String k, String v -> updateDataValueCallCount++ }

        // addChildDevice: returns the phantom but does NOT register it in childDevices.
        // getChildDevice will therefore return null for this cid (simulating a phantom).
        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            // Deliberately do NOT put it in childDevices[dni] -- platform phantom
            phantomDevice
        }
        // getChildDevice: returns null for the phantom cid, real device for any other
        driver.metaClass.getChildDevice = { String dni ->
            childDevices[dni]  // phantomDevice is not in childDevices, so returns null
        }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [
                            deviceType  : "LEH-S601S-WUS",
                            deviceName  : "My Humidifier",
                            cid         : "phantom-cid-001",
                            configModule: "LEH-S601S-configModule",
                            uuid        : "uuid-phantom-001",
                            macID       : "AA:BB:CC:DD:EE:01"
                        ]
                    ],
                    total: 1
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "logError was called mentioning the phantom cid"
        testLog.errors.any { it =~ /addChildDevice for My Humidifier .* appeared to succeed but the device is not queryable/ }

        and: "updateDataValue was NOT called on the phantom handle"
        updateDataValueCallCount == 0
    }

    def "updateDevices() self-heal removes stale cid from state.deviceList (E2)"() {
        // E2: state.deviceList contains two entries — one has a live child device, one is
        // a ghost (getChildDevice returns null). updateDevices() should remove the ghost
        // and log an INFO message. The live entry must remain intact.
        given: "state.deviceList has one ghost cid and one real cid"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = true
        state.prefsSeeded = true
        state.deviceList = [
            "vsaqGhost": "config-ghost",
            "vsaqReal":  "config-real"
        ]

        // Wire a real child device for vsaqReal, null for vsaqGhost
        def realDevice = new TestDevice()
        realDevice.typeName = "Levoit Vital 200S Air Purifier"
        realDevice.metaClass.update = { Map st, nl -> true }
        childDevices["vsaqReal"] = realDevice
        // vsaqGhost intentionally absent from childDevices -> getChildDevice returns null

        when:
        driver.updateDevices()

        then: "the ghost cid is removed from state.deviceList"
        !state.deviceList.containsKey("vsaqGhost")

        and: "the real cid is still present in state.deviceList"
        state.deviceList.containsKey("vsaqReal")

        and: "an INFO log was emitted identifying the stale entry"
        testLog.infos.any { it.contains("Removing stale device tracking entry for vsaqGhost") }
    }

    def "updateDevices() self-heal also removes the paired -nl entry for a stale cid (E3)"() {
        // E3: when a ghost cid has a paired night-light (-nl) entry in state.deviceList,
        // both must be removed by the self-heal pass.
        given: "state.deviceList has a ghost cid plus its -nl companion"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = true
        state.prefsSeeded = true
        state.deviceList = [
            "vsaqGhost":     "config-ghost",
            "vsaqGhost-nl":  "config-ghost-nl"
        ]
        // Neither vsaqGhost nor vsaqGhost-nl is in childDevices (both ghosts)
        // The self-heal loop only iterates non-nl keys, but on finding vsaqGhost null
        // it must also remove vsaqGhost-nl.

        when:
        driver.updateDevices()

        then: "the ghost cid is removed"
        !state.deviceList.containsKey("vsaqGhost")

        and: "the paired -nl entry is also removed"
        !state.deviceList.containsKey("vsaqGhost-nl")
    }

    def "getDevices() poll-list (state.deviceList) membership is derived from DTYPE_REGISTRY (registry SSOT)"() {
        // Finding 3 regression guard: the poll-tracking map (newList -> state.deviceList) is built
        // by testing `DTYPE_REGISTRY.containsKey(dtype)`, NOT a parallel hardcoded dtype allowlist.
        // Any dtype that is a DTYPE_REGISTRY key must land in state.deviceList (so it is polled);
        // the 200S night-light COMPOSITE (base + "-nl") and the GENERIC-but-climate fallback remain
        // explicit exceptions that must still populate.
        //
        // Non-vacuity (orchestrator both-ways): if the fold breaks so a registry dtype is dropped
        // from the poll-list (e.g. reverting to a hardcoded allowlist that omits one), the
        // corresponding "reg-*" cid below is absent from state.deviceList -> this goes RED.
        given: "VeSync returns two registry-dtype devices, a 200S composite, and a GENERIC-climate device"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-f3"
        state.accountID = "acc-f3"
        state.prefsSeeded = true

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [deviceType: "LEH-S601S-WUS", deviceName: "Sup 6000S", cid: "reg-v601s",
                         configModule: "cfg-v601s", uuid: "uuid-v601s", macID: "AA:00:00:00:00:01"],
                        [deviceType: "LAP-V201S-WUS", deviceName: "Vital 200S", cid: "reg-v200s",
                         configModule: "cfg-v200s", uuid: "uuid-v200s", macID: "AA:00:00:00:00:02"],
                        [deviceType: "LAP-C201S-WUSR", deviceName: "Core 200S", cid: "core-200s",
                         configModule: "cfg-200s", uuid: "uuid-200s", macID: "AA:00:00:00:00:03"],
                        [deviceType: "LAP-BAY-MAX01S", deviceName: "Mystery Levoit", cid: "generic-climate",
                         configModule: "cfg-generic", uuid: "uuid-generic", macID: "AA:00:00:00:00:04"]
                    ],
                    total: 4
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "both registry-dtype devices are tracked for polling"
        state.deviceList.containsKey("reg-v601s")   // V601S is a DTYPE_REGISTRY key
        state.deviceList.containsKey("reg-v200s")   // V200S is a DTYPE_REGISTRY key

        and: "the 200S night-light composite populates both its base and its -nl companion"
        state.deviceList.containsKey("core-200s")
        state.deviceList.containsKey("core-200s-nl")

        and: "the GENERIC-but-climate device still populates"
        state.deviceList.containsKey("generic-climate")
    }

    // -------------------------------------------------------------------------
    // F: deviceType() — v2.1 new model codes
    //
    // Each new driver introduced in v2.1 has one or more model codes that must
    // resolve to the correct internal dtype string in the parent's switch block.
    // -------------------------------------------------------------------------

    @Unroll
    def "deviceType() recognizes v2.1 model code #code as #expected"() {
        // Section F: v2.1 new-driver model codes. Single-assertion recognition; the where:
        // table is the single source of truth. Per-row notes preserved from the original
        // individual specs (e.g. LUH-O601S-WUS shares the OasisMist 450S driver because it
        // maps to the same pyvesync class VeSyncHumid200300S; LPF-R432S-AEU is the real
        // code — pyvesync's fixture has a LPF-R423S typo).
        expect:
        driver.deviceType(code) == expected

        where:
        code               | expected
        "LAP-V102S-WUS"    | "V100S"        // Vital 100S, US
        "LAP-V102S-AEUR"   | "V100S"        // Vital 100S, EU regional variant
        "Classic300S"      | "A601S"        // Classic 300S Humidifier (literal)
        "LUH-A601S-WUSB"   | "A601S"        // Classic 300S Humidifier, US variant
        "LUH-O451S-WUS"    | "O451S"        // OasisMist 450S, primary US code
        "LUH-O601S-WUS"    | "O451S"        // OasisMist 600S US — shares 450S driver (same pyvesync class)
        "LTF-F422S-WUS"    | "TOWERFAN"     // Tower Fan, US
        "LPF-R432S-AEU"    | "PEDESTALFAN"  // Pedestal Fan, EU (real code; pyvesync fixture typo is LPF-R423S)
    }

    // -------------------------------------------------------------------------
    // G: isLevoitClimateDevice() — v2.1 fan prefix additions
    //
    // v2.0 intentionally excluded LTF-* and LPF-* to avoid Generic children
    // being created before proper fan drivers existed. v2.1 adds proper fan
    // drivers and enables these prefixes in the whitelist. Spec D3 (which
    // asserted false for these codes) is now superseded by G1 (asserts true).
    // -------------------------------------------------------------------------

    def "isLevoitClimateDevice() returns true for LTF- and LPF- fan codes in v2.1 (G1)"(String code) {
        // G1: v2.1 adds Tower Fan (LTF-*) and Pedestal Fan (LPF-*) to the whitelist.
        // These were excluded in v2.0 (see spec D3 -- now superseded for these codes).
        // Any future unknown LTF-/LPF- model code falls through to Generic rather than
        // being skipped as non-Levoit.
        expect:
        driver.isLevoitClimateDevice(code) == true

        where:
        code << [
            "LTF-F422S-WUS",    // Tower Fan (US) -- specific known code
            "LTF-F422S-WUSR",   // Tower Fan (US refurb)
            "LTF-F999X-WUS",    // hypothetical future Tower Fan -- generic LTF- prefix match
            "LPF-R432S-AEU",    // Pedestal Fan (EU) -- specific known code
            "LPF-R432S-AUS",    // Pedestal Fan (AU)
            "LPF-R999X-WUS"     // hypothetical future Pedestal Fan -- generic LPF- prefix match
        ]
    }

    // -------------------------------------------------------------------------
    // H: updateDevices() method routing — dtype-based (v2.3 refactor)
    //
    // Routing is now done via deviceMethodFor(child), which reads the child's
    // stored raw model code (getDataValue("deviceType")), maps it through
    // deviceType() to a dtype string, then dispatches dtype → API method.
    // typeName is no longer used for routing — tests must set updateDataValue
    // ("deviceType", rawModelCode) to exercise the correct branch.
    //
    // Tower Fan   -> getTowerFanStatus  (dtype TOWERFAN)
    // Pedestal Fan -> getFanStatus      (dtype PEDESTALFAN)
    // Humidifiers -> getHumidifierStatus (dtypes V601S/A601S/O451S/A602S/D301S)
    // All others  -> getPurifierStatus  (all purifier dtypes + GENERIC)
    // -------------------------------------------------------------------------

    @Unroll
    def "updateDevices() routes #typeName (#rawCode) to #expectedMethod (#caseId)"() {
        // H1-H5 collapsed: single-device dtype routing. Each row sets up one child carrying
        // a raw model code, calls updateDevices(), and asserts the resolved poll method
        // appears in the captured bypass bodies. The where: table is the single source of
        // truth for the per-device routing contract. (H6 combined multi-device routing and
        // H7 map-default fallback remain separate specs — different assertion shapes.)
        given: "state has one device with deviceType data value set"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = [(cid): "test-config-module"]

        def dev = new TestDevice()
        dev.typeName = typeName
        dev.updateDataValue("deviceType", rawCode)
        dev.metaClass.update = { Map st, nl -> true }
        childDevices[cid] = dev

        when:
        driver.updateDevices()

        then: "deviceMethodFor() resolved the dtype to the expected poll method"
        capturedBypassBodies.any { it.payload?.method == expectedMethod }

        where:
        caseId | cid              | typeName                              | rawCode           | expectedMethod
        "H1"   | "TOWERFAN-CID"   | "Levoit Tower Fan"                    | "LTF-F422S-WUS"   | "getTowerFanStatus"     // dtype → TOWERFAN
        "H2"   | "PEDESTALFAN-CID"| "Levoit Pedestal Fan"                 | "LPF-R432S-AEU"   | "getFanStatus"          // dtype → PEDESTALFAN
        "H3"   | "V100S-CID"      | "Levoit Vital 100S Air Purifier"      | "LAP-V102S-WUS"   | "getPurifierStatus"     // dtype → V100S → default branch
        "H4"   | "A601S-CID"      | "Levoit Classic 300S Humidifier"      | "LUH-A601S-WUSB"  | "getHumidifierStatus"   // dtype → A601S
        "H5"   | "O451S-CID"      | "Levoit OasisMist 450S Humidifier"    | "LUH-O451S-WUS"   | "getHumidifierStatus"   // dtype → O451S
    }

    def "updateDevices() routes all 5 v2.1 devices correctly in a single deviceList (H6 -- combined)"() {
        given: "state has all 5 new v2.1 device types, each with deviceType data value set"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = [
            "V100S-CID":      "cm-v100s",
            "A601S-CID":      "cm-a601s",
            "O451S-CID":      "cm-o451s",
            "TOWERFAN-CID":   "cm-towerfan",
            "PEDESTAL-CID":   "cm-pedestal"
        ]

        // Each device must carry the raw model code so deviceMethodFor() can resolve
        // the correct dtype via deviceType(). typeName is no longer used for routing.
        [
            ["V100S-CID",    "Levoit Vital 100S Air Purifier",    "LAP-V102S-WUS"],
            ["A601S-CID",    "Levoit Classic 300S Humidifier",    "LUH-A601S-WUSB"],
            ["O451S-CID",    "Levoit OasisMist 450S Humidifier",  "LUH-O451S-WUS"],
            ["TOWERFAN-CID", "Levoit Tower Fan",                   "LTF-F422S-WUS"],
            ["PEDESTAL-CID", "Levoit Pedestal Fan",                "LPF-R432S-AEU"]
        ].each { cid, tn, rawCode ->
            def dev = new TestDevice()
            dev.typeName = tn
            dev.updateDataValue("deviceType", rawCode)
            dev.metaClass.update = { Map st, nl -> true }
            childDevices[cid] = dev
        }

        when:
        driver.updateDevices()

        then: "getPurifierStatus was used for Vital 100S"
        capturedBypassBodies.any { it.payload?.method == "getPurifierStatus" }

        and: "getHumidifierStatus was used for Classic 300S"
        capturedBypassBodies.count { it.payload?.method == "getHumidifierStatus" } >= 1

        and: "getTowerFanStatus was used for Tower Fan"
        capturedBypassBodies.any { it.payload?.method == "getTowerFanStatus" }

        and: "getFanStatus was used for Pedestal Fan"
        capturedBypassBodies.any { it.payload?.method == "getFanStatus" }

        and: "exactly 5 bypass requests were made"
        capturedBypassBodies.size() == 5
    }

    def "getDevices() skips non-Levoit device -- no addChildDevice call, INFO log emitted, cid absent from deviceList (D4)"() {
        // D4: integration test — a non-Levoit device on the VeSync account (here an
        // Etekcity smart switch) must not trigger addChildDevice and must not appear
        // in state.deviceList. An INFO-level skip log must be emitted so the user
        // understands why the device has no Hubitat child.
        given: "VeSync account returns one non-Levoit device (Etekcity WS-WHM01)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-d4"
        state.accountID = "acc-d4"
        state.prefsSeeded = true
        int addChildDeviceCallCount = 0

        // Override addChildDevice to count invocations (parent wireSandbox installs a
        // no-op that returns a TestDevice; we override here to also count calls).
        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            addChildDeviceCallCount++
            def dev = new TestDevice()
            dev.name = typeName
            childDevices[dni] = dev
            dev
        }

        // httpPost: return a device list containing only the Etekcity device.
        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [
                            deviceType  : "WS-WHM01",
                            deviceName  : "Kitchen Plug",
                            cid         : "etk-001",
                            configModule: "EtekcitySwitch",
                            uuid        : "uuid-etk-001",
                            macID       : "AA:BB:CC:DD:EE:FF"
                        ]
                    ],
                    total: 1
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "no addChildDevice call was made for the non-Levoit device"
        addChildDeviceCallCount == 0

        and: "an INFO log was emitted explaining the skip"
        testLog.infos.any { it.contains("Skipping unsupported device type: WS-WHM01") }

        and: "the device's cid is absent from state.deviceList"
        !(state.deviceList?.containsKey("etk-001"))
    }

    // -------------------------------------------------------------------------
    // RULE22 parity: every code recognized by deviceType() is also whitelisted
    // by isLevoitClimateDevice(). One canonical exemplar per deviceType() branch.
    // If this fails, either isLevoitClimateDevice() is missing an entry or
    // deviceType() added a new branch without updating the whitelist.
    // -------------------------------------------------------------------------

    @Unroll
    def "isLevoitClimateDevice covers every code recognized by deviceType: #code (RULE22 parity)"() {
        expect: "both methods agree: code is Levoit AND deviceType returns a non-null type"
        driver.isLevoitClimateDevice(code) == true
        driver.deviceType(code) != null

        where:
        code << [
            // LAP-* purifiers — Core and Vital lines
            "LAP-C201S-AUSR",       // Core 200S
            "LAP-C301S-WJP",        // Core 300S
            "LAP-C401S-WUSR",       // Core 400S
            "LAP-C601S-WUS",        // Core 600S
            "LAP-V201S-WUS",        // Vital 200S
            "LAP-V102S-WUS",        // Vital 100S
            // LEH-* humidifiers — Superior 6000S (regex branch)
            "LEH-S601S-WUS",        // Superior 6000S
            // LUH-* humidifiers — Classic 300S + OasisMist 450S
            "LUH-A601S-WUSB",       // Classic 300S (LUH-* literal)
            "LUH-O451S-WUS",        // OasisMist 450S
            "LUH-O601S-WUS",        // OasisMist 450S variant
            // LTF-* fans
            "LTF-F422S-WUS",        // Tower Fan
            // LPF-* fans
            "LPF-R432S-AEU",        // Pedestal Fan
            // Literal device names (older firmware)
            "Core200S",
            "Core300S",
            "Core400S",
            "Core600S",
            "Vital200S",
            "Classic300S",          // Added alongside LUH-* gap fix; some firmware reports this literal
        ]
    }

    // -------------------------------------------------------------------------
    // H7: TYPENAME_TO_METHOD map default fallback
    //
    // Any child whose typeName does not contain "Tower Fan", "Pedestal Fan", or
    // "Humidifier" must fall through to DEFAULT_POLL_METHOD ("getPurifierStatus").
    // The Generic Levoit Diagnostic Driver ("Levoit Generic Device") is the
    // canonical example: it contains none of the routing substrings, so the
    // parent polls it with getPurifierStatus. This is documented in the driver
    // readme as a known limitation for humidifier-shape Generic devices.
    // -------------------------------------------------------------------------

    def "updateDevices() falls back to getPurifierStatus for Generic Levoit Device (H7 -- map default)"() {
        // H7: TYPENAME_TO_METHOD.find returns null for "Levoit Generic Device" (no matching
        // key substring) → Elvis operator picks DEFAULT_POLL_METHOD = "getPurifierStatus".
        // Bit-identical to the old if-chain's else branch for the same typeName.
        given: "state has a Generic Levoit device"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.deviceList = ["GENERIC-CID": "test-config-module"]

        def genericDevice = new TestDevice()
        genericDevice.typeName = "Levoit Generic Device"
        genericDevice.metaClass.update = { Map st, nl -> true }
        childDevices["GENERIC-CID"] = genericDevice

        when:
        driver.updateDevices()

        then: "the bypass request body used getPurifierStatus (DEFAULT_POLL_METHOD fallback)"
        capturedBypassBodies.any { it.payload?.method == "getPurifierStatus" }

        and: "no other poll method was used"
        !capturedBypassBodies.any { it.payload?.method == "getHumidifierStatus" }
        !capturedBypassBodies.any { it.payload?.method == "getTowerFanStatus" }
        !capturedBypassBodies.any { it.payload?.method == "getFanStatus" }
    }

    // =========================================================================
    // Section I — Bug Pattern #14: schedule()-based poll-cycle recovery
    //
    // Validates that the BP14 fix (replacing recursive runIn() with schedule()
    // cron) correctly arms persistent polling, self-heals pre-v2.2 installs,
    // and is idempotent once migrated.
    //
    // Also covers the cron-syntax branching fix:
    // Quartz seconds-field range is 0-59; "0/N * * * * ?" is invalid for N >= 60.
    // setupPollSchedule() branches:
    //   interval < 60  => "0/${interval} * * * * ?" (seconds-resolution)
    //   interval >= 60 => "0 */${interval/60} * * * ?" (minutes-resolution)
    //
    // I1  — 30s (seconds cron, golden path / default)
    // I2  — null interval defaults to 30s seconds cron
    // I3  — pre-v2.2 migration
    // I4  — idempotency
    // I5  — 60s boundary (first value needing minutes cron)
    // I6  — 120s (minutes cron, 2-minute interval)
    // I7  — updateDevices() integration
    // I8  — sendBypassRequest() integration
    // I9  — 300s (minutes cron, 5-minute interval, README-recommended max)
    // I10 — 59s boundary (last valid seconds-resolution value)
    // I11 — 90s (non-multiple of 60: fires at 1min with WARN)
    //
    // NOTE: subscribe() and unsubscribe() are NOT used in the corrected BP14
    // implementation (they are app-only APIs; Bug Pattern #15). The HubitatSpec
    // base mock throws MissingMethodException for both. Any driver code that
    // accidentally re-introduces subscribe() calls will fail these specs.
    // =========================================================================

    def "setupPollSchedule() arms cron with correct interval and sets scheduleVersion (I1 -- golden path 30s)"() {
        // I1: normal operation -- setupPollSchedule() must register a seconds-resolution cron
        // for the default 30s interval (< 60) and set state.scheduleVersion = "2.2".
        given: "refreshInterval is 30 seconds (default, < 60 -- uses seconds-resolution cron)"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with the correct cron and handler"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0/30 * * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() uses minutes-resolution cron for interval == 60 (I5 -- 60s boundary)"() {
        // I5: seconds-field range is 0-59; "0/60 * * * * ?" is invalid Quartz cron.
        // For interval >= 60 the driver must switch to minutes-resolution cron.
        // 60s => "0 */1 * * * ?" (every 1 minute).
        given: "refreshInterval is 60 seconds (boundary: first value requiring minutes cron)"
        settings.refreshInterval = 60
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with minutes-resolution cron '0 */1 * * * ?'"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0 */1 * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "no WARN was emitted (60 is a clean multiple of 60)"
        testLog.warns.isEmpty()

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() uses minutes-resolution cron for interval == 120 (I6 -- 2-minute interval)"() {
        // I6: 120s => "0 */2 * * * ?" (every 2 minutes).
        // Verifies that the minutes divisor is computed correctly for the 2-minute case.
        given: "refreshInterval is 120 seconds"
        settings.refreshInterval = 120
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with cron '0 */2 * * * ?'"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0 */2 * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "no WARN was emitted (120 is a clean multiple of 60)"
        testLog.warns.isEmpty()

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() uses minutes-resolution cron for interval == 300 (I9 -- 5-minute interval)"() {
        // I9: 300s => "0 */5 * * * ?" (every 5 minutes).
        // README recommends 300s for low-traffic installs -- must produce valid cron.
        given: "refreshInterval is 300 seconds (README-recommended maximum)"
        settings.refreshInterval = 300
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with cron '0 */5 * * * ?'"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0 */5 * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "no WARN was emitted (300 is a clean multiple of 60)"
        testLog.warns.isEmpty()

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() uses seconds-resolution cron for interval == 59 (I10 -- boundary below 60)"() {
        // I10: 59s is the last value in the valid seconds-field range.
        // Must use "0/59 * * * * ?" (seconds-resolution), not minutes cron.
        given: "refreshInterval is 59 seconds (boundary: last value using seconds cron)"
        settings.refreshInterval = 59
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with seconds-resolution cron '0/59 * * * * ?'"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0/59 * * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() emits WARN for non-multiple-of-60 interval >= 60 (I11 -- imprecise interval)"() {
        // I11: interval 90s is not a multiple of 60. Driver must still arm a valid cron
        // (firing every floor(90/60)=1 minute) but emit a WARN so the user can correct it.
        // This prevents silent polling at a different rate than the user configured.
        // log.warn() routes through HubitatSpec's TestLog.warns -- no special mock needed.
        given: "refreshInterval is 90 seconds (non-multiple of 60)"
        settings.refreshInterval = 90
        settings.descriptionTextEnable = false

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was still called with floor(90/60)=1 minute cron"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0 */1 * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "a WARN was emitted mentioning the configured interval and the actual firing rate"
        testLog.warns.any { it.contains("90") && it.contains("1 minute") }

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "setupPollSchedule() defaults to 30s when refreshInterval is null (I2 -- null interval)"() {
        // I2: null-guard -- when refreshInterval is absent (first install before settings commit),
        // setupPollSchedule() must default to 30s rather than NPE.
        given: "refreshInterval is not configured"
        settings.remove('refreshInterval')

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.setupPollSchedule()

        then: "schedule() was called with the 30-second default cron"
        scheduleCalls.size() == 1
        scheduleCalls[0][0] == "0/30 * * * * ?"
        scheduleCalls[0][1] == "updateDevices"

        and: "state.scheduleVersion is set to '2.2'"
        state.scheduleVersion == "2.2"
    }

    def "ensurePollWatchdog() migrates pre-v2.2 install on first call (I3 -- migration)"() {
        // I3: pre-v2.2 install -- state.scheduleVersion is absent.
        // ensurePollWatchdog() must call setupPollSchedule() and log a migration message.
        // After migration, state.scheduleVersion == "2.2".
        // No subscribe() call must be made (Bug Pattern #15 -- app-only API).
        given: "state has no scheduleVersion (simulates pre-v2.2 install)"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = true
        state.remove('scheduleVersion')

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.ensurePollWatchdog()

        then: "schedule() was called (setupPollSchedule ran)"
        !scheduleCalls.isEmpty()
        scheduleCalls.any { it[1] == "updateDevices" }

        and: "state.scheduleVersion is now '2.2'"
        state.scheduleVersion == "2.2"

        and: "a migration INFO log was emitted"
        testLog.infos.any { it.contains("BP14 migration") }

        and: "no exception was thrown (no subscribe() call hit the fail-fast mock)"
        noExceptionThrown()
    }

    def "ensurePollWatchdog() is idempotent when scheduleVersion is already '2.2' (I4 -- idempotency)"() {
        // I4: already-migrated install -- ensurePollWatchdog() must be a no-op on second call.
        // schedule() must NOT be called again; a double schedule() would create a second
        // concurrent cron chain on top of the existing one.
        given: "state.scheduleVersion already set to '2.2' (already migrated)"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.scheduleVersion = "2.2"

        int scheduleCallCount = 0
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCallCount++
        }

        when: "ensurePollWatchdog called twice"
        driver.ensurePollWatchdog()
        driver.ensurePollWatchdog()

        then: "schedule() was not called (no migration needed)"
        scheduleCallCount == 0

        and: "no migration log was emitted"
        !testLog.infos.any { it.contains("BP14 migration") }
    }

    def "updateDevices() calls ensurePollWatchdog() after pref-seed (I7 -- integration)"() {
        // I7: integration test -- verifies that updateDevices() triggers the migration
        // path when state.scheduleVersion is absent (pre-v2.2 install scenario).
        // pref-seed fires first (state.prefsSeeded set), watchdog fires second.
        given: "pre-v2.2 state: scheduleVersion absent, deviceList empty (no HTTP calls)"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.prefsSeeded = true
        state.remove('scheduleVersion')
        state.deviceList = [:]

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.updateDevices()

        then: "schedule() was called by ensurePollWatchdog()"
        scheduleCalls.any { it[1] == "updateDevices" }

        and: "state.scheduleVersion is now '2.2' (migrated)"
        state.scheduleVersion == "2.2"

        and: "no exception thrown (no subscribe() call hit the fail-fast mock)"
        noExceptionThrown()
    }

    def "sendBypassRequest() calls ensurePollWatchdog() and migrates pre-v2.2 installs (I8 -- direct-command migration)"() {
        // I8: direct-command migration path -- a user or Rule sends a device command while
        // polling is dead (post-reboot, pre-v2.2 cron). sendBypassRequest must call
        // ensurePollWatchdog() so polling is resurrected without user clicking Save Preferences.
        given: "pre-v2.2 state: scheduleVersion absent, driverReloading cleared"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        state.remove('scheduleVersion')
        state.remove('driverReloading')
        state.token     = "tok-i8"
        state.accountID = "acc-i8"
        def equip = new TestDevice()

        List<List<String>> scheduleCalls = []
        driver.metaClass.schedule = { String cronExpr, String handler ->
            scheduleCalls << [cronExpr, handler]
        }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "schedule() was called by ensurePollWatchdog() inside sendBypassRequest()"
        scheduleCalls.any { it[1] == "updateDevices" }

        and: "state.scheduleVersion is now '2.2' (migrated)"
        state.scheduleVersion == "2.2"

        and: "no exception thrown (no subscribe() call hit the fail-fast mock)"
        noExceptionThrown()
    }

    // =========================================================================
    // Section J — EU region support (v2.2 preview)
    //
    // Validates the getDeviceRegion() / getApiHost() helpers, the deviceRegion
    // preference, the updated() region-change handler, and the bypassV2 body
    // field reflection.
    //
    // EU support ships as preview -- no EU hardware live-verified.
    // These specs exercise the code paths without real network calls.
    // =========================================================================

    def "getDeviceRegion() returns 'US' when deviceRegion preference is unset (J1 -- default)"() {
        // J1: Elvis fallback -- when the deviceRegion preference has not been set (e.g. fresh
        // install or pre-v2.2 upgrade where the pref didn't exist), getDeviceRegion() must
        // return "US" so existing installs are unaffected.
        given: "deviceRegion preference is absent"
        settings.remove('deviceRegion')

        expect: "getDeviceRegion() returns 'US'"
        driver.getDeviceRegion() == "US"
    }

    def "getDeviceRegion() reads 'EU' from settings when preference is set (J2 -- EU setting)"() {
        // J2: preference read path -- when the user has set deviceRegion to "EU" in the
        // driver preferences, getDeviceRegion() must return that value.
        given: "deviceRegion preference is set to EU"
        settings.deviceRegion = "EU"

        expect: "getDeviceRegion() returns 'EU'"
        driver.getDeviceRegion() == "EU"
    }

    def "getApiHost() returns correct host for each region (J3 -- routing)"(String region, String expectedHost) {
        // J3: routing helper -- getApiHost() maps "US" to smartapi.vesync.com and
        // "EU" to smartapi.vesync.eu per pyvesync const.py. Any value other than
        // "EU" falls through to the US host (safe default).
        given: "deviceRegion preference is set"
        settings.deviceRegion = region

        expect: "getApiHost() returns the correct VeSync cloud host"
        driver.getApiHost() == expectedHost

        where:
        region | expectedHost
        "US"   | "smartapi.vesync.com"
        "EU"   | "smartapi.vesync.eu"
        null   | "smartapi.vesync.com"    // null → Elvis → "US" → US host
    }

    def "updated() clears state.token and state.accountID when region changes (J4 -- region-change handler)"(String fromRegion, String toRegion) {
        // J4: region-change handler -- when the user switches regions in either direction
        // (US→EU or EU→US), the stored token and accountID are invalid (cross-region tokens
        // are rejected by the VeSync API). updated() must clear both and log an INFO message.
        // initialize() is called via runIn(15) and is not exercised here (mocked to no-op).
        // Both directions are tested via the where: table to guard against asymmetric logic.
        given: "driver was previously using fromRegion, now switching to toRegion"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.deviceRegion = toRegion
        settings.refreshInterval = 30
        state.lastRegion  = fromRegion
        state.token       = "${fromRegion.toLowerCase()}-region-token"
        state.accountID   = "acc-${fromRegion.toLowerCase()}-001"

        // Stub out runIn and unschedule to prevent real scheduling side-effects
        driver.metaClass.runIn   = { int delay, String handler -> /* no-op */ }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }
        driver.metaClass.pauseExecution = { Long ms -> /* no-op */ }

        when:
        driver.updated()

        then: "state.token is cleared"
        !state.containsKey('token')

        and: "state.accountID is cleared"
        !state.containsKey('accountID')

        and: "state.lastRegion is updated to the new region"
        state.lastRegion == toRegion

        and: "an INFO log was emitted naming both the old and new region"
        testLog.infos.any { it.contains("region changed") && it.contains(fromRegion) && it.contains(toRegion) }

        where:
        fromRegion | toRegion
        "US"       | "EU"
        "EU"       | "US"
    }

    def "updated() does NOT clear state.token when region is unchanged (J5 -- no-op for same-region save)"() {
        // J5: no-op path -- when the user clicks Save Preferences without changing the region,
        // updated() must NOT clear the stored token. Clearing the token on every save would
        // force an unnecessary re-login on every preference change.
        given: "driver region is already US, no region change"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        settings.deviceRegion = "US"
        settings.refreshInterval = 30
        state.lastRegion  = "US"
        state.token       = "valid-us-token"
        state.accountID   = "acc-us-002"

        driver.metaClass.runIn   = { int delay, String handler -> /* no-op */ }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }
        driver.metaClass.pauseExecution = { Long ms -> /* no-op */ }

        when:
        driver.updated()

        then: "state.token is preserved (no region change, no re-login needed)"
        state.token == "valid-us-token"

        and: "state.accountID is preserved"
        state.accountID == "acc-us-002"

        and: "no region-change INFO log was emitted"
        !testLog.infos.any { it.contains("region changed") }
    }

    def "updated() does NOT clear token on first-ever save when state.lastRegion is null (J7 -- first-save guard)"() {
        // J7: null-lastRegion guard -- on a fresh install or the very first updated() call
        // after a hub restore, state.lastRegion is null (no prior region recorded).
        // The guard `if (state.lastRegion != null && ...)` must skip the clear-and-relogin
        // path so users aren't forced to re-authenticate on first setup.
        // state.lastRegion must be set to the current preference value afterwards so that
        // subsequent region changes are detected correctly.
        given: "fresh install: state.lastRegion absent, token already populated (e.g. from a prior session)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.deviceRegion = "EU"
        settings.refreshInterval = 30
        state.remove('lastRegion')          // simulate first-ever save
        state.token     = "pre-existing-token"
        state.accountID = "pre-existing-acc"

        driver.metaClass.runIn   = { int delay, String handler -> /* no-op */ }
        driver.metaClass.unschedule = { Object[] args -> /* no-op */ }
        driver.metaClass.pauseExecution = { Long ms -> /* no-op */ }

        when:
        driver.updated()

        then: "token is NOT cleared (first-save guard skips the clear)"
        state.token == "pre-existing-token"

        and: "accountID is NOT cleared"
        state.accountID == "pre-existing-acc"

        and: "state.lastRegion is now seeded with the current preference value"
        state.lastRegion == "EU"

        and: "no region-change INFO log was emitted"
        !testLog.infos.any { it.contains("region changed") }
    }

    def "sendBypassRequest body.deviceRegion reflects the configured preference value (J6 -- body field)"() {
        // J6: bypassV2 body field -- the body sent to sendBypassRequest must carry the
        // getDeviceRegion() value in body.deviceRegion. Tested for both US (default/explicit)
        // and EU.
        given: "deviceRegion preference is set to EU"
        settings.deviceRegion = "EU"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.token     = "tok-j6"
        state.accountID = "acc-j6"
        state.scheduleVersion = "2.2"   // skip watchdog migration in this test
        def equip = new TestDevice()
        capturedBypassBodies.clear()

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "the request body carries deviceRegion 'EU' matching the preference"
        capturedBypassBodies.size() == 1
        capturedBypassBodies[0].deviceRegion == "EU"
    }

    // =========================================================================
    // Section K — Model code routing: v2.2 audit additions
    //
    // Regional / variant model codes added to deviceType() by the pyvesync audits.
    // All map to existing dtypes and existing drivers -- no new driver behavior.
    // Tests are a single parameterized spec so the where: table is the single source
    // of truth for the routing contract.
    //
    // LAP-C301S-WAAA, LAP-C302S-WGC: Core 300S region variants now enumerated by
    // pyvesync 3.4.2 device_map.py under the same VeSyncAirBypass class as the other
    // 300S codes; routed to "300S" rather than falling through to Generic.
    // =========================================================================

    def "deviceType() routes v2.2 audit model codes to correct dtype (K1)"(String code, String expected) {
        // K1: parameterized routing table for all 6 codes added in the v2.2 pyvesync audit.
        // Each row is a model code → expected dtype assertion.
        //
        // LAP-V201-AUSR (no S after V201): intentional typo SKU -- this is the literal code
        // the VeSync API emits for AU-market V201S hardware per pyvesync device_map.py.
        // The missing S is NOT a test typo; do not "fix" it.
        expect:
        driver.deviceType(code) == expected

        where:
        code                | expected
        "LUH-O451S-WEU"    | "O451S"   // EU OasisMist 450S -- same VeSyncHumid200300S class
        "LAP-V201S-AEUR"   | "V200S"   // EU V201S variant -- same VeSyncAirBypass class
        "LAP-V201-AUSR"    | "V200S"   // AU V201S: no-S typo SKU as emitted by VeSync API
        "LAP-C202S-WUSR"   | "200S"    // US Core 200S variant -- same VeSyncAirBypass class
        "LAP-V201S-WJP"    | "V200S"   // Japan V201S variant -- same VeSyncAirBypass class
        "LAP-C302S-WUSB"   | "300S"    // US Core 300S bundle SKU -- same VeSyncAirBypass class
        "LAP-C301S-WAAA"   | "300S"    // Core 300S region variant -- pyvesync 3.4.2 VeSyncAirBypass class
        "LAP-C302S-WGC"    | "300S"    // Core 300S region variant -- pyvesync 3.4.2 VeSyncAirBypass class
    }

    // =========================================================================
    // Section L — Bug Pattern #16: debug auto-disable watchdog (parent)
    //
    // runIn(1800, "logDebugOff") in updated() is in-memory only. After a hub
    // reboot settings.debugOutput persists true but the runIn timer evaporates.
    // ensureDebugWatchdog() detects that condition and self-heals within one poll.
    //
    // Tests:
    //   L1 — updated() records state.debugEnabledAt when debug enabled
    //   L2 — updated() clears state.debugEnabledAt when debug disabled
    //   L3 — ensureDebugWatchdog() no-ops when debugOutput is false
    //   L4 — ensureDebugWatchdog() no-ops when elapsed < 30 min
    //   L5 — ensureDebugWatchdog() fires and disables when elapsed >= 30 min
    //   L6 — updateDevices() calls ensureDebugWatchdog() (integration)
    // =========================================================================

    def "updated() records state.debugEnabledAt when debugOutput is enabled (L1)"() {
        // L1: when the user enables debug and saves preferences, updated() must
        // record a timestamp so the watchdog can measure elapsed time post-reboot.
        given: "debugOutput is true"
        settings.debugOutput = true
        settings.refreshInterval = 30

        when:
        driver.updated()

        then: "state.debugEnabledAt is set to a recent timestamp"
        state.debugEnabledAt != null
        // Within 5 seconds of now() -- not checking exact value, just presence
        Math.abs(driver.now() - (state.debugEnabledAt as Long)) < 5000
    }

    def "updated() clears state.debugEnabledAt when debugOutput is disabled (L2)"() {
        // L2: when the user disables debug, updated() must remove debugEnabledAt
        // so the watchdog does not fire on a stale timestamp from a prior enable.
        given: "state has a prior timestamp and debugOutput is now false"
        state.debugEnabledAt = driver.now() - (60 * 60 * 1000)  // 60 min ago
        settings.debugOutput = false
        settings.refreshInterval = 30

        when:
        driver.updated()

        then: "state.debugEnabledAt is removed"
        !state.containsKey("debugEnabledAt")
    }

    def "ensureDebugWatchdog() is a no-op when debugOutput is false (L3)"() {
        // L3: watchdog should short-circuit immediately when debug is off.
        // No updateSetting call should be made.
        given:
        settings.debugOutput = false
        state.debugEnabledAt = driver.now() - (2 * 60 * 60 * 1000)  // 2 hours ago

        when:
        driver.ensureDebugWatchdog()

        then: "no setting update triggered"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall == null
    }

    def "ensureDebugWatchdog() is a no-op when elapsed time is less than 30 min (L4)"() {
        // L4: within the 30-min window, watchdog must not fire.
        // This ensures a fresh debug enable is not immediately killed.
        given: "debug enabled 10 min ago (within window)"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (10 * 60 * 1000)  // 10 min ago

        when:
        driver.ensureDebugWatchdog()

        then: "no updateSetting call (watchdog did not fire)"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall == null

        and: "no BP16 log emitted"
        !testLog.infos.any { it.contains("BP16") }
    }

    def "ensureDebugWatchdog() disables debug when elapsed >= 30 min (L5)"() {
        // L5: core BP16 behavior — when debugOutput has been true for >30 min
        // (runIn timer evaporated post-reboot), watchdog auto-disables it.
        given: "debug was enabled 35 min ago (past the 30-min threshold)"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        state.debugEnabledAt = driver.now() - (35 * 60 * 1000)  // 35 min ago

        when:
        driver.ensureDebugWatchdog()

        then: "updateSetting called to disable debugOutput"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall != null
        debugCall.value == false

        and: "state.debugEnabledAt is cleared"
        !state.containsKey("debugEnabledAt")

        and: "BP16 INFO log emitted with the expected token"
        testLog.infos.any { it.contains("BP16 watchdog") }
    }

    def "updateDevices() calls ensureDebugWatchdog() during poll cycle (L6 -- integration)"() {
        // L6: integration -- ensureDebugWatchdog() must be invoked from updateDevices()
        // so the watchdog self-heals without user interaction.
        // We set debug to true with a stale timestamp and verify the watchdog fires.
        given: "debug stuck true for 40 min (post-reboot scenario)"
        settings.debugOutput = true
        settings.descriptionTextEnable = true
        settings.refreshInterval = 30
        state.debugEnabledAt = driver.now() - (40 * 60 * 1000)  // 40 min ago
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"  // skip BP14 migration noise
        state.deviceList = [:]

        when:
        driver.updateDevices()

        then: "watchdog fired: debugOutput was disabled"
        def debugCall = testDevice.settingsUpdates.find { it.name == "debugOutput" }
        debugCall != null
        debugCall.value == false

        and: "BP16 INFO log emitted"
        testLog.infos.any { it.contains("BP16 watchdog") }
    }

    // =========================================================================
    // Section M — v2.2.1 patch: safeAddChildDevice + resp.msg guard
    //
    // Bug 1: UnknownDeviceTypeException from addChildDevice() was uncaught,
    //   crashing the discovery loop and preventing all subsequent devices from
    //   being added. Fixed by safeAddChildDevice() helper.
    //
    // Bug 2: resp?.msg on a non-null HttpResponseDecorator still throws
    //   MissingPropertyException because ?. only guards against null, not
    //   missing properties. Fixed by hasProperty() check.
    //
    // M1 -- unknown driver causes loop to continue with subsequent devices
    // M2 -- INFO log includes driver name and install URL
    // M3 -- Core 200S Light missing: main purifier still added (non-fatal)
    // M4 -- resp.msg guard: no exception when msg property absent
    // =========================================================================

    def "getDevices() continues past missing-driver device and adds next device in list (M1)"() {
        // M1: golden UnknownDeviceTypeException scenario. API returns two devices:
        // a V100S (driver not installed) followed by a V200S (driver installed).
        // Before the fix, the V100S throw would kill the loop and the V200S would
        // never be added. After the fix, both are attempted and only the V200S succeeds.
        given: "VeSync account returns two devices: V100S (driver missing) then V200S (driver present)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-m1"
        state.accountID = "acc-m1"
        state.prefsSeeded = true
        int v200sAddCount = 0

        // addChildDevice: throw for V100S, succeed for V200S
        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            if (typeName == "Levoit Vital 100S Air Purifier") {
                throw new com.hubitat.app.exception.UnknownDeviceTypeException(typeName)
            }
            def dev = new TestDevice()
            dev.name = typeName
            if (typeName == "Levoit Vital 200S Air Purifier") v200sAddCount++
            childDevices[dni] = dev
            dev
        }
        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [deviceType: "LAP-V102S-WUS", deviceName: "My Vital 100S",
                         cid: "cid-v100s", configModule: "cm-v100s", uuid: "uuid-v100s", macID: "AA:BB:CC:DD:EE:01"],
                        [deviceType: "LAP-V201S-WUS", deviceName: "My Vital 200S",
                         cid: "cid-v200s", configModule: "cm-v200s", uuid: "uuid-v200s", macID: "AA:BB:CC:DD:EE:02"]
                    ],
                    total: 2
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "V200S device was added despite V100S throwing UnknownDeviceTypeException"
        v200sAddCount == 1

        and: "V200S is present in childDevices"
        childDevices.containsKey("cid-v200s")

        and: "no exception was thrown from getDevices() (loop was not killed)"
        noExceptionThrown()
    }

    def "getDevices() logs INFO with driver name and install URL when driver not installed (M2)"() {
        // M2: verify that the INFO log produced by safeAddChildDevice() contains
        // the driver type name and the raw-GitHub install URL so the user knows
        // exactly what to install and where to get it.
        given: "VeSync account returns one Classic 300S device whose driver is not installed"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-m2"
        state.accountID = "acc-m2"
        state.prefsSeeded = true

        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            throw new com.hubitat.app.exception.UnknownDeviceTypeException(typeName)
        }
        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [deviceType: "LUH-A601S-WUSB", deviceName: "My Classic 300S",
                         cid: "cid-a601s", configModule: "cm-a601s", uuid: "uuid-a601s", macID: "AA:BB:CC:DD:EE:03"]
                    ],
                    total: 1
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "INFO log contains the driver name"
        testLog.infos.any { it.contains("Levoit Classic 300S Humidifier") && it.contains("not installed") }

        and: "INFO log contains a raw.githubusercontent.com install URL"
        testLog.infos.any { it.contains("raw.githubusercontent.com") }

        and: "INFO log mentions clicking Resync Equipment again"
        testLog.infos.any { it.contains("Resync Equipment") }
    }

    def "getDevices() Core 200S: missing Light driver is non-fatal; main purifier is still added (M3)"() {
        // M3: the Core 200S branch adds the Light child FIRST, then the main purifier.
        // If the Light driver is not installed, the loop must NOT skip the main purifier --
        // only the Light add is skipped. The main purifier continues to be added as normal.
        // This is the critical correctness invariant for the 200S non-fatal behavior.
        given: "VeSync account returns one Core 200S device; Light driver missing, main driver present"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-m3"
        state.accountID = "acc-m3"
        state.prefsSeeded = true
        int lightAddAttempts = 0
        int mainAddSuccesses = 0

        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            if (typeName == "Levoit Core200S Air Purifier Light") {
                lightAddAttempts++
                throw new com.hubitat.app.exception.UnknownDeviceTypeException(typeName)
            }
            // Main Core 200S purifier succeeds
            def dev = new TestDevice()
            dev.name = typeName
            if (typeName == "Levoit Core200S Air Purifier") mainAddSuccesses++
            childDevices[dni] = dev
            dev
        }
        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [deviceType: "Core200S", deviceName: "My Core 200S",
                         cid: "cid-200s", configModule: "cm-200s", uuid: "uuid-200s", macID: "AA:BB:CC:DD:EE:04"]
                    ],
                    total: 1
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "Light add was attempted (driver was missing)"
        lightAddAttempts == 1

        and: "main Core 200S purifier was still added successfully (non-fatal behavior)"
        mainAddSuccesses == 1

        and: "main purifier is present in childDevices"
        childDevices.containsKey("cid-200s")

        and: "INFO log mentions the missing Light driver"
        testLog.infos.any { it.contains("Levoit Core200S Air Purifier Light") && it.contains("not installed") }

        and: "no exception escaped getDevices()"
        noExceptionThrown()
    }

    def "updateDevices() error path does not throw when resp has no 'msg' property (M4)"() {
        // M4: Bug 2 regression test. updateDevices() error path originally contained:
        //   logError "No status returned from ${method}: ${resp?.msg}"
        // resp?.msg only guards against null resp; a non-null HttpResponseDecorator
        // without a msg property still throws MissingPropertyException. After the fix,
        // resp?.hasProperty('msg') ? resp.msg : '' is used instead.
        //
        // BP21 subsequently refactored the null-status branch further: logError was removed
        // (BP21 noise reduction) and replaced with logDebug + recordError(). The branch
        // still runs and logs at DEBUG level; this test verifies no exception escapes.
        //
        // We simulate the scenario: httpPost returns HTTP 200 with outer code 0 but
        // resp.data.result == null (so the null-status branch is taken). The resp
        // Expando does NOT have a 'msg' property, reproducing the exact failure mode.
        given: "one device in deviceList; httpPost returns a null-result response with no msg property"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        state.deviceList = ["cid-msg-test": "cm-msg-test"]

        def mockDev = new TestDevice()
        mockDev.typeName = "Levoit Vital 200S Air Purifier"
        mockDev.metaClass.update = { Map st, nl -> true }
        childDevices["cid-msg-test"] = mockDev

        // Return a response with outer code 0 but result == null,
        // AND deliberately do NOT set a 'msg' property on the Expando.
        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: null,   // triggers the null-status error path
                traceId: "test-trace"
            ]
            // Deliberately omit r.msg -- the Expando has no 'msg' property.
            // Before the fix, resp?.msg would throw MissingPropertyException here.
            callback(r)
        }

        when: "updateDevices() runs and hits the null-status error branch"
        driver.updateDevices()

        then: "no MissingPropertyException is thrown"
        noExceptionThrown()
        // NOTE: BP21 removed the logError from this branch (noise reduction for offline devices).
        // The null-status path now emits logDebug + recordError() instead. The critical invariant
        // for M4 is the absence of an exception — that remains verified above.
    }

    def "getDevices() logs missing-driver INFO exactly once when N devices need the same driver (M5)"() {
        // M5: dedup behavior. Two V100S devices (same missing driver). Before the fix,
        // safeAddChildDevice() would log 2 INFO messages. After the fix, exactly 1.
        // The second device is still skipped (returns null so the loop continues), but silently.
        given: "VeSync account returns two V100S devices; Vital 100S driver is not installed"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-m5"
        state.accountID = "acc-m5"
        state.prefsSeeded = true
        int addCallCount = 0

        driver.metaClass.addChildDevice = { String typeName, String dni, Map props ->
            addCallCount++
            if (typeName == "Levoit Vital 100S Air Purifier") {
                throw new com.hubitat.app.exception.UnknownDeviceTypeException(typeName)
            }
            def dev = new TestDevice()
            dev.name = typeName
            childDevices[dni] = dev
            dev
        }
        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [
                    code: 0,
                    list: [
                        [deviceType: "LAP-V102S-WUS", deviceName: "Test Purifier A",
                         cid: "cid-v100s-1", configModule: "cm-v100s-1", uuid: "uuid-v100s-1", macID: "AA:BB:CC:DD:EE:01"],
                        [deviceType: "LAP-V102S-WUS", deviceName: "Test Purifier B",
                         cid: "cid-v100s-2", configModule: "cm-v100s-2", uuid: "uuid-v100s-2", macID: "AA:BB:CC:DD:EE:02"]
                    ],
                    total: 2
                ],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.getDevices()

        then: "addChildDevice was attempted for both devices (2 calls total)"
        addCallCount == 2

        and: "exactly ONE INFO log about the missing Vital 100S driver -- not two"
        def missingDriverLogs = testLog.infos.findAll {
            it.contains("Levoit Vital 100S Air Purifier") && it.contains("not installed")
        }
        missingDriverLogs.size() == 1

        and: "the INFO log references the first device by label (Test Purifier A -- first miss wins)"
        missingDriverLogs[0].contains("Test Purifier A")

        and: "state.warnedMissingDrivers is cleaned up after getDevices() completes"
        !state.containsKey('warnedMissingDrivers')

        and: "no exception escaped getDevices()"
        noExceptionThrown()
    }

    def "updateDevices() heartbeat descriptionText fires only on transition; steady-state is silent (M6)"() {
        // M6: heartbeat transition-gating. First updateDevices() call transitions heartbeat
        // from null -> "synced" and sets descriptionText (Hubitat auto-logs it at INFO).
        // Second call is steady-state synced->synced: descriptionText must be null so
        // Hubitat generates no INFO log. No explicit logInfo() call in the driver (that
        // would duplicate Hubitat's auto-log); testLog.infos carries no heartbeat entries.
        // The "syncing" intermediate event (dropped in v2.2.1) must not appear at all.
        given: "driver initialized with no prior heartbeat value and one device in the list"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        state.deviceList = ["hb-cid": "hb-config"]

        def mockDev = new TestDevice()
        mockDev.typeName = "Levoit Vital 200S Air Purifier"
        mockDev.metaClass.update = { Map st, nl -> true }
        childDevices["hb-cid"] = mockDev

        when: "first updateDevices() call -- heartbeat transitions from null to 'synced'"
        driver.updateDevices()

        then: "exactly one heartbeat sendEvent fired (no 'syncing' intermediate)"
        def hbEventsAfterFirst = testDevice.allEvents("heartbeat")
        hbEventsAfterFirst.size() == 1
        hbEventsAfterFirst[0].value == "synced"

        and: "descriptionText is 'Heartbeat: synced' on first call (first-run, not 'recovered from unknown')"
        hbEventsAfterFirst[0].descriptionText == "Heartbeat: synced"

        and: "isStateChange is true on the first call"
        hbEventsAfterFirst[0].isStateChange == true

        when: "second updateDevices() call -- heartbeat is already 'synced' (steady-state)"
        driver.updateDevices()

        then: "a second heartbeat event was emitted (attribute still updates every cycle)"
        def hbEventsAfterSecond = testDevice.allEvents("heartbeat")
        hbEventsAfterSecond.size() == 2
        hbEventsAfterSecond[1].value == "synced"

        and: "descriptionText is null on the second call (no transition -- no log)"
        hbEventsAfterSecond[1].descriptionText == null

        and: "isStateChange is false on the second call"
        hbEventsAfterSecond[1].isStateChange == false

        and: "no explicit logInfo heartbeat entry -- driver relies on Hubitat auto-log from descriptionText, not logInfo()"
        testLog.infos.count { it.contains("Heartbeat: synced") } == 0
    }

    // =========================================================================
    // Section N — Bug Pattern #17: stale configModule self-heal
    //
    // When VeSync pushes a firmware update the device's configModule value may
    // change. state.deviceList holds a snapshot from the last getDevices() call;
    // if that snapshot is stale the bypassV2 request returns an empty result,
    // generating "No status returned from getPurifierStatus" at every poll cycle.
    //
    // Two-part fix:
    //   Fix A — deviceMethodFor() typeName fallback: when rawCode is absent or
    //            maps to GENERIC, infer the poll method from child's typeName.
    //            Prevents mis-routing that compounds the empty-result problem.
    //
    //   Fix B — ensurePollHealth() watchdog: counts consecutive empty results
    //            per DNI in state.consecutiveEmpty; triggers getDevices() when
    //            any DNI reaches the 5-consecutive threshold.
    //
    // Tests:
    //   N1 — deviceMethodFor() returns getHumidifierStatus for typeName "Humidifier"
    //         when rawCode is absent (empty getDataValue)
    //   N2 — deviceMethodFor() returns getPurifierStatus for unrecognized typeName
    //         when rawCode is absent
    //   N3 — deviceMethodFor() returns getHumidifierStatus for rawCode V601S
    //         (regression check: existing dtype-based path still works)
    //   N4 — updateDevices() increments state.consecutiveEmpty on null-result poll
    //   N5 — updateDevices() clears state.consecutiveEmpty[dni] on successful poll
    //   N6 — ensurePollHealth() triggers getDevices() when any DNI reaches 5
    // =========================================================================

    def "deviceMethodFor() returns getHumidifierStatus when typeName contains 'Humidifier' and rawCode is absent (N1 -- BP17 Fix A)"() {
        // N1: typeName fallback path. When a child's getDataValue("deviceType") is empty
        // (e.g. the field was never written, or a phantom handle), deviceMethodFor() falls
        // through the switch (dtype = GENERIC) and must use typeName substring matching
        // to avoid defaulting everything to getPurifierStatus.
        given: "child device with no stored rawCode but a typeName containing 'Humidifier'"
        def child = new TestDevice()
        child.typeName = "Levoit Superior 6000S Humidifier"
        // Deliberately leave deviceType data value absent (TestDevice default returns null/"")
        child.metaClass.update = { Map st, nl -> true }

        expect: "deviceMethodFor() resolves getHumidifierStatus via typeName fallback"
        driver.deviceMethodFor(child) == "getHumidifierStatus"
    }

    def "deviceMethodFor() returns getPurifierStatus when typeName is unrecognized and rawCode is absent (N2 -- BP17 Fix A)"() {
        // N2: unrecognized typeName fallback — no "Tower Fan", "Pedestal Fan", or "Humidifier"
        // substring present. Must default to getPurifierStatus (safe fallback per comment in driver).
        given: "child device with no stored rawCode and an unrecognized typeName"
        def child = new TestDevice()
        child.typeName = "Levoit Generic Device"
        // Deliberately leave deviceType data value absent.
        child.metaClass.update = { Map st, nl -> true }

        expect: "deviceMethodFor() falls back to getPurifierStatus"
        driver.deviceMethodFor(child) == "getPurifierStatus"
    }

    def "deviceMethodFor() returns getHumidifierStatus for rawCode V601S (N3 -- dtype-path regression)"() {
        // N3: regression check — the dtype-based switch path must not be broken by the
        // BP17 fallback addition. V601S (Superior 6000S) must still resolve via switch.
        given: "child device with LEH-S601S-WUS rawCode stored"
        def child = new TestDevice()
        child.typeName = "Levoit Superior 6000S Humidifier"
        child.updateDataValue("deviceType", "LEH-S601S-WUS")  // dtype → V601S → getHumidifierStatus
        child.metaClass.update = { Map st, nl -> true }

        expect: "deviceMethodFor() uses the dtype switch (V601S → getHumidifierStatus)"
        driver.deviceMethodFor(child) == "getHumidifierStatus"
    }

    def "updateDevices() increments state.consecutiveEmpty on null-result poll (N4 -- BP17 Fix B)"() {
        // N4: tracking increments. When the poll callback receives status==null (simulating
        // stale configModule returning empty result), state.consecutiveEmpty[dni] must be
        // incremented so the watchdog can detect the pattern.
        // BP21 note: the logError that was previously emitted here was intentionally removed
        // (BP21 noise reduction). The branch now emits logDebug + recordError() instead.
        // This test enables debugOutput to capture the debug log as branch-ran evidence.
        given: "one device in deviceList; httpPost returns HTTP 200 with result==null"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        settings.debugOutput = true   // enable debug so BP21 logDebug emission is captured
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        state.deviceList = ["empty-cid": "stale-config-module"]

        def mockDev = new TestDevice()
        mockDev.typeName = "Levoit Vital 200S Air Purifier"
        mockDev.updateDataValue("deviceType", "LAP-V201S-WUS")
        mockDev.metaClass.update = { Map st, nl -> true }
        childDevices["empty-cid"] = mockDev

        // Return HTTP 200 with outer code 0 but result == null (stale configModule symptom)
        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [code: 0, result: null, traceId: "test-trace"]
            callback(r)
        }

        when:
        driver.updateDevices()

        then: "state.consecutiveEmpty['empty-cid'] was set to 1"
        state.consecutiveEmpty != null
        (state.consecutiveEmpty["empty-cid"] as Integer) == 1

        and: "a debug log was emitted confirming the null-status branch ran (BP21: logError replaced by logDebug)"
        testLog.debugs.any { it.contains("empty") || it.contains("consecutive") }
    }

    def "updateDevices() clears state.consecutiveEmpty[dni] on successful poll (N5 -- BP17 Fix B)"() {
        // N5: counter reset on success. After a stale-configModule run is resolved
        // (by getDevices() refreshing configModule, or by the API returning data),
        // the first successful poll must clear the counter for that DNI so the watchdog
        // does not trigger a redundant Resync.
        given: "device has a prior consecutiveEmpty count of 3; next poll succeeds"
        settings.refreshInterval = 30
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        state.consecutiveEmpty = ["success-cid": 3]  // pre-load a partial count
        state.deviceList = ["success-cid": "fresh-config-module"]

        def mockDev = new TestDevice()
        mockDev.typeName = "Levoit Vital 200S Air Purifier"
        mockDev.updateDataValue("deviceType", "LAP-V201S-WUS")
        mockDev.metaClass.update = { Map st, nl -> true }
        childDevices["success-cid"] = mockDev

        // Return a successful result (non-null status)
        driver.metaClass.httpPost = { Map params, Closure callback ->
            def r = new Expando()
            r.status = 200
            r.data = [
                code: 0,
                result: [code: 0, result: [powerSwitch: 1], traceId: "test-trace"],
                traceId: "test-trace"
            ]
            callback(r)
        }

        when:
        driver.updateDevices()

        then: "state.consecutiveEmpty no longer contains 'success-cid'"
        !(state.consecutiveEmpty?.containsKey("success-cid"))

        and: "no error log was emitted (success path taken)"
        !testLog.errors.any { it.contains("No status returned from") }
    }

    def "ensurePollHealth() schedules getDevices() via runIn when any DNI count reaches 5 (N6 -- BP17 Fix B)"() {
        // N6: watchdog fires. When state.consecutiveEmpty contains a DNI with count >= 5,
        // ensurePollHealth() must schedule a getDevices() Resync via runIn(2, "getDevices")
        // (async, to avoid blocking the poll cron thread on retryableHttp delays) and reset
        // the counters. Direct getDevices() call is intentionally NOT expected here.
        given: "state.consecutiveEmpty has one DNI at count 5 (threshold reached)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.consecutiveEmpty = ["stale-cid": 5]
        List<List<Object>> runInCalls = []

        // Capture runIn calls — ensurePollHealth() fires runIn(2, "getDevices")
        driver.metaClass.runIn = { int delay, String handler ->
            runInCalls << [delay, handler]
        }

        when:
        driver.ensurePollHealth()

        then: "runIn was called with delay=2 and handler='getDevices'"
        runInCalls.size() == 1
        runInCalls[0][0] == 2
        runInCalls[0][1] == "getDevices"

        and: "state.consecutiveEmpty is reset before the Resync (cleared so watchdog doesn't re-fire)"
        state.consecutiveEmpty == [:]

        and: "an INFO log was emitted naming the affected DNI"
        testLog.infos.any { it.contains("BP17 poll-health") && it.contains("stale-cid") }
    }

    // =========================================================================
    // Section O — Generic-driver migration hint
    //
    // When an existing child is on "Levoit Generic Device" and getDevices()
    // would now assign it a proper driver, warnIfGenericMigration() logs an
    // actionable INFO message naming the device, proper driver, and upgrade
    // steps. Deduplicated per DNI per Resync via state.genericMigrationWarnings.
    //
    // Tests:
    //   O1 — INFO logged when child typeName is "Levoit Generic Device"
    //   O2 — no INFO logged when child is already on the proper driver
    //   O3 — dedup: second call for same DNI in same Resync does not repeat INFO
    // =========================================================================

    def "warnIfGenericMigration() logs INFO when existing child is on Generic fallback driver (O1)"() {
        // O1: golden path — an existing child whose typeName is "Levoit Generic Device"
        // should trigger the migration hint mentioning the proper driver name and steps.
        given: "an existing child device on the Generic fallback driver"
        settings.descriptionTextEnable = true
        def genericChild = new TestDevice()
        genericChild.typeName = "Levoit Generic Device"
        genericChild.label = "My OasisMist 1000S"
        childDevices["om1000s-cid"] = genericChild

        // warnIfGenericMigration reads getChildDevice(), initialize the dedup list
        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        state.genericMigrationWarnings = [] as List

        when:
        driver.warnIfGenericMigration("om1000s-cid", "Levoit OasisMist 1000S Humidifier")

        then: "INFO log was emitted naming the device and the proper driver"
        testLog.infos.any { it.contains("My OasisMist 1000S") && it.contains("Levoit OasisMist 1000S Humidifier") }

        and: "INFO log mentions the upgrade steps"
        testLog.infos.any { it.contains("Type") && it.contains("Save Preferences") }
    }

    def "warnIfGenericMigration() does NOT log when child is already on the proper driver (O2)"() {
        // O2: negative path — an existing child already running the proper driver (typeName
        // is not "Levoit Generic Device") must not produce any migration hint. The common
        // case: user already migrated, or the device was added with the proper driver from
        // the start.
        given: "an existing child device on the proper driver (not Generic)"
        settings.descriptionTextEnable = true
        def properChild = new TestDevice()
        properChild.typeName = "Levoit OasisMist 1000S Humidifier"
        properChild.label = "My OasisMist 1000S"
        childDevices["om1000s-cid-proper"] = properChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        state.genericMigrationWarnings = [] as List

        when:
        driver.warnIfGenericMigration("om1000s-cid-proper", "Levoit OasisMist 1000S Humidifier")

        then: "no migration INFO log was emitted"
        !testLog.infos.any { it.contains("Migration available") }
    }

    def "warnIfGenericMigration() logs INFO only once per DNI per Resync — dedup on second call (O3)"() {
        // O3: dedup — if the same DNI appears more than once in a Resync run (shouldn't
        // happen in practice, but guards against accidental double-call), the INFO must
        // fire exactly once, not twice.
        given: "an existing Generic child device"
        settings.descriptionTextEnable = true
        def genericChild = new TestDevice()
        genericChild.typeName = "Levoit Generic Device"
        genericChild.label = "My Sprout Humidifier"
        childDevices["sprout-cid"] = genericChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        state.genericMigrationWarnings = [] as List

        when: "warnIfGenericMigration is called twice for the same DNI"
        driver.warnIfGenericMigration("sprout-cid", "Levoit Sprout Humidifier")
        driver.warnIfGenericMigration("sprout-cid", "Levoit Sprout Humidifier")

        then: "exactly one migration INFO log was emitted (not two)"
        testLog.infos.count { it.contains("My Sprout Humidifier") && it.contains("Levoit Sprout Humidifier") } == 1
    }

    // =========================================================================
    // Section P — Bug Pattern #19: existing-child configModule refresh on Resync
    //
    // When getDevices() discovers a device whose child already exists, it hits
    // the else-branch of the if(equip1 == null) guard. Prior to BP19 fix, this
    // else-branch only updated name, label, and deviceType — it never refreshed
    // configModule, cid, or uuid. When VeSync changed configModule server-side
    // (firmware update), the stale child-side value caused every subsequent poll
    // to return empty. The BP17 watchdog fired and called getDevices() (Resync),
    // but Resync hit the same else-branch and failed to heal the root cause.
    //
    // Tests:
    //   P1 — Core 200S existing child: configModule, cid, uuid refreshed on Resync
    //   P2 — Superior 6000S existing child: same refresh; proves coverage across
    //         device families (purifier vs humidifier branch)
    //   P3 — Core 200S Light (equip2): Light child configModule/cid/uuid also refreshed
    //   P4 — name and label are still updated (existing behavior preserved)
    //   P5 — deviceType is still updated (BP12 backfill preserved)
    // =========================================================================

    /** Helper: returns a getDevices()-shaped httpPost response with one device entry. */
    private Expando getDevicesWithDevice(Map device) {
        def r = new Expando()
        r.status = 200
        r.data = [
            code: 0,
            result: [
                code : 0,
                list : [device],
                total: 1
            ],
            traceId: "test-trace"
        ]
        return r
    }

    /** Helper: returns a getDevices() response with two devices in the list. */
    private Expando getDevicesWithDevices(List<Map> devices) {
        def r = new Expando()
        r.status = 200
        r.data = [
            code: 0,
            result: [
                code : 0,
                list : devices,
                total: devices.size()
            ],
            traceId: "test-trace"
        ]
        return r
    }

    def "getDevices() existing-child else-branch refreshes configModule/cid/uuid for Core 200S (BP19 P1)"() {
        // P1: Core 200S purifier — existing child has STALE configModule from a prior
        // Resync. Server returns FRESH values. After getDevices(), the child's data
        // values must reflect the fresh values so sendBypassRequest uses the new
        // configModule on subsequent polls.
        given: "a Core 200S child already exists with stale configModule"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-p1"
        state.accountID = "acc-p1"
        state.prefsSeeded = true

        // Existing child device with stale data values
        def existingChild = new TestDevice()
        existingChild.typeName = "Levoit Core200S Air Purifier"
        existingChild.updateDataValue("configModule", "STALE-configModule-200S")
        existingChild.updateDataValue("cid", "STALE-cid-200S")
        existingChild.updateDataValue("uuid", "STALE-uuid-200S")
        existingChild.updateDataValue("deviceType", "Core200S")
        childDevices["fresh-cid-200S"] = existingChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> [] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "Core200S",
                deviceName  : "Test Purifier C",
                cid         : "fresh-cid-200S",
                configModule: "FRESH-configModule-200S",
                uuid        : "FRESH-uuid-200S",
                macID       : "AA:BB:CC:DD:EE:01"
            ]))
        }

        when:
        driver.getDevices()

        then: "configModule data value reflects fresh value from server (not stale)"
        existingChild.getDataValue("configModule") == "FRESH-configModule-200S"

        and: "cid data value is refreshed"
        existingChild.getDataValue("cid") == "fresh-cid-200S"

        and: "uuid data value is refreshed"
        existingChild.getDataValue("uuid") == "FRESH-uuid-200S"
    }

    def "getDevices() existing-child else-branch refreshes configModule/cid/uuid for Superior 6000S (BP19 P2)"() {
        // P2: Superior 6000S humidifier — same BP19 regression but the humidifier branch
        // (dtype V601S). Proves the fix is uniform across device families, not just
        // purifier branches.
        given: "a Superior 6000S child already exists with stale configModule"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-p2"
        state.accountID = "acc-p2"
        state.prefsSeeded = true

        def existingChild = new TestDevice()
        existingChild.typeName = "Levoit Superior 6000S Humidifier"
        existingChild.updateDataValue("configModule", "STALE-configModule-6000S")
        existingChild.updateDataValue("cid", "STALE-cid-6000S")
        existingChild.updateDataValue("uuid", "STALE-uuid-6000S")
        existingChild.updateDataValue("deviceType", "LEH-S601S-WUS")
        childDevices["fresh-cid-6000S"] = existingChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> [] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "LEH-S601S-WUS",
                deviceName  : "Bedroom Humidifier",
                cid         : "fresh-cid-6000S",
                configModule: "FRESH-configModule-6000S",
                uuid        : "FRESH-uuid-6000S",
                macID       : "AA:BB:CC:DD:EE:02"
            ]))
        }

        when:
        driver.getDevices()

        then: "configModule data value reflects fresh value from server (not stale)"
        existingChild.getDataValue("configModule") == "FRESH-configModule-6000S"

        and: "cid data value is refreshed"
        existingChild.getDataValue("cid") == "fresh-cid-6000S"

        and: "uuid data value is refreshed"
        existingChild.getDataValue("uuid") == "FRESH-uuid-6000S"
    }

    def "getDevices() existing Core 200S Light child (equip2) refreshes configModule/cid/uuid (BP19 P3)"() {
        // P3: Core 200S Light child (equip2 in the 200S dtype branch). The Light child
        // is a separate getChildDevice lookup keyed by cid+"-nl". Its else-branch had
        // the same BP19 regression. Verify the fix covers equip2 as well.
        given: "a Core 200S Light child already exists with stale configModule"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-p3"
        state.accountID = "acc-p3"
        state.prefsSeeded = true

        // Light child (DNI = cid + "-nl")
        def existingLight = new TestDevice()
        existingLight.typeName = "Levoit Core200S Air Purifier Light"
        existingLight.updateDataValue("configModule", "STALE-configModule-light")
        existingLight.updateDataValue("cid", "STALE-cid-light")
        existingLight.updateDataValue("uuid", "STALE-uuid-light")
        existingLight.updateDataValue("deviceType", "Core200S")
        childDevices["cid-200S-p3-nl"] = existingLight

        // Main purifier child (DNI = cid) — also exists so both take the else-branch
        def existingPurifier = new TestDevice()
        existingPurifier.typeName = "Levoit Core200S Air Purifier"
        existingPurifier.updateDataValue("configModule", "STALE-configModule-200S-p3")
        existingPurifier.updateDataValue("cid", "STALE-cid-200S-p3")
        existingPurifier.updateDataValue("uuid", "STALE-uuid-200S-p3")
        existingPurifier.updateDataValue("deviceType", "Core200S")
        childDevices["cid-200S-p3"] = existingPurifier

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> [] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "Core200S",
                deviceName  : "Den Purifier",
                cid         : "cid-200S-p3",
                configModule: "FRESH-configModule-200S-p3",
                uuid        : "FRESH-uuid-200S-p3",
                macID       : "AA:BB:CC:DD:EE:03"
            ]))
        }

        when:
        driver.getDevices()

        then: "Light child (equip2) configModule is refreshed to fresh value"
        existingLight.getDataValue("configModule") == "FRESH-configModule-200S-p3"

        and: "Light child uuid is refreshed"
        existingLight.getDataValue("uuid") == "FRESH-uuid-200S-p3"

        and: "Main purifier child (equip1) configModule is also refreshed"
        existingPurifier.getDataValue("configModule") == "FRESH-configModule-200S-p3"
    }

    def "getDevices() existing-child else-branch still updates name and label (BP19 P4)"() {
        // P4: regression guard — the else-branch's existing behavior (name + label update)
        // must be preserved after adding the BP19 configModule refresh lines.
        given: "a Superior 6000S child exists with an old device name"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-p4"
        state.accountID = "acc-p4"
        state.prefsSeeded = true

        def existingChild = new TestDevice()
        existingChild.typeName = "Levoit Superior 6000S Humidifier"
        existingChild.name  = "Old Name"
        existingChild.label = "Old Label"
        existingChild.updateDataValue("configModule", "old-cm")
        existingChild.updateDataValue("cid", "cid-p4")
        existingChild.updateDataValue("uuid", "old-uuid")
        existingChild.updateDataValue("deviceType", "LEH-S601S-WUS")
        childDevices["cid-p4"] = existingChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> [] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "LEH-S601S-WUS",
                deviceName  : "New Device Name",
                cid         : "cid-p4",
                configModule: "new-cm",
                uuid        : "new-uuid",
                macID       : "AA:BB:CC:DD:EE:04"
            ]))
        }

        when:
        driver.getDevices()

        then: "device name is updated to the value from VeSync server"
        existingChild.name == "New Device Name"

        and: "device label is updated"
        existingChild.label == "New Device Name"

        and: "configModule is also updated (BP19)"
        existingChild.getDataValue("configModule") == "new-cm"
    }

    def "getDevices() existing-child else-branch still updates deviceType (BP19 P5)"() {
        // P5: regression guard — deviceType backfill (for v2.1->v2.2 upgrades) must
        // still be present in the else-branch after adding the BP19 lines before it.
        given: "a Core 400S child exists with no deviceType set (pre-v2.2 state)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-p5"
        state.accountID = "acc-p5"
        state.prefsSeeded = true

        def existingChild = new TestDevice()
        existingChild.typeName = "Levoit Core400S Air Purifier"
        existingChild.updateDataValue("configModule", "old-cm-400s")
        existingChild.updateDataValue("cid", "cid-p5")
        existingChild.updateDataValue("uuid", "old-uuid-400s")
        // intentionally no deviceType set — simulates pre-v2.2 child
        childDevices["cid-p5"] = existingChild

        driver.metaClass.getChildDevice = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> [] }

        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "LAP-C401S-WUS",
                deviceName  : "Office Purifier",
                cid         : "cid-p5",
                configModule: "new-cm-400s",
                uuid        : "new-uuid-400s",
                macID       : "AA:BB:CC:DD:EE:05"
            ]))
        }

        when:
        driver.getDevices()

        then: "deviceType data value is set (v2.2 backfill preserved)"
        existingChild.getDataValue("deviceType") == "LAP-C401S-WUS"

        and: "configModule is also updated (BP19)"
        existingChild.getDataValue("configModule") == "new-cm-400s"

        and: "uuid is also updated (BP19)"
        existingChild.getDataValue("uuid") == "new-uuid-400s"
    }

    // -------------------------------------------------------------------------
    // H2 mass child-deletion guard. getDevices() runs unattended (poll-health self-heal),
    // so a transient EMPTY/degenerate device list must NOT delete every child: re-added
    // children get new IDs and break Rule Machine rules and dashboards. When the discovery
    // list is empty AND children exist, the removal loop is skipped (one WARN, no deletes).
    // NON-VACUITY: removing the `newList.isEmpty() && list` guard makes the removal loop run
    // over an empty newList and delete BOTH children -> deletedDnis.size() == 2, RED.
    // -------------------------------------------------------------------------

    def "getDevices() with an empty device list does NOT delete existing children (H2)"() {
        given: "two children exist, but the cloud returns an empty device list"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-h2"
        state.accountID = "acc-h2"
        state.prefsSeeded = true

        def child1 = new TestDevice(); child1.deviceNetworkId = "cid-h2-a"
        def child2 = new TestDevice(); child2.deviceNetworkId = "cid-h2-b"
        childDevices["cid-h2-a"] = child1
        childDevices["cid-h2-b"] = child2

        List<String> deletedDnis = []
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> deletedDnis << dni }

        // Empty device list (transient/degenerate response).
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevices([]))
        }

        when:
        driver.getDevices()

        then: "no child was deleted -- the mass-removal loop was skipped"
        deletedDnis.isEmpty()

        and: "a single WARN explains why removal was skipped"
        testLog.warns.any { it.contains("empty/degenerate device list") }
    }

    // The same guard keeps the poll list: storing the empty list made updateDevices() poll no
    // child at all until a good discovery response arrived.
    def "getDevices() with an empty device list keeps the previous state.deviceList (polling continues)"() {
        given: "two children exist and are on the poll list; the cloud then returns an empty list"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-h2b"
        state.accountID = "acc-h2b"
        state.prefsSeeded = true
        Map previous = ["cid-h2-a": "cm-a", "cid-h2-b": "cm-b"]
        state.deviceList = previous.clone()

        def child1 = new TestDevice(); child1.deviceNetworkId = "cid-h2-a"
        def child2 = new TestDevice(); child2.deviceNetworkId = "cid-h2-b"
        childDevices["cid-h2-a"] = child1
        childDevices["cid-h2-b"] = child2
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevices([]))
        }

        when:
        driver.getDevices()

        then:
        state.deviceList == previous
    }

    def "getDevices() with an empty device list and no children stores the empty list"() {
        given:
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-h2c"
        state.accountID = "acc-h2c"
        state.prefsSeeded = true
        state.deviceList = ["stale-cid": "cm"]
        driver.metaClass.getChildDevice  = { String dni -> null }
        driver.metaClass.getChildDevices = { -> [] }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevices([]))
        }

        when:
        driver.getDevices()

        then:
        state.deviceList == [:]
    }

    // -------------------------------------------------------------------------
    // Malformed getDevices response: the early-return branches keep the cloud's own
    // code / msg / traceId beside our classification (pyvesync 3.5.1 keeps them too),
    // in the error log AND the captureDiagnostics error ring, and still delete no child.
    // -------------------------------------------------------------------------

    def "getDevices() with #label logs and records the cloud code/msg/traceId and deletes no child"() {
        given: "a child exists and the cloud returns a malformed discovery response"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-shape"
        state.accountID = "acc-shape"
        state.prefsSeeded = true

        def child = new TestDevice(); child.deviceNetworkId = "cid-shape"
        childDevices["cid-shape"] = child

        List<String> deletedDnis = []
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> deletedDnis << dni }

        def resp = new Expando()
        resp.status = 200
        resp.data = [code: -11300030, msg: "device list unavailable", result: result, traceId: "trace-shape-1"]
        driver.metaClass.httpPost = { Map params, Closure callback -> callback(resp) }

        when:
        def ok = driver.getDevices()

        then: "the error log carries our classification AND the cloud's code, msg and traceId verbatim"
        noExceptionThrown()
        testLog.errors.any {
            it.contains(classification) && it.contains("code=-11300030") &&
                it.contains("msg='device list unavailable'") && it.contains("traceId=trace-shape-1")
        }

        and: "the same detail reaches the diagnostics error ring"
        def recorded = ((state.errorHistory ?: [:]) as Map).values().flatten()
        recorded.any {
            it.msg.contains(classification) && it.msg.contains("code=-11300030") &&
                it.msg.contains("msg='device list unavailable'") && it.ctx?.method == "getDevices"
        }

        and: "no child was deleted and discovery reports failure"
        deletedDnis.isEmpty()
        !ok

        where:
        label                 | result                 | classification
        "result: null"        | null                   | "No result in response data"
        "result.list == null" | [code: 0, total: 0]    | "No list in response result"
        "result a String"     | "unavailable"          | "No result in response data"
        "result a List"       | [[cid: "cid-other"]]   | "No result in response data"
        "result.list a String" | [list: "none"]        | "No list in response result"
    }

    def "getDevices() with #label logs 'No data in response' without throwing and deletes no child"() {
        given: "a child exists and the discovery response carries no usable JSON body"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-nodata"
        state.accountID = "acc-nodata"
        state.prefsSeeded = true

        def child = new TestDevice(); child.deviceNetworkId = "cid-nodata"
        childDevices["cid-nodata"] = child

        List<String> deletedDnis = []
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> deletedDnis << dni }

        def resp = new Expando()
        resp.status = 200
        resp.data = body
        driver.metaClass.httpPost = { Map params, Closure callback -> callback(resp) }

        when:
        def ok = driver.getDevices()

        then:
        noExceptionThrown()
        testLog.errors.any {
            it.contains("getDevices: No data in response") && it.contains("no code/msg in response")
        }
        ((state.errorHistory ?: [:]) as Map).values().flatten().any {
            it.msg.contains("No data in response") && it.ctx?.method == "getDevices"
        }
        deletedDnis.isEmpty()
        !ok

        where:
        label                  | body
        "data null"            | null
        "data empty map"       | [:]
        "data a non-Map body"  | "<html>Service Unavailable</html>"
    }

    // -------------------------------------------------------------------------
    // H2 partial-degenerate: a present-but-unclassified device (null/blank deviceType) is
    // absent from newList (no dtype branch matched) yet still present in the raw response.
    // Its child must NOT be deleted -- the cloud still reports the device; we just couldn't
    // classify it this cycle. The removal loop spares any child whose base cid is in the raw set.
    // NON-VACUITY: removing the `!rawCids.contains(baseCid)` clause makes the unclassified
    // device's child get deleted -> deletedDnis contains its cid, RED.
    // -------------------------------------------------------------------------

    def "getDevices() does NOT delete a child for a present-but-unclassified device (H2 partial)"() {
        given: "a child exists for a device the cloud still reports but with a blank deviceType"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-h2p"
        state.accountID = "acc-h2p"
        state.prefsSeeded = true

        def child = new TestDevice(); child.deviceNetworkId = "cid-h2p"
        childDevices["cid-h2p"] = child

        List<String> deletedDnis = []
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> deletedDnis << dni }

        // Response lists the device (cid present) but with a blank deviceType -> unclassified,
        // so it never enters newList; newList stays otherwise empty. Because the cid IS in the
        // raw response, the child must survive.
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "",
                deviceName  : "Unclassified Device",
                cid         : "cid-h2p",
                configModule: "cm-h2p",
                uuid        : "uuid-h2p",
                macID       : "AA:BB:CC:DD:EE:FF"
            ]))
        }

        when:
        driver.getDevices()

        then: "the child for the present-but-unclassified device was NOT deleted"
        !deletedDnis.contains("cid-h2p")
        deletedDnis.isEmpty()
    }

    // -------------------------------------------------------------------------
    // H2 night-light DNI: a night-light child's DNI is "<cid>-nl". When its parent device is
    // present-but-unclassified (in rawCids, absent from newList), the `-nl` child must ALSO be
    // spared -- the removal loop strips the "-nl" suffix to map the child back to its base cid.
    // NON-VACUITY: dropping the `baseCid` "-nl" strip (comparing the raw "<cid>-nl" DNI to
    // rawCids) makes the night-light child get deleted -> deletedDnis contains it, RED.
    // -------------------------------------------------------------------------

    def "getDevices() does NOT delete a night-light (-nl) child for a present-but-unclassified device (H2 -nl)"() {
        given: "a night-light child (DNI cid-h2p-nl) whose base device is present but unclassified"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.token     = "tok-h2nl"
        state.accountID = "acc-h2nl"
        state.prefsSeeded = true

        def nlChild = new TestDevice(); nlChild.deviceNetworkId = "cid-h2p-nl"
        childDevices["cid-h2p-nl"] = nlChild

        List<String> deletedDnis = []
        driver.metaClass.getChildDevice  = { String dni -> childDevices[dni] }
        driver.metaClass.getChildDevices = { -> childDevices.values() as List }
        driver.metaClass.deleteChildDevice = { String dni -> deletedDnis << dni }

        // Base device cid-h2p is present but unclassified (blank deviceType) -> absent from
        // newList (including its -nl entry) but present in rawCids. The -nl child's DNI strips
        // to cid-h2p, which IS in rawCids, so it must survive.
        driver.metaClass.httpPost = { Map params, Closure callback ->
            callback(getDevicesWithDevice([
                deviceType  : "",
                deviceName  : "Unclassified Device",
                cid         : "cid-h2p",
                configModule: "cm-h2p",
                uuid        : "uuid-h2p",
                macID       : "AA:BB:CC:DD:EE:FF"
            ]))
        }

        when:
        driver.getDevices()

        then: "the -nl night-light child was NOT deleted (base-cid strip protects it)"
        !deletedDnis.contains("cid-h2p-nl")
        deletedDnis.isEmpty()
    }

    // =========================================================================
    // Section Q — Bug Pattern #21: bounded self-heal backoff for offline devices
    //
    // Validates:
    //   Q1  selfHealAttempts increments correctly across consecutive empty results
    //   Q2  3rd self-heal attempt triggers offline marker (state set + child event)
    //   Q3  already-offline device's empty poll does NOT fire further self-heal
    //   Q4  recovery: first non-empty result clears state + emits online:"true" event
    //   Q5  hourly WARN re-surface fires once per hour, not every poll
    //   Q6  formatOfflineDuration helper outputs correct strings
    // =========================================================================

    def "ensurePollHealth() increments selfHealAttempts on consecutive empty results (Q1)"() {
        // Q1: when a DNI reaches the threshold (5 consecutive empties), ensurePollHealth()
        // must increment state.selfHealAttempts[dni] and schedule a Resync (up to 3 times).
        given: "a device DNI with exactly 5 consecutive empty results (at threshold)"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.consecutiveEmpty = ["PURIFIER-CID": 5]

        int resyncCount = 0
        driver.metaClass.runIn = { int delay, String handler ->
            if (handler == "getDevices") resyncCount++
        }
        driver.metaClass.getChildDevice = { String dni ->
            def d = new TestDevice()
            d.name = "Test Purifier"
            d
        }

        when:
        driver.ensurePollHealth()

        then: "selfHealAttempts for the DNI is now 1"
        (state.selfHealAttempts as Map)?.get("PURIFIER-CID") == 1

        and: "a Resync was scheduled"
        resyncCount == 1

        and: "consecutiveEmpty was reset to allow re-triggering after next 5 empties"
        !(state.consecutiveEmpty as Map)?.containsKey("PURIFIER-CID")
    }

    def "ensurePollHealth() marks device offline after 3 self-heal attempts (Q2)"() {
        // Q2: when selfHealAttempts reaches 3, ensurePollHealth() must:
        //   - set state.deviceOfflineSince[dni] to a timestamp
        //   - NOT schedule another Resync
        //   - call markChildOffline() which emits sendEvent(online:"false") on the child
        given: "a DNI with 5 consecutive empties AND 3 prior self-heal attempts"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.consecutiveEmpty  = ["PURIFIER-CID": 5]
        state.selfHealAttempts  = ["PURIFIER-CID": 3]   // attempt 4 will be this run — exceeds MAX_HEAL_ATTEMPTS(3), triggers offline branch

        int resyncCount = 0
        driver.metaClass.runIn = { int delay, String handler ->
            if (handler == "getDevices") resyncCount++
        }

        def childDev = new TestDevice()
        childDev.name = "Test Purifier"
        driver.metaClass.getChildDevice = { String dni ->
            dni == "PURIFIER-CID" ? childDev : null
        }

        when:
        driver.ensurePollHealth()

        then: "no further Resync was scheduled"
        resyncCount == 0

        and: "device is marked offline in state"
        (state.deviceOfflineSince as Map)?.containsKey("PURIFIER-CID")

        and: "the child received an online:false event"
        childDev.events.any { it.name == "online" && it.value == "false" }
    }

    def "ensurePollHealth() does NOT fire self-heal for already-offline device (Q3)"() {
        // Q3: if state.deviceOfflineSince already contains the DNI, ensurePollHealth()
        // must skip all self-heal logic (no runIn, no counter increment).
        given: "a DNI that is already marked offline AND has new consecutive empties"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.consecutiveEmpty   = ["OFFLINE-CID": 5]
        state.deviceOfflineSince = ["OFFLINE-CID": driver.now() - 10000]
        state.selfHealAttempts   = ["OFFLINE-CID": 3]

        int resyncCount = 0
        driver.metaClass.runIn = { int delay, String handler ->
            if (handler == "getDevices") resyncCount++
        }
        driver.metaClass.getChildDevice = { String dni -> null }

        when:
        driver.ensurePollHealth()

        then: "no Resync was scheduled"
        resyncCount == 0

        and: "selfHealAttempts did NOT increase beyond 3"
        ((state.selfHealAttempts as Map)?.get("OFFLINE-CID") ?: 0) <= 3
    }

    def "ensurePollHealth() heals BOTH devices when two DNIs reach threshold in the same cycle (Q3b — B3 regression guard)"() {
        // B3 regression guard: before the snapshot-iteration fix, iterating
        // state.consecutiveEmpty while mutating it mid-loop caused a
        // ConcurrentModificationException when 2+ DNIs hit the threshold in the
        // same poll cycle.  The exception caused ensurePollHealth() to process only
        // the first matching DNI; all subsequent ones were silently dropped.
        //
        // Fix: ensurePollHealth() iterates a snapshot (new LinkedHashMap(...)) so
        // in-loop mutation of state.consecutiveEmpty does not affect the iteration.
        //
        // This test FAILS on pre-fix code (exception thrown after first DNI, second
        // DNI never processed) and PASSES on the fixed implementation.
        // Both-ways proof: orchestrator-owned.
        given: "TWO devices both at consecutive-empty threshold 5"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.consecutiveEmpty = ["CID-A": 5, "CID-B": 5]
        // Neither DNI is already marked offline — both should enter the self-heal path.
        state.deviceOfflineSince = [:]
        state.selfHealAttempts   = [:]

        List<String> resyncScheduled = []
        driver.metaClass.runIn = { int delay, String handler ->
            if (handler == "getDevices") resyncScheduled << handler
        }
        // getChildDevice returns a stub child for label resolution
        driver.metaClass.getChildDevice = { String dni ->
            def d = new TestDevice()
            d.name = "Test Device ${dni}"
            d
        }

        when: "ensurePollHealth() runs with both DNIs at threshold"
        driver.ensurePollHealth()

        then: "no exception was thrown (snapshot iteration prevents ConcurrentModificationException)"
        noExceptionThrown()

        and: "both DNIs triggered self-heal (selfHealAttempts incremented for each)"
        ((state.selfHealAttempts as Map)?.get("CID-A") ?: 0) >= 1
        ((state.selfHealAttempts as Map)?.get("CID-B") ?: 0) >= 1

        and: "at least one getDevices resync was scheduled (runIn fired)"
        resyncScheduled.size() >= 1
    }

    def "first non-empty poll after offline period clears state and emits online:true (Q4)"() {
        // Q4: the success branch of updateDevices() must detect state.deviceOfflineSince[dni]
        // and call markChildOnline(dni), which clears offline state and fires sendEvent(online:"true").
        given: "a purifier DNI that was marked offline, now returning a valid response"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.prefsSeeded       = true
        state.deviceList        = ["PURIFIER-CID": "test-config"]
        state.deviceOfflineSince = ["PURIFIER-CID": driver.now() - 3600000]   // 1h ago
        state.selfHealAttempts  = ["PURIFIER-CID": 3]

        def childDev = new TestDevice()
        childDev.typeName = "Levoit Vital 200S Air Purifier"
        childDev.updateDataValue("deviceType", "LAP-V201S-WUS")
        childDev.name  = "Test Purifier"
        childDev.label = "Test Purifier"
        // Override update() to be a no-op (we only care about the sendEvent side-effect)
        childDev.metaClass.update = { Map st, nl -> true }
        childDevices["PURIFIER-CID"] = childDev

        // httpPost returns a non-null result
        driver.metaClass.httpPost = { Map params, Closure callback ->
            capturedHttpPosts << params.clone()
            if (params.body?.payload) capturedBypassBodies << params.body.clone()
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [
                code: 0,
                result: [
                    code: 0,
                    result: [powerSwitch: 1, fanSpeedLevel: 2],
                    traceId: "test-trace"
                ]
            ]
            callback(fakeResp)
        }

        when:
        driver.updateDevices()

        then: "state.deviceOfflineSince no longer contains the DNI"
        !(state.deviceOfflineSince as Map)?.containsKey("PURIFIER-CID")

        and: "state.selfHealAttempts no longer contains the DNI"
        !(state.selfHealAttempts as Map)?.containsKey("PURIFIER-CID")

        and: "state.lastOfflineWarnAt no longer contains the DNI"
        !(state.lastOfflineWarnAt as Map)?.containsKey("PURIFIER-CID")

        and: "the child received an online:true event"
        childDev.events.any { it.name == "online" && it.value == "true" }
    }

    def "selfHealAttempts resets on natural recovery so device is never prematurely marked offline (Q4b)"() {
        // Q4b: BP21 flap-accumulation bug.
        // If a device repeatedly reaches the 5-empty threshold, gets a Resync, and recovers
        // before the MAX cap (3), its selfHealAttempts counter is only cleared inside
        // markChildOnline() — which is only called when deviceOfflineSince is set.  A device
        // that recovers before going offline never triggers markChildOnline(), so its counter
        // keeps accumulating across flap cycles.  After 3 flap cycles the counter reaches MAX
        // and the device is prematurely marked offline with zero Resync attempts remaining.
        //
        // Fix: clear selfHealAttempts[dni] in the successful-poll branch, unconditionally,
        // not only inside markChildOnline().
        //
        // This test exercises two full threshold-hit→Resync→recover cycles and asserts that
        // selfHealAttempts[dni] resets to 0 after each natural recovery.
        //
        // Both-ways: orchestrator-owned.
        given: "device has completed one Resync cycle (selfHealAttempts == 1) and now recovers"
        settings.descriptionTextEnable = false
        settings.debugOutput = false
        settings.refreshInterval = 30
        state.prefsSeeded      = true
        state.deviceList       = ["FLAP-CID": "config-module"]
        state.selfHealAttempts = ["FLAP-CID": 1]    // counter from prior Resync
        // device is NOT marked offline — it recovered before reaching MAX

        def childDev = new TestDevice()
        childDev.typeName = "Levoit Vital 200S Air Purifier"
        childDev.updateDataValue("deviceType", "LAP-V201S-WUS")
        childDev.name  = "Test Purifier"
        childDev.label = "Test Purifier"
        childDev.metaClass.update = { Map st, nl -> true }
        childDevices["FLAP-CID"] = childDev

        // httpPost returns a valid (non-null) result — this is the natural recovery poll
        driver.metaClass.httpPost = { Map params, Closure callback ->
            capturedHttpPosts << params.clone()
            if (params.body?.payload) capturedBypassBodies << params.body.clone()
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [
                code: 0,
                result: [
                    code: 0,
                    result: [powerSwitch: 1, fanSpeedLevel: 2],
                    traceId: "test-trace"
                ]
            ]
            callback(fakeResp)
        }

        when: "first successful poll after threshold-hit cycle"
        driver.updateDevices()

        then: "selfHealAttempts[FLAP-CID] was reset to 0 (key absent from map)"
        !(state.selfHealAttempts as Map)?.containsKey("FLAP-CID")

        and: "device was NOT marked offline (no deviceOfflineSince entry)"
        !(state.deviceOfflineSince as Map)?.containsKey("FLAP-CID")

        when: "a second threshold-hit cycle fires (ensurePollHealth called at count==5)"
        state.consecutiveEmpty = ["FLAP-CID": 5]
        state.selfHealAttempts = [:]   // reset by the successful poll above (as asserted)
        int resyncCount = 0
        driver.metaClass.runIn = { int delay, String handler ->
            if (handler == "getDevices") resyncCount++
        }
        driver.ensurePollHealth()

        then: "selfHealAttempts is now 1 (counter starts fresh, NOT 2)"
        (state.selfHealAttempts as Map)?.get("FLAP-CID") == 1

        and: "a Resync was scheduled (not blocked by accumulated count)"
        resyncCount == 1

        and: "device was NOT prematurely marked offline (counter < MAX)"
        !(state.deviceOfflineSince as Map)?.containsKey("FLAP-CID")
    }

    def "emitOfflineWarnsIfDue() emits WARN once per hour while device is offline (Q5)"() {
        // Q5: the hourly-WARN helper must emit exactly once per hour interval.
        // First call: 2h elapsed since lastOfflineWarnAt (seeded by markChildOffline) → emits.
        // Second call immediately after: suppressed (within-hour window).
        given: "device offline 2h ago; markChildOffline seeded both timestamps at offline time"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        long twoHoursAgo = driver.now() - 7200000L
        state.deviceOfflineSince = ["OFFLINE-CID": twoHoursAgo]
        state.lastOfflineWarnAt  = ["OFFLINE-CID": twoHoursAgo]   // seeded by markChildOffline at t=0

        driver.metaClass.getChildDevice = { String dni ->
            def d = new TestDevice(); d.name = "Offline Purifier"; d
        }

        when: "first call to emitOfflineWarnsIfDue()"
        driver.emitOfflineWarnsIfDue()

        then: "a WARN was emitted"
        testLog.warns.any { it.contains("offline") }

        and: "lastOfflineWarnAt was recorded"
        (state.lastOfflineWarnAt as Map)?.containsKey("OFFLINE-CID")

        when: "second call immediately after (within the 1h window)"
        int warnCountBefore = testLog.warns.size()
        driver.emitOfflineWarnsIfDue()

        then: "no additional WARN was emitted (still within 1h suppress window)"
        testLog.warns.size() == warnCountBefore
    }

    def "formatOfflineDuration() returns expected human-readable strings (Q6)"(long sinceMillis, String expectedPrefix) {
        // Q6: helper must round correctly across minute/hour/day boundaries.
        // driver.now() returns the HubitatSpec-mocked fixed timestamp (1745000000000L),
        // so elapsed = mockedNow - (mockedNow - sinceMillis) = sinceMillis exactly.
        given: "a timestamp representing the offline start"
        long since = driver.now() - sinceMillis

        when:
        String result = driver.formatOfflineDuration(since)

        then: "result contains the expected prefix text"
        result.contains(expectedPrefix)

        where:
        sinceMillis          | expectedPrefix
        30 * 1000L           | "less than a minute"  // 30 seconds — sub-minute floor
        5  * 60 * 1000L      | "5 minute"    // 5 minutes
        1  * 60 * 1000L      | "1 minute"    // 1 minute (singular)
        60 * 60 * 1000L      | "1 hour"      // exactly 1 hour
        2L * 60 * 60 * 1000L | "2 hour"      // 2 hours
        25L * 60 * 60 * 1000L| "1d"          // 25 hours → 1d 1h
    }

    def "emitOfflineWarnsIfDue() does NOT fire WARN in same cycle as markChildOffline (Q7)"() {
        // Q7: regression guard for the BP21 transition-cycle bug.
        // markChildOffline() must seed lastOfflineWarnAt[dni] = now() so that
        // emitOfflineWarnsIfDue() running in the same updateDevices() cycle sees
        // elapsed = 0 < 3600000 and does NOT emit a WARN.
        given: "fresh state — no offline devices"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.deviceOfflineSince = [:]
        state.lastOfflineWarnAt  = [:]
        state.selfHealAttempts   = [:]
        testLog.warns.clear()

        // markChildOffline calls getChildDevice internally; return null (no child on hub yet)
        driver.metaClass.getChildDevice = { String d -> null }

        when: "markChildOffline is called for a fresh DNI"
        driver.markChildOffline("FRESH-OFFLINE-CID")

        and: "emitOfflineWarnsIfDue runs in the same poll cycle"
        driver.emitOfflineWarnsIfDue()

        then: "deviceOfflineSince and lastOfflineWarnAt are both seeded for the DNI"
        (state.deviceOfflineSince as Map)?.containsKey("FRESH-OFFLINE-CID")
        (state.lastOfflineWarnAt  as Map)?.containsKey("FRESH-OFFLINE-CID")

        and: "no WARN was emitted (would-be-immediate-fire bug suppressed)"
        !testLog.warns.any { it.contains("FRESH-OFFLINE-CID") || it.contains("offline for") }
    }

    def "emitOfflineWarnsIfDue() fires WARN once per hour after offline transition (Q8)"() {
        // Q8: verify normal hourly cadence — WARN fires when 1h has elapsed since
        // lastOfflineWarnAt (as would be the case 1h after markChildOffline seeded it),
        // and lastOfflineWarnAt is updated to prevent a second fire within the same hour.
        given: "device marked offline 1h ago; lastOfflineWarnAt seeded at the same time"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        long oneHourAgo = driver.now() - 3600000L
        state.deviceOfflineSince = ["LONG-OFFLINE-CID": oneHourAgo]
        state.lastOfflineWarnAt  = ["LONG-OFFLINE-CID": oneHourAgo]   // as seeded by markChildOffline 1h ago
        testLog.warns.clear()

        driver.metaClass.getChildDevice = { String d -> null }   // label falls back to DNI

        when: "emitOfflineWarnsIfDue runs"
        driver.emitOfflineWarnsIfDue()

        then: "exactly one WARN was emitted"
        testLog.warns.size() == 1
        testLog.warns[0].contains("LONG-OFFLINE-CID")

        and: "lastOfflineWarnAt updated to now() to start the next 1h window"
        (state.lastOfflineWarnAt as Map)["LONG-OFFLINE-CID"] == driver.now()

        when: "emitOfflineWarnsIfDue runs again immediately (within same hour)"
        int warnsBefore = testLog.warns.size()
        driver.emitOfflineWarnsIfDue()

        then: "no additional WARN fired"
        testLog.warns.size() == warnsBefore
    }

    // =========================================================================
    // Section R — Bug Pattern #22: HTTP-error log spam during network outages
    //
    // Validates:
    //   R1  first network-class exception fires single WARN; state seeded
    //   R2  second network-class exception during same outage is DEBUG-only
    //   R3  emitNetworkWarnIfDue defense-in-depth: null lastNetworkWarnHourBucket → seed+skip
    //   R4  emitNetworkWarnIfDue cadence: 1h elapsed → WARN + update; immediate retry → no-op
    //   R5  successful httpPost while outage state is set → INFO recovery + state cleared
    //   R6  non-network exception does NOT touch state.networkUnreachableSince
    // =========================================================================

    def "sendBypassRequest() first network-class exception emits one WARN and seeds state (R1)"() {
        // R1: UnknownHostException is a network-class exception. First occurrence of an
        // outage must emit exactly one WARN, set networkUnreachableSince to now(), and seed
        // the epoch-hour WARN bucket so emitNetworkWarnIfDue() does not re-fire this same
        // hour. Subsequent polls should be DEBUG-only (R2).
        given: "no prior outage state; httpPost throws UnknownHostException"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.networkUnreachableSince = null
        state.lastNetworkWarnHourBucket = null

        // sendBypassRequest needs a minimal equipment stub and payload
        def equip = new TestDevice()
        equip.updateDataValue("cid", "r1-cid")
        equip.updateDataValue("configModule", "r1-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new java.net.UnknownHostException("smartapi.vesync.com")
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "exactly one WARN was emitted (not logError)"
        testLog.errors.isEmpty()
        testLog.warns.size() == 1
        testLog.warns[0].contains("BP22")
        testLog.warns[0].contains("UnknownHostException")

        and: "networkUnreachableSince is set to driver.now()"
        (state.networkUnreachableSince as Long) == driver.now()

        and: "the epoch-hour WARN bucket is seeded to the current bucket (BP22 v2.9 bucket)"
        (state.lastNetworkWarnHourBucket as Long) == ((driver.now() / 3600000L) as long)
    }

    def "sendBypassRequest() first outage seeds the 5-min PROBE bucket too (BP22 — F4 seeding symmetry)"() {
        // F4: the recovery-clear path resets BOTH lastNetworkWarnHourBucket AND
        // lastNetworkProbeBucket, but the first-fire path historically seeded only the
        // WARN bucket. Leaving the probe bucket unseeded let another child in the SAME
        // outage cycle fire an immediate (guaranteed-to-fail) recovery probe. The failing
        // call that set the outage already consumed this bucket's probe slot, so first-fire
        // must seed lastNetworkProbeBucket to the current 5-min epoch bucket — matching the
        // WARN-bucket rationale and the recovery-clear symmetry.
        // Discriminating: without the seed, lastNetworkProbeBucket stays absent (null).
        given: "no prior outage state; both buckets cleared; httpPost throws a network exception"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.networkUnreachableSince = null
        state.remove('lastNetworkWarnHourBucket')
        state.remove('lastNetworkProbeBucket')

        def equip = new TestDevice()
        equip.updateDataValue("cid", "f4-cid")
        equip.updateDataValue("configModule", "f4-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new java.net.UnknownHostException("smartapi.vesync.com")
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "the 5-min PROBE bucket is seeded to the current epoch bucket"
        (state.lastNetworkProbeBucket as Long) == ((driver.now() / 300000L) as long)

        and: "the WARN bucket is also seeded (pre-existing behavior, unchanged)"
        (state.lastNetworkWarnHourBucket as Long) == ((driver.now() / 3600000L) as long)

        and: "networkUnreachableSince is set"
        (state.networkUnreachableSince as Long) == driver.now()
    }

    def "sendBypassRequest() subsequent network exceptions during outage are DEBUG-only (R2)"() {
        // R2: if state.networkUnreachableSince is already set, further network exceptions
        // must log at DEBUG only — no additional WARN, no ERROR.
        given: "outage already in progress (networkUnreachableSince set)"
        settings.descriptionTextEnable = true
        settings.debugOutput = true   // enable debug so we can assert the debug line
        long outageStart = driver.now() - 60000L   // outage started 1 min ago
        state.networkUnreachableSince  = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        // Stored probe bucket one window behind the current bucket → per-call breaker lets this
        // call through to httpPost as a recovery probe (BP22 v2.9 bucket).
        state.lastNetworkProbeBucket   = ((driver.now() / 300000L) as long) - 1L
        testLog.warns.clear()

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r2-cid")
        equip.updateDataValue("configModule", "r2-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new java.net.SocketTimeoutException("Read timed out")
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "no new WARN or ERROR was emitted"
        testLog.errors.isEmpty()
        testLog.warns.isEmpty()

        and: "a DEBUG log was emitted confirming the suppressed error"
        testLog.debugs.any { it.contains("BP22") && it.contains("still unreachable") }

        and: "networkUnreachableSince unchanged (still the original outage start time)"
        (state.networkUnreachableSince as Long) == outageStart
    }

    def "emitNetworkWarnIfDue() seeds the epoch-hour bucket and skips WARN when it is null (R3, BP22 v2.9 bucket)"() {
        // R3 (bucket form): defense-in-depth — if networkUnreachableSince is set but
        // lastNetworkWarnHourBucket is absent (e.g. state migrated from a pre-bucket install),
        // the helper must seed the current bucket and NOT emit a WARN this cycle.
        given: "networkUnreachableSince set but lastNetworkWarnHourBucket absent"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.networkUnreachableSince = driver.now() - 7200000L   // 2h ago
        state.lastNetworkWarnHourBucket = null
        testLog.warns.clear()

        when:
        driver.emitNetworkWarnIfDue()

        then: "no WARN emitted this cycle"
        testLog.warns.isEmpty()

        and: "lastNetworkWarnHourBucket seeded to the current epoch-hour bucket"
        (state.lastNetworkWarnHourBucket as Long) == ((driver.now() / 3600000L) as long)
    }

    def "emitNetworkWarnIfDue() fires once per new hour bucket and suppresses same-bucket retries (R4, BP22 v2.9 bucket)"() {
        // R4 (bucket form): a stored bucket that differs from the current hour → WARN fires
        // once and advances the stored bucket; any subsequent call in the SAME hour bucket
        // (including a concurrent cycle that read a stale value) is suppressed. This is the
        // stale-read race fix: same-hour reads compute the same bucket and can't re-fire.
        given: "outage state with the stored bucket one hour BEHIND the current bucket"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        long currentBucket = (driver.now() / 3600000L) as long
        state.networkUnreachableSince = driver.now() - 7200000L   // 2h outage
        state.lastNetworkWarnHourBucket = currentBucket - 1L
        testLog.warns.clear()

        when: "first emitNetworkWarnIfDue call (new hour bucket)"
        driver.emitNetworkWarnIfDue()

        then: "one WARN was emitted"
        testLog.warns.size() == 1
        testLog.warns[0].contains("BP22")
        testLog.warns[0].contains("still unreachable")

        and: "stored bucket advanced to the current hour bucket"
        (state.lastNetworkWarnHourBucket as Long) == currentBucket

        when: "second call immediately after (same hour bucket — simulates a concurrent stale-read cycle)"
        int warnsBefore = testLog.warns.size()
        driver.emitNetworkWarnIfDue()

        then: "no additional WARN — same bucket can't re-fire (the race fix)"
        testLog.warns.size() == warnsBefore
    }

    def "sendBypassRequest() clears outage state and logs INFO on successful HTTP response (R5)"() {
        // R5: recovery detection. When httpPost succeeds after an outage, the driver must
        // emit INFO with the elapsed outage duration and clear both state fields.
        given: "outage state is set; httpPost succeeds this time"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        long outageStart = driver.now() - 3600000L   // 1h outage
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket = (outageStart / 300000L) as long
        testLog.infos.clear()

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r5-cid")
        equip.updateDataValue("configModule", "r5-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        // httpPost succeeds — closure invoked with a fake 200 response
        driver.metaClass.httpPost = { Map params, Closure cb ->
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [code: 0, result: [code: 0, result: [:], traceId: "r5"]]
            cb(fakeResp)
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "INFO recovery message was emitted"
        testLog.infos.any { it.contains("BP22") && it.contains("reachable again") }

        and: "networkUnreachableSince cleared"
        state.networkUnreachableSince == null

        and: "the epoch-bucket cadence fields cleared on recovery (BP22 v2.9 bucket)"
        state.lastNetworkWarnHourBucket == null
        state.lastNetworkProbeBucket == null
    }

    def "sendBypassRequest() non-network exception does NOT touch BP22 outage state (R6)"() {
        // R6: a non-network exception (e.g. NullPointerException from a driver bug)
        // must follow the existing logError path; BP22 state must remain untouched.
        given: "no prior outage; httpPost throws a non-network exception"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.networkUnreachableSince = null
        state.lastNetworkWarnHourBucket = null

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r6-cid")
        equip.updateDataValue("configModule", "r6-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new NullPointerException("unexpected null in response handler")
        }

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "a logError was emitted (existing non-BP22 path)"
        testLog.errors.any { it.contains("sendBypassRequest") }

        and: "networkUnreachableSince remains null (BP22 not triggered)"
        state.networkUnreachableSince == null

        and: "lastNetworkWarnHourBucket remains null"
        state.lastNetworkWarnHourBucket == null
    }

    @groovy.transform.CompileDynamic
    def "isNetworkException() recognises all 8 network-class exception FQCNs (R7)"(String fqcn) {
        // R7: the BP22 classifier must return true for all 8 exception class names it
        // documents — 4 JDK + 4 Apache HttpClient.
        //
        // Strategy — hybrid, because JVM security forbids defining classes in java.* packages:
        //   java.net.*    → real JDK instances (already on classpath; new Foo('test'))
        //   org.apache.*  → GroovyClassLoader synthesis (not a restricted package; class.name
        //                   of the synthesised class matches the FQN that isNetworkException checks)
        given: "a real exception instance whose class FQN is '${fqcn}'"
        Exception e = buildExceptionForTest(fqcn)

        when:
        boolean result = driver.isNetworkException(e)

        then:
        result == true

        where:
        fqcn << [
            'java.net.UnknownHostException',
            'java.net.SocketTimeoutException',
            'java.net.ConnectException',
            'java.net.NoRouteToHostException',
            'org.apache.http.conn.ConnectTimeoutException',
            'org.apache.http.conn.ConnectionPoolTimeoutException',
            'org.apache.http.NoHttpResponseException',
            'org.apache.http.conn.HttpHostConnectException',
        ]
    }

    /**
     * Build a test exception whose getClass().getName() == fqcn.
     *
     * JDK java.net.* classes: instantiated directly (on classpath; JVM prohibits
     * redefining java.* packages via any ClassLoader).
     * Apache org.apache.http.* classes: synthesised via GroovyClassLoader (org.apache.*
     * is not a restricted namespace; the generated class has the correct FQN).
     */
    private Exception buildExceptionForTest(String fqcn) {
        if (fqcn.startsWith('java.net.')) {
            switch (fqcn) {
                case 'java.net.UnknownHostException':   return new java.net.UnknownHostException('test')
                case 'java.net.SocketTimeoutException': return new java.net.SocketTimeoutException('test')
                case 'java.net.ConnectException':       return new java.net.ConnectException('test')
                case 'java.net.NoRouteToHostException': return new java.net.NoRouteToHostException('test')
            }
        }
        // Apache HttpClient classes — synthesise via GroovyClassLoader
        String simpleName = fqcn.substring(fqcn.lastIndexOf('.') + 1)
        String packageName = fqcn.substring(0, fqcn.lastIndexOf('.'))
        String src = """
            package ${packageName}
            class ${simpleName} extends RuntimeException {
                ${simpleName}() { super('test') }
            }
        """
        GroovyClassLoader gcl = new GroovyClassLoader()
        Class<?> cls = gcl.parseClass(src)
        return cls.getDeclaredConstructor().newInstance() as Exception
    }

    def "isNetworkException() returns false for non-network exceptions (R8)"(Exception e) {
        // R8: non-network exceptions must NOT trigger BP22 suppression — they should
        // follow the logError path so the user sees the real error.
        expect:
        !driver.isNetworkException(e)

        where:
        e << [
            new NullPointerException("null in handler"),
            new IllegalArgumentException("bad arg"),
            new IllegalStateException("state error"),
            new RuntimeException("generic"),
            new groovy.lang.MissingPropertyException("prop", String),
        ]
    }

    def "sendBypassRequest() skips httpPost within the same 5-min probe bucket during outage (R9, BP22 v2.9 bucket)"() {
        // R9 (bucket form): when networkUnreachableSince is set and lastNetworkProbeBucket
        // equals the current 5-min bucket, sendBypassRequest must return false without calling
        // httpPost (a stale-read concurrent cycle in the same window can't double-probe).
        given: "outage in progress; last probe was in the SAME 5-min bucket"
        settings.descriptionTextEnable = true
        settings.debugOutput = true
        long outageStart  = driver.now() - 120000L   // 2 min outage
        long currentProbeBucket = (driver.now() / 300000L) as long
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = currentProbeBucket   // same bucket → breaker stays open

        boolean httpPostCalled = false
        driver.metaClass.httpPost = { Map params, Closure cb ->
            httpPostCalled = true
            throw new java.net.UnknownHostException("should not be reached")
        }

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r9-cid")
        equip.updateDataValue("configModule", "r9-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        when:
        boolean result = driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "httpPost was NOT called (circuit open)"
        !httpPostCalled

        and: "returned false silently"
        result == false

        and: "lastNetworkProbeBucket unchanged (same bucket)"
        (state.lastNetworkProbeBucket as Long) == currentProbeBucket
    }

    def "sendBypassRequest() fires probe when the 5-min bucket advances during outage (R10, BP22 v2.9 bucket)"() {
        // R10 (bucket form): when the stored probe bucket is behind the current 5-min bucket,
        // sendBypassRequest must let the call through as a probe and advance the stored bucket.
        given: "outage in progress; last probe was in an earlier 5-min bucket"
        settings.descriptionTextEnable = true
        settings.debugOutput = true
        long outageStart = driver.now() - 600000L   // 10 min outage
        long currentProbeBucket = (driver.now() / 300000L) as long
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = currentProbeBucket - 2L   // older bucket → probe fires

        boolean httpPostCalled = false
        driver.metaClass.httpPost = { Map params, Closure cb ->
            httpPostCalled = true
            // Probe still fails — connection still down
            throw new java.net.ConnectException("still unreachable")
        }

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r10-cid")
        equip.updateDataValue("configModule", "r10-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "httpPost WAS called (probe attempt fired)"
        httpPostCalled

        and: "lastNetworkProbeBucket advanced to the current 5-min bucket"
        (state.lastNetworkProbeBucket as Long) == currentProbeBucket
    }

    def "sendBypassRequest() probe success clears the BP22 bucket state fields (R11, BP22 v2.9 bucket)"() {
        // R11 (bucket form): when the probe fires (bucket advanced) and httpPost succeeds, the
        // recovery path must clear networkUnreachableSince AND both epoch-bucket cadence fields.
        given: "outage state set; probe bucket advanced; httpPost succeeds this time"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        long outageStart = driver.now() - 600000L   // 10 min outage
        long currentProbeBucket = (driver.now() / 300000L) as long
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = currentProbeBucket - 2L   // older bucket → probe fires
        testLog.infos.clear()

        driver.metaClass.httpPost = { Map params, Closure cb ->
            def fakeResp = new Expando()
            fakeResp.status = 200
            fakeResp.data = [code: 0, result: [code: 0, result: [:], traceId: "r11"]]
            cb(fakeResp)
        }

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r11-cid")
        equip.updateDataValue("configModule", "r11-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "INFO recovery message emitted"
        testLog.infos.any { it.contains("BP22") && it.contains("reachable again") }

        and: "networkUnreachableSince cleared"
        state.networkUnreachableSince == null

        and: "both epoch-bucket cadence fields cleared"
        state.lastNetworkWarnHourBucket == null
        state.lastNetworkProbeBucket == null
    }

    def "isNetworkException() walks cause chain to find wrapped network exceptions (R12)"() {
        // R12: live observation — ConnectTimeoutException surfaced as the CAUSE of a
        // generic wrapper, not as the top-level exception. The cause-chain walk must
        // find it even when buried 1 or 2 levels deep. Also validates depth limit:
        // a 12-exception chain doesn't infinite-loop.
        given: "a wrapper containing a network exception as cause"
        def inner = new java.net.UnknownHostException("dns failed")
        def wrapper1 = new RuntimeException("wrapper", inner)
        def wrapper2 = new RuntimeException("outer wrapper", wrapper1)

        expect: "one level of wrapping — detected"
        driver.isNetworkException(wrapper1)

        and: "two levels of wrapping — detected"
        driver.isNetworkException(wrapper2)

        and: "a chain of 12 exceptions (beyond depth limit) — returns false without looping"
        Exception chain = new RuntimeException("tail")
        (1..12).each { chain = new RuntimeException("level-${it}", chain) }
        !driver.isNetworkException(chain)

        and: "null exception — returns false safely"
        !driver.isNetworkException(null)
    }

    def "updateDevices() top-level circuit-breaker skips entire cycle when probe interval not elapsed (R13)"() {
        // R13 (bucket form): during a known outage with the stored probe bucket equal to the
        // current 5-min bucket, updateDevices() must return false immediately — before iterating
        // children or calling httpPost. This is the parallel-poll fix: none of the children
        // dispatch their httpPost calls at all, so no stalls can occur.
        given: "outage in progress; last probe in the SAME 5-min bucket (interval not elapsed)"
        settings.refreshInterval = 30
        settings.debugOutput = true
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        long outageStart = driver.now() - 120000L    // outage for 2 min
        long currentProbeBucket = (driver.now() / 300000L) as long
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = currentProbeBucket   // same bucket → breaker skips cycle

        // Register a child device — if the circuit-breaker works, it must never be iterated
        boolean childUpdateCalled = false
        def child = new TestDevice()
        child.updateDataValue("deviceType", "LAP-V201S-WUS")
        child.metaClass.update = { Map st, nl -> childUpdateCalled = true; true }
        state.deviceList = ["R13-CID": "r13-cm"]
        childDevices["R13-CID"] = child

        boolean httpPostCalled = false
        driver.metaClass.httpPost = { Map params, Closure cb ->
            httpPostCalled = true
            throw new java.net.SocketTimeoutException("should not be reached")
        }

        when:
        boolean result = driver.updateDevices()

        then: "cycle was skipped — returned false"
        result == false

        and: "httpPost was NOT called"
        !httpPostCalled

        and: "child update was NOT called"
        !childUpdateCalled

        and: "lastNetworkProbeBucket unchanged (same bucket)"
        (state.lastNetworkProbeBucket as Long) == currentProbeBucket

        and: "one DEBUG log emitted for the skip"
        testLog.debugs.any { it.contains("skipping updateDevices cycle") }
    }

    def "updateDevices() top-level circuit-breaker allows probe cycle when interval elapsed (R14)"() {
        // R14 (bucket form): when the stored probe bucket is behind the current 5-min bucket,
        // updateDevices() must let the full cycle run as a recovery probe, advance the stored
        // probe bucket, and set networkProbeInFlight before iterating. Here the probe still fails
        // (outage continues) — verifies state update, not recovery.
        given: "outage in progress; last probe in an earlier 5-min bucket (interval expired)"
        settings.refreshInterval = 30
        settings.debugOutput = true
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        long outageStart = driver.now() - 600000L   // outage for 10 min
        long currentProbeBucket = (driver.now() / 300000L) as long
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = currentProbeBucket - 2L   // older bucket → probe fires

        boolean httpPostCalled = false
        driver.metaClass.httpPost = { Map params, Closure cb ->
            httpPostCalled = true
            throw new java.net.SocketTimeoutException("still unreachable")
        }

        def child = new TestDevice()
        child.updateDataValue("deviceType", "LAP-V201S-WUS")
        child.metaClass.update = { Map st, nl -> true }
        state.deviceList = ["R14-CID": "r14-cm"]
        childDevices["R14-CID"] = child

        when:
        driver.updateDevices()

        then: "cycle ran — httpPost was called (probe attempt)"
        httpPostCalled

        and: "lastNetworkProbeBucket advanced to the current 5-min bucket"
        (state.lastNetworkProbeBucket as Long) == currentProbeBucket

        and: "DEBUG probe log emitted"
        testLog.debugs.any { it.contains("probing updateDevices cycle") }
    }

    def "networkProbeInFlight bypasses per-call circuit-breaker in sendBypassRequest (R15)"() {
        // R15: when state.networkProbeInFlight is true (set by the top-level breaker),
        // the per-call circuit-breaker in sendBypassRequest() must bypass its short-circuit
        // and allow the httpPost through. Without this, the top-level probe would set
        // the probe bucket and then each child's per-call check would see the same just-advanced
        // bucket and skip — deadlock where no probe actually fires.
        given: "outage state set but networkProbeInFlight signals this IS the probe"
        settings.debugOutput = true
        long outageStart = driver.now() - 600000L
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = (driver.now() / 300000L) as long   // just advanced by top-level breaker
        state.networkProbeInFlight    = true            // top-level breaker set this

        boolean httpPostCalled = false
        driver.metaClass.httpPost = { Map params, Closure cb ->
            httpPostCalled = true
            // Probe still fails
            throw new java.net.ConnectException("still unreachable")
        }

        def equip = new TestDevice()
        equip.updateDataValue("cid", "r15-cid")
        equip.updateDataValue("configModule", "r15-cm")
        equip.typeName = "Levoit Vital 200S Air Purifier"

        when:
        driver.sendBypassRequest(equip, [method: "getPurifierStatus", source: "APP", data: [:]], { resp -> })

        then: "httpPost WAS called (per-call breaker bypassed by networkProbeInFlight)"
        httpPostCalled
    }

    def "updateDevices() clears networkProbeInFlight when driverReloading is true (A1 flag-leak fix)"() {
        // Regression guard: state.networkProbeInFlight is set when a probe interval elapses,
        // BEFORE the try/finally that clears it.  The driverReloading early-return executes
        // between the flag-set and the try, so without the explicit clear the flag stays true
        // for the rest of the outage — permanently disarming the per-call circuit-breaker in
        // sendBypassRequest().  This test FAILS if state.remove('networkProbeInFlight') is
        // removed from the driverReloading guard, and PASSES with the fix in place.
        given: "outage state with expired probe interval"
        settings.refreshInterval = 30
        settings.debugOutput = true
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        long outageStart = driver.now() - 600000L
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = ((driver.now() / 300000L) as long) - 2L   // older bucket → cycle will arm as probe

        and: "driver is flagged as reloading"
        state.driverReloading = true

        when: "updateDevices() is called — probe interval has elapsed so flag would be set"
        driver.updateDevices()

        then: "networkProbeInFlight is NOT left set (flag-leak prevented)"
        !state.networkProbeInFlight
    }

    def "updateDevices() clears networkProbeInFlight in finally block after probe cycle (R16)"() {
        // R16: networkProbeInFlight must be cleared at the end of updateDevices() regardless
        // of whether the probe cycle succeeded or failed. The try/finally guarantee ensures
        // the flag doesn't persist across cycles and re-disable the per-call breaker permanently.
        given: "outage state with expired probe interval — cycle will run as probe"
        settings.refreshInterval = 30
        settings.debugOutput = true
        state.prefsSeeded = true
        state.scheduleVersion = "2.2"
        long outageStart = driver.now() - 600000L
        state.networkUnreachableSince = outageStart
        state.lastNetworkWarnHourBucket = (outageStart / 3600000L) as long
        state.lastNetworkProbeBucket  = ((driver.now() / 300000L) as long) - 2L   // older bucket → cycle arms as probe

        // httpPost throws (outage continues) — verify finally clears flag even on failure
        driver.metaClass.httpPost = { Map params, Closure cb ->
            throw new java.net.SocketTimeoutException("still unreachable")
        }

        def child = new TestDevice()
        child.updateDataValue("deviceType", "LAP-V201S-WUS")
        child.metaClass.update = { Map st, nl -> true }
        state.deviceList = ["R16-CID": "r16-cm"]
        childDevices["R16-CID"] = child

        when:
        driver.updateDevices()

        then: "networkProbeInFlight is null/false after cycle completes"
        !state.networkProbeInFlight
    }

    def "login() does not NPE when VeSync returns HTTP 200 without a result body"() {
        given: "fresh-install state: no stored token, valid credentials configured"
        // Driver references bare `email` / `password` (Hubitat sandbox auto-resolves
        // to settings.*); Spock harness doesn't bridge those — wire explicit getters.
        driver.metaClass.getEmail    = { -> "test@example.com" }
        driver.metaClass.getPassword = { -> "p4ssw0rd" }
        settings.deviceRegion = "US"

        and: "httpPost returns HTTP 200 with inner failure code and no result field"
        driver.metaClass.httpPost = { Map params, Closure callback ->
            Expando resp = new Expando()
            resp.status = 200
            // No `result` field — this is the bug-trigger shape that previously NPE'd
            resp.data = [code: -11201000, msg: "Invalid credentials or session conflict", traceId: "test-trace"]
            callback.call(resp)
        }

        when:
        Boolean loginResult = driver.login()

        then: "login returns false cleanly (no NPE)"
        noExceptionThrown()
        loginResult == false

        and: "an ERROR log surfaces the inner code and msg for diagnosis"
        testLog.errors.any {
            it.contains("inner code=-11201000") && it.contains("msg='Invalid credentials or session conflict'")
        }

        and: "state.token is NOT set"
        !state.containsKey('token') || state.token == null
    }

    // -------------------------------------------------------------------------
    // v2.7 two-stage OAuth login (pyvesync 3.4.1 parity)
    //
    // Migration from single-step POST /cloud/v1/user/login to:
    //   Stage 1: POST /globalPlatform/api/accountAuth/v1/authByPWDOrOTM
    //            -> returns authorizeCode + accountID
    //   Stage 2: POST /user/api/accountManage/v1/loginByAuthorizeCode4Vesync
    //            -> returns token + accountID + countryCode
    //
    // Cross-region rejection (-11260022) triggers a single Stage 2 retry with
    // bizToken + regionChange="lastRegion", bounded by MAX_CROSS_REGION_RETRIES.
    //
    // The httpPost mock routes by URL path so each spec can simulate
    // independent stage 1 and stage 2 responses without ordering pitfalls.
    // -------------------------------------------------------------------------

    /** Stage 1 success response — returns authorizeCode + accountID. */
    private Expando authByPWDStage1Success(String authCode = "auth-code-XYZ", String acctId = "acct-V27") {
        Expando r = new Expando()
        r.status = 200
        r.data = [
            traceId: "test-trace-stage1",
            code:    0,
            msg:     "OK",
            result:  [accountID: acctId, authorizeCode: authCode]
        ]
        return r
    }

    /** Stage 2 success response — returns token + accountID + countryCode. */
    private Expando exchangeStage2Success(String token = "bearer-token-XYZ", String acctId = "acct-V27", String country = "US") {
        Expando r = new Expando()
        r.status = 200
        r.data = [
            traceId: "test-trace-stage2",
            code:    0,
            msg:     "OK",
            result:  [
                accountID:   acctId,
                acceptLanguage: "en",
                countryCode: country,
                token:       token,
                bizToken:    "",
                currentRegion: ""
            ]
        ]
        return r
    }

    /** Stage 2 cross-region rejection — returns -11260022 + corrected country + bizToken. */
    private Expando exchangeStage2CrossRegion(String bizToken = "biz-retry-token", String correctedCountry = "DE") {
        Expando r = new Expando()
        r.status = 200
        r.data = [
            traceId: "test-trace-stage2-xregion",
            code:    -11260022,
            msg:     "Cross region error",
            result:  [countryCode: correctedCountry, currentRegion: "EU", bizToken: bizToken]
        ]
        return r
    }

    private void wireV27Credentials() {
        driver.metaClass.getEmail    = { -> "test@example.com" }
        driver.metaClass.getPassword = { -> "p4ssw0rd" }
    }

    def "V27.1 happy path — Stage 1 + Stage 2 both succeed; state.token + accountID populated"() {
        given: "fresh-install state and valid credentials"
        wireV27Credentials()
        settings.deviceRegion = "US"
        List<String> urisCalled = []

        driver.metaClass.httpPost = { Map params, Closure callback ->
            urisCalled << (params.uri as String)
            if (params.uri.contains("/globalPlatform/api/accountAuth/v1/authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success("authcode-happy", "acct-happy"))
            } else if (params.uri.contains("/user/api/accountManage/v1/loginByAuthorizeCode4Vesync")) {
                callback.call(exchangeStage2Success("token-happy", "acct-happy", "US"))
            } else {
                throw new RuntimeException("V27.1: unexpected URI: ${params.uri}")
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns true"
        ok == true

        and: "Stage 1 endpoint was hit then Stage 2 endpoint"
        urisCalled.size() == 2
        urisCalled[0].endsWith("/globalPlatform/api/accountAuth/v1/authByPWDOrOTM")
        urisCalled[1].endsWith("/user/api/accountManage/v1/loginByAuthorizeCode4Vesync")

        and: "state.token + state.accountID + state.countryCode are populated"
        state.token == "token-happy"
        state.accountID == "acct-happy"
        state.countryCode == "US"

        and: "an INFO log surfaces successful login"
        testLog.infos.any { it.contains("Logged in to VeSync") }
    }

    def "V27.2 Stage 1 invalid credentials (inner code != 0) — no token set, ERROR with code+msg"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        int stage1Calls = 0
        int stage2Calls = 0

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Calls++
                Expando r = new Expando()
                r.status = 200
                r.data = [traceId: "t", code: -11201000, msg: "Invalid password", result: null]
                callback.call(r)
            } else {
                stage2Calls++
                throw new RuntimeException("V27.2: Stage 2 must not be called when Stage 1 fails")
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false"
        ok == false

        and: "Stage 1 hit, Stage 2 never hit"
        stage1Calls == 1
        stage2Calls == 0

        and: "ERROR log carries the inner code and msg"
        testLog.errors.any {
            it.contains("inner code=-11201000") && it.contains("msg='Invalid password'")
        }

        and: "state.token is NOT set"
        !state.containsKey('token') || state.token == null

        and: "H1 re-auth cooldown: a FAILED login records state.lastAuthFailAt so re-auth backs off"
        state.lastAuthFailAt != null
    }

    // -------------------------------------------------------------------------
    // H1 re-auth storm cooldown. After a FAILED login, repeated auth-failed responses must
    // NOT each re-run a full login() — that would hammer VeSync and risk an account lockout.
    // Two contracts, tested separately:
    //   (a) a failed login records state.lastAuthFailAt (asserted in V27.2 above);
    //   (b) while within the 15-min cooldown, an auth-failure does NOT invoke login().
    // NON-VACUITY: removing the `&& !reAuthCooldownActive()` gate from the effectiveClosure
    // makes login() fire on the auth-failure below -> loginCallCount goes 1, RED.
    // -------------------------------------------------------------------------

    def "H1: re-auth is suppressed while within the 15-min cooldown after a failed login (getDevices path)"() {
        given: "a recent login failure is on record (cooldown active) and the cloud returns an auth failure"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-cooldown"
        state.prefsSeeded = true
        state.lastAuthFailAt = driver.now()   // cooldown window is active
        int loginCallCount = 0
        int httpPostCallCount = 0

        driver.metaClass.login = { -> loginCallCount++; false }
        driver.metaClass.httpPost = { Map params, Closure callback ->
            httpPostCallCount++
            callback(authFailure_401())
        }

        when: "getDevices runs and receives an auth-failure response"
        driver.getDevices()

        then: "login() is NOT called -- the cooldown suppressed the re-auth"
        loginCallCount == 0

        and: "no retry httpPost fired either (the request was not re-attempted)"
        httpPostCallCount == 1
    }

    def "H1: a single auth-failure storm across two cycles invokes login() exactly once (getDevices path)"() {
        given: "no cooldown yet; login() fails and records the cooldown as the real login() would"
        settings.descriptionTextEnable = true
        settings.debugOutput = false
        state.token     = "expired-token"
        state.accountID = "acc-storm"
        state.prefsSeeded = true
        int loginCallCount = 0

        // Mock login() to fail AND set the cooldown timestamp, mirroring the real login()'s
        // documented failure contract (the real login() is unit-tested to set lastAuthFailAt in V27.2).
        driver.metaClass.login = { -> loginCallCount++; state.lastAuthFailAt = driver.now(); false }
        driver.metaClass.httpPost = { Map params, Closure callback -> callback(authFailure_401()) }

        when: "two consecutive poll cycles each hit an auth failure"
        driver.getDevices()
        driver.getDevices()

        then: "login() was attempted only once across both cycles (cooldown gates the second)"
        loginCallCount == 1
    }

    def "V27.2b Stage 1 -11260022 emits actionable region-mismatch ERROR (not generic inner-code message)"() {
        // Pins the Stage 1 cross-region branch: per pyvesync, -11260022 CAN appear
        // at Stage 1. Stage 1 has no bizToken handshake, so there is no automatic
        // recovery — the user must toggle the deviceRegion preference. The ERROR
        // message must tell them that explicitly, not fall through to the generic
        // "VeSync inner code=" path (which gives the same info but is harder for
        // a non-expert to act on).
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        int stage1Calls = 0
        int stage2Calls = 0
        state.errorHistory = [:]

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Calls++
                Expando r = new Expando()
                r.status = 200
                // Cross-region rejection AT Stage 1 (no result.bizToken — Stage 1 doesn't issue one)
                r.data = [traceId: "t", code: -11260022, msg: "Cross region error", result: [countryCode: "FR"]]
                callback.call(r)
            } else {
                stage2Calls++
                throw new RuntimeException("V27.2b: Stage 2 must not be called when Stage 1 hits cross-region")
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false"
        ok == false

        and: "Stage 1 hit exactly once; Stage 2 never hit"
        stage1Calls == 1
        stage2Calls == 0

        and: "ERROR log identifies cross-region AND tells the user to toggle deviceRegion"
        // Quoted verbatim from the source's logError in getAuthorizationCode:
        //   "getAuthorizationCode: Account is registered in a different VeSync region. Toggle the deviceRegion preference between US and EU and try again."
        // Both substrings must appear together — a generic "code=-11260022" log would not satisfy
        // this assertion, which is exactly the discrimination we want.
        testLog.errors.any {
            it.contains("different VeSync region") &&
            it.contains("Toggle the deviceRegion preference")
        }

        and: "the ERROR is NOT just the generic inner-code message"
        // The Stage 1 cross-region branch returns BEFORE reaching the generic
        // "VeSync inner code=" path; assert that path was NOT taken.
        !testLog.errors.any { it.contains("VeSync inner code=-11260022") }

        and: "recordError was invoked with method='getAuthorizationCode' AND the cross-region tag"
        Map history = state.errorHistory as Map
        def slot = (history["test-device-001"] ?: []) as List
        slot.any { entry ->
            (entry.ctx as Map)?.method == "getAuthorizationCode" &&
            (entry.msg as String).contains("cross-region at Stage 1")
        }

        and: "state.token NOT set"
        !state.containsKey('token') || state.token == null
    }

    def "V27.3 Stage 2 cross-region (-11260022) — retried with bizToken + regionChange; success populates state"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "EU"
        int stage1Calls = 0
        int stage2Calls = 0
        List<Map> stage2Bodies = []

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Calls++
                callback.call(authByPWDStage1Success("authcode-xregion", "acct-xregion"))
            } else if (params.uri.contains("loginByAuthorizeCode4Vesync")) {
                stage2Calls++
                // Auth-flow body is pre-serialized to a JSON String (commit 058ac2f workaround
                // for Apache HttpClient chunked-encoding rejection on VeSync's OAuth endpoint);
                // parse it back to a Map for the body-shape assertion.
                Map parsedBody = new groovy.json.JsonSlurper().parseText(params.body as String) as Map
                stage2Bodies << parsedBody
                if (stage2Calls == 1) {
                    // First stage 2: cross-region rejection
                    callback.call(exchangeStage2CrossRegion("biz-retry-001", "FR"))
                } else {
                    // Second stage 2: success after retry
                    callback.call(exchangeStage2Success("token-xregion", "acct-xregion", "FR"))
                }
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login eventually returns true"
        ok == true

        and: "Stage 1 hit once, Stage 2 hit twice (initial + cross-region retry)"
        stage1Calls == 1
        stage2Calls == 2

        and: "the first Stage 2 call did NOT include bizToken / regionChange"
        !stage2Bodies[0].containsKey("bizToken")
        !stage2Bodies[0].containsKey("regionChange")

        and: "the retry Stage 2 call DID include bizToken + regionChange=lastRegion"
        stage2Bodies[1].bizToken == "biz-retry-001"
        stage2Bodies[1].regionChange == "lastRegion"

        and: "state.countryCode is corrected from response"
        state.countryCode == "FR"

        and: "state.token is populated from the retry's response"
        state.token == "token-xregion"
        state.accountID == "acct-xregion"
    }

    def "V27.3b Stage 2 cross-region with empty countryCode emits WARN but still retries"() {
        // Pins the empty-countryCode-vs-null discrimination in the cross-region branch.
        // VeSync has been observed to return countryCode:"" with a populated bizToken;
        // a naive `if (newCountry)` truthy check would skip the country update and
        // silently cycle to retry-depth exhaustion. Fix: detect empty/blank explicitly,
        // emit a WARN (so the failure mode is diagnosable from logs), and proceed
        // with the retry using the CURRENT state.countryCode — retry is bounded by
        // MAX_CROSS_REGION_RETRIES so worst case is the exhaustion path (which itself
        // surfaces a clear ERROR).
        given:
        wireV27Credentials()
        settings.deviceRegion = "EU"
        // Pre-seed state.countryCode so the WARN message carries a meaningful current value.
        state.countryCode = "DE"
        int stage1Calls = 0
        int stage2Calls = 0

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Calls++
                callback.call(authByPWDStage1Success("empty-cc-authcode", "empty-cc-acct"))
            } else if (params.uri.contains("loginByAuthorizeCode4Vesync")) {
                stage2Calls++
                if (stage2Calls == 1) {
                    // First stage 2: cross-region rejection with empty countryCode + populated bizToken
                    Expando r = new Expando()
                    r.status = 200
                    r.data = [traceId: "t", code: -11260022, msg: "Cross region error",
                              result: [countryCode: "", bizToken: "biz-retry-empty"]]
                    callback.call(r)
                } else {
                    // Second stage 2: success after retry
                    callback.call(exchangeStage2Success("token-empty-cc", "empty-cc-acct", "DE"))
                }
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login eventually returns true (retry succeeded)"
        ok == true

        and: "Stage 1 hit once, Stage 2 hit twice (initial + cross-region retry)"
        stage1Calls == 1
        stage2Calls == 2

        and: "a WARN was emitted identifying the empty-corrective-countryCode case"
        // Quoted verbatim from the source:
        //   "exchangeAuthCode: cross-region response with no corrective countryCode; retrying with current country=DE"
        testLog.warns.any {
            it.contains("cross-region response with no corrective countryCode") &&
            it.contains("retrying with current country=DE")
        }

        and: "state.countryCode was NOT overwritten with the empty string"
        state.countryCode == "DE"

        and: "state.token is populated from the retry's response"
        state.token == "token-empty-cc"
    }

    def "V27.4 Stage 2 invalid authCode (inner code != 0, not cross-region) — no token, ERROR logged"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        int stage2Calls = 0

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success())
            } else {
                stage2Calls++
                Expando r = new Expando()
                r.status = 200
                r.data = [traceId: "t", code: -11260011, msg: "Invalid authorization code", result: null]
                callback.call(r)
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false"
        ok == false

        and: "Stage 2 was hit exactly once (no cross-region retry, code != -11260022)"
        stage2Calls == 1

        and: "ERROR log carries the inner code and msg"
        testLog.errors.any {
            it.contains("inner code=-11260011") && it.contains("msg='Invalid authorization code'")
        }

        and: "state.token NOT set"
        !state.containsKey('token') || state.token == null
    }

    def "V27.4b Stage 1 success + Stage 2 failure leaves state.accountID unpopulated (atomic-pair invariant)"() {
        // Pins the atomic-pair invariant for state.token + state.accountID:
        // pre-v2.7 single-step login wrote both fields together. The two-stage
        // refactor must preserve "both set together, or both absent" — a Stage 1
        // success followed by Stage 2 failure must NOT leave a stale state.accountID
        // on disk (it would be a phantom credential the BP13 re-auth path could
        // misinterpret as a valid prior session).
        //
        // This spec mocks Stage 1 returning a valid result (authorizeCode + accountID)
        // and Stage 2 returning an inner-code failure. After login() returns false,
        // assert that BOTH state.token AND state.accountID are absent — Stage 1's
        // accountID was buffered, not committed.
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        // Defensive: ensure no stale state.accountID from any prior spec leaks in.
        state.remove('accountID')
        state.remove('token')

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                // Stage 1: success — would historically have written state.accountID = "stage1-acct"
                Expando r = new Expando()
                r.status = 200
                r.data = [traceId: "t1", code: 0, msg: "OK",
                          result: [accountID: "stage1-acct", authorizeCode: "stage1-authcode"]]
                callback.call(r)
            } else {
                // Stage 2: failure — atomic-pair invariant says state.accountID MUST NOT persist
                Expando r = new Expando()
                r.status = 200
                r.data = [traceId: "t2", code: -11201000, msg: "Invalid password", result: null]
                callback.call(r)
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false (Stage 2 failed)"
        ok == false

        and: "state.token is NOT set"
        !state.containsKey('token') || state.token == null

        and: "state.accountID is also NOT set (atomic-pair invariant — Stage 1 buffered, did not commit)"
        // This is the load-bearing assertion: without the refactor that defers
        // the state.accountID write to exchangeAuthCode, state.accountID would
        // be "stage1-acct" here even though state.token is null.
        !state.containsKey('accountID') || state.accountID == null

        and: "Stage 2's failure produced the diagnostic ERROR (sanity check — Stage 2 was actually reached)"
        testLog.errors.any {
            it.contains("inner code=-11201000") && it.contains("msg='Invalid password'")
        }
    }

    def "V27.5 Stage 1 HTTP 200 + code=0 but missing authorizeCode — ERROR logged, no NPE"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                Expando r = new Expando()
                r.status = 200
                // code=0 (success) but result is missing the required authorizeCode field
                r.data = [traceId: "t", code: 0, msg: "OK", result: [accountID: "acct-x"]]
                callback.call(r)
            } else {
                throw new RuntimeException("V27.5: Stage 2 must not be called when Stage 1 result is malformed")
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false cleanly (no NPE)"
        noExceptionThrown()
        ok == false

        and: "ERROR log identifies the missing result fields"
        // Quoted verbatim from the source's logError line in getAuthorizationCode:
        //   "getAuthorizationCode: HTTP 200 + code=0 but missing authorizeCode/accountID — VeSync API shape changed?"
        // Narrowed from a disjunction (was: || "missing result fields") to a single
        // substring so the logError text itself is pinned — the alternate phrase
        // belongs to the recordError ctx (which writes to state.errorHistory, not
        // the log layer), so the disjunction was satisfied by an unrelated path.
        testLog.errors.any {
            it.contains("missing authorizeCode/accountID")
        }

        and: "state.token NOT set"
        !state.containsKey('token') || state.token == null
    }

    def "V27.6 Stage 2 HTTP 200 + code=0 but missing token — ERROR logged, no NPE"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success("authcode-s6", "acct-s6"))
            } else {
                Expando r = new Expando()
                r.status = 200
                // code=0 but result has no token
                r.data = [traceId: "t", code: 0, msg: "OK", result: [accountID: "acct-s6", countryCode: "US"]]
                callback.call(r)
            }
        }

        when:
        Boolean ok = driver.login()

        then: "login returns false cleanly"
        noExceptionThrown()
        ok == false

        and: "ERROR log identifies the missing token"
        // Pinned to the exact logError text from exchangeAuthCode:
        //   "exchangeAuthCode: HTTP 200 + code=0 but missing token — VeSync API shape changed?"
        // Use a slightly longer literal substring (not just "missing token") so a
        // refactor that drops the qualifier "HTTP 200 + code=0 but" — which is the
        // load-bearing diagnostic context — would fail this assertion.
        testLog.errors.any { it.contains("HTTP 200 + code=0 but missing token") }

        and: "state.token NOT set"
        !state.containsKey('token') || state.token == null
    }

    def "V27.7 terminalId persistence — same value across two consecutive logins"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        List<String> terminalIdsSeen = []

        driver.metaClass.httpPost = { Map params, Closure callback ->
            // Auth-flow body is pre-serialized to a JSON String (commit 058ac2f workaround
            // for Apache HttpClient chunked-encoding rejection on VeSync's OAuth endpoint);
            // parse it back to a Map to read the terminalId field.
            Map parsedBody = new groovy.json.JsonSlurper().parseText(params.body as String) as Map
            // Capture the terminalId from EVERY request body
            terminalIdsSeen << (parsedBody.terminalId as String)
            if (params.uri.contains("authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success())
            } else {
                callback.call(exchangeStage2Success())
            }
        }

        when: "we log in twice"
        driver.login()
        String terminalIdAfterFirstLogin = state.terminalId as String
        driver.login()

        then: "state.terminalId was set after first login and matches the on-the-wire value"
        terminalIdAfterFirstLogin != null
        terminalIdAfterFirstLogin.startsWith("2")
        terminalIdAfterFirstLogin.length() == 33

        and: "all four httpPost calls carried the same terminalId (stable per install)"
        terminalIdsSeen.size() == 4
        terminalIdsSeen.unique() == [terminalIdAfterFirstLogin]

        and: "state.terminalId did not change between the two logins"
        state.terminalId == terminalIdAfterFirstLogin
    }

    def "V27.7b terminalId is preserved across forceReinitialize() despite state.clear()"() {
        // Pins the W2 fix: forceReinitialize() must NOT regenerate state.terminalId.
        // The per-install identifier is treated as a stable fingerprint by VeSync's
        // anti-abuse heuristics; a fresh value on every full-reinit cycle would make
        // this Hubitat install look like a new device each time.
        //
        // The spec isolates the state.clear+restore step by mocking initialize() to
        // a no-op (the login mechanics are exercised by other V27 specs); we care
        // only that the terminalId survives the state wipe.
        given: "state.terminalId is set + a few other state fields would be wiped by state.clear()"
        String originalTid = "2abcdef0123456789abcdef0123456789"
        state.terminalId = originalTid
        state.token = "old-token"
        state.accountID = "old-acct"
        state.countryCode = "US"
        state.deviceList = ["some-cid": "some-configmodule"]

        and: "initialize() is mocked so we test ONLY the state-preservation step"
        driver.metaClass.initialize = { -> /* no-op — login/getDevices/poll-schedule out of scope */ }

        when:
        driver.forceReinitialize()

        then: "no exception thrown"
        noExceptionThrown()

        and: "state.terminalId is preserved EXACTLY (not regenerated)"
        state.terminalId == originalTid

        and: "other state fields WERE cleared (state.clear() ran as expected)"
        // Sanity check that we are actually exercising the state.clear() path and
        // not bypassing it via the early-exception catch block.
        !state.containsKey('token')     || state.token     == null
        !state.containsKey('accountID') || state.accountID == null
        !state.containsKey('countryCode') || state.countryCode == null
        !state.containsKey('deviceList') || state.deviceList == null
    }

    def "V27.8 stage-1 request body carries the v2.7 fields (authProtocolType, clientType, appID, terminalId)"() {
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        Map stage1Body = null

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                // Auth-flow body is pre-serialized to a JSON String (commit 058ac2f workaround
                // for Apache HttpClient chunked-encoding rejection on VeSync's OAuth endpoint);
                // parse it back to a Map for the body-shape assertion.
                stage1Body = new groovy.json.JsonSlurper().parseText(params.body as String) as Map
                callback.call(authByPWDStage1Success())
            } else {
                callback.call(exchangeStage2Success())
            }
        }

        when:
        driver.login()

        then: "stage 1 body carries the new auth-flow fields"
        stage1Body != null
        stage1Body.method == "authByPWDOrOTM"
        stage1Body.authProtocolType == "generic"
        stage1Body.clientType == "vesyncApp"
        stage1Body.appID == "eldodkfj"
        stage1Body.sourceAppID == "eldodkfj"
        stage1Body.clientVersion == "VeSync 5.6.60"
        stage1Body.terminalId != null
        (stage1Body.terminalId as String).startsWith("2")
        (stage1Body.terminalId as String).length() == 33
        stage1Body.userCountryCode == "US"
        stage1Body.osInfo == "Android"
        // clientInfo is the pyvesync identity string (PHONE_BRAND constant) — the parent
        // driver intentionally fingerprints as pyvesync for VeSync anti-abuse compatibility.
        stage1Body.clientInfo == "pyvesync"

        and: "stage 1 traceId is dynamic (NOT the legacy DEFAULT_TRACE_ID 1634265366)"
        stage1Body.traceId != null
        stage1Body.traceId != "1634265366"
        (stage1Body.traceId as String).startsWith("APP")

        and: "traceId's terminalId-suffix is 4 chars (pyvesync TERMINAL_ID[-5:-1] parity, NOT 5 chars)"
        // pyvesync uses the Python slice TERMINAL_ID[-5:-1] which is exclusive-stop
        // and yields exactly 4 chars (the 5th-from-last through the 2nd-from-last).
        // Groovy's inclusive range [-5..-1] would yield 5 chars (wrong); the correct
        // Groovy equivalent is [-5..-2]. The traceId format is "APP<4chars><10-digit-epoch>-<5-digit-seq>".
        //
        // The load-bearing discriminator is the dash POSITION, not a substring check:
        //   Correct tree (4-char suffix): dash at index 3+4+10 = 17
        //   Buggy tree   (5-char suffix): dash at index 3+5+10 = 18
        // The startsWith() assertion remains as a positive sanity check on the suffix,
        // but is NOT load-bearing on its own — a buggy 5-char output's first 4 chars
        // are identical to the correct 4-char slice, so startsWith() alone is vacuous
        // against the off-by-one. The dash-position assertion catches it cleanly.
        String expectedSuffix = (state.terminalId as String)[-5..-2]
        expectedSuffix.length() == 4
        (stage1Body.traceId as String).startsWith("APP${expectedSuffix}")
        (stage1Body.traceId as String).indexOf('-') == 17
    }

    def "V27.8b auth flow httpPost suppresses 'Expect: 100-continue' header via explicit empty Expect value"() {
        // Pins the workaround for Apache HttpClient 4.x's auto-injected 'Expect: 100-continue'
        // header on the VeSync OAuth endpoints. VeSync's auth middleware returns inner code
        // -11102086 'internal error' for requests carrying Expect: 100-continue. The fix is
        // to set Expect: "" explicitly in the headers map (alongside the body pre-serialization
        // that suppresses chunked encoding). A regression that drops or alters this header
        // value re-introduces silent auth failures on accounts that exercise the new flow.
        given:
        wireV27Credentials()
        settings.deviceRegion = "US"
        Map stage1Params = null
        Map stage2Params = null

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Params = params.clone() as Map
                callback.call(authByPWDStage1Success())
            } else if (params.uri.contains("loginByAuthorizeCode4Vesync")) {
                stage2Params = params.clone() as Map
                callback.call(exchangeStage2Success())
            }
        }

        when:
        driver.login()

        then: "Stage 1 (authByPWDOrOTM) httpPost carries an explicit empty Expect header"
        stage1Params != null
        stage1Params.headers != null
        stage1Params.headers.containsKey("Expect")
        stage1Params.headers["Expect"] == ""

        and: "Stage 2 (loginByAuthorizeCode4Vesync) httpPost carries an explicit empty Expect header"
        stage2Params != null
        stage2Params.headers != null
        stage2Params.headers.containsKey("Expect")
        stage2Params.headers["Expect"] == ""
    }

    def "V27.9 Stage 2 cross-region thrash exhausts MAX_CROSS_REGION_RETRIES — returns false with ERROR + recordError, no stack overflow"() {
        // Pins the contract of the retry-depth safety guard in exchangeAuthCode():
        //   if (retryDepth >= MAX_CROSS_REGION_RETRIES) -> logError + recordError + return false
        // A future refactor that removes the guard (or off-by-ones the comparison
        // operator from >= to > / inverts the condition) would re-introduce unbounded
        // recursion and stack overflow risk on a misbehaving cross-region response.
        // This spec asserts the load-bearing properties of the guard.
        //
        // MAX_CROSS_REGION_RETRIES = 2. Call flow when Stage 2 always returns
        // cross-region (signature: exchangeAuthCode(authCode, stage1AccountID, bizToken, regionChange, retryDepth)):
        //   exchangeAuthCode(authCode, acct, null, null, 0)             retryDepth=0 (< 2): httpPost #1 fires, recurses
        //   exchangeAuthCode(authCode, acct, biz,  "lastRegion", 1)     retryDepth=1 (< 2): httpPost #2 fires, recurses
        //   exchangeAuthCode(authCode, acct, biz,  "lastRegion", 2)     retryDepth=2 (== 2): guard trips, NO httpPost,
        //                                                                                    logError + recordError, returns false
        // -> Stage 2 httpPost call count = 2 (NOT 3).
        given:
        wireV27Credentials()
        settings.deviceRegion = "EU"
        int stage1Calls = 0
        int stage2Calls = 0
        state.errorHistory = [:]

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                stage1Calls++
                callback.call(authByPWDStage1Success("thrash-authcode", "thrash-acct"))
            } else if (params.uri.contains("loginByAuthorizeCode4Vesync")) {
                stage2Calls++
                // ALWAYS return cross-region — server keeps insisting on a different region
                callback.call(exchangeStage2CrossRegion("thrash-biz-${stage2Calls}", "FR"))
            }
        }

        when:
        Boolean loginResult = driver.login()

        then: "login returns false (guard tripped, no stack overflow)"
        noExceptionThrown()
        loginResult == false

        and: "Stage 1 fired exactly once"
        stage1Calls == 1

        and: "Stage 2 httpPost fired exactly MAX_CROSS_REGION_RETRIES=2 times"
        // First call (retryDepth=0) + first retry (retryDepth=1). The third
        // invocation of exchangeAuthCode (retryDepth=2) hits the guard BEFORE
        // making an httpPost — so the count is 2, not 3.
        stage2Calls == 2

        and: "ERROR log identifies the retry-depth exhaustion"
        // Quoted verbatim from the source:
        //   "exchangeAuthCode: cross-region retry depth ${retryDepth} exceeded MAX_CROSS_REGION_RETRIES=${MAX_CROSS_REGION_RETRIES} — giving up"
        // At guard-trip time retryDepth=2 and MAX_CROSS_REGION_RETRIES=2.
        testLog.errors.any {
            it.contains("cross-region retry depth") &&
            it.contains("exceeded MAX_CROSS_REGION_RETRIES") &&
            it.contains("giving up")
        }

        and: "recordError was invoked with site='exchangeAuthCode'"
        // recordError writes to state.errorHistory[<dni>]; the harness's TestDevice
        // has deviceNetworkId = "test-device-001".
        Map history = state.errorHistory as Map
        history != null
        history["test-device-001"] != null
        def slot = history["test-device-001"] as List
        slot.any { entry ->
            (entry.ctx as Map)?.method == "exchangeAuthCode" &&
            (entry.msg as String).contains("cross-region retry depth exceeded")
        }

        and: "state.token is NOT set (guard correctly refused to declare success)"
        !state.containsKey('token') || state.token == null

        and: "state.countryCode reflects the LAST corrective value seen during the retry cycle"
        // Pre-skill QA NIT 4 design choice: on retry-depth exhaustion, the
        // intentional behavior is to LEAVE state.countryCode at the last
        // corrected value (the "best guess" picked up from the cross-region
        // response chain) — not to roll back to the original wrong value.
        // The thrash mock supplies "FR" in every cross-region response, so the
        // last corrective value seen before the guard tripped is "FR".
        // A future refactor that clears state.countryCode on exhaustion (e.g.
        // "reset to a clean slate") would fail this assertion, surfacing the
        // unintentional design drift.
        state.countryCode == "FR"
    }

    def "V27.10 generateTraceId modulo-99999 clamps state.traceSeq at the wraparound boundary"() {
        // Regression guard for the traceSeq modulo clamp in generateTraceId():
        //   Integer prev = ((state.traceSeq ?: 0) as Integer) % 99999
        //   Integer seq  = prev + 1
        // Without the modulo, a long-lived install would eventually overflow
        // Integer.MAX_VALUE on its ~2.1B-th traceId. The clamp keeps state.traceSeq in
        // [1..99999] inclusive so the 5-digit suffix in the generated traceId stays
        // well-formed across the wraparound boundary.
        //
        // login() calls generateTraceId twice (Stage 1 + Stage 2). Starting from
        // state.traceSeq = 99999, the two successive values must be 1 then 2 — proving
        // both that the modulo wrapped 99999 to 0 (then 0+1=1) and that the next call
        // wrapped 1 to 1 (then 1+1=2).
        given: "state.traceSeq sits at the modulo boundary (99999)"
        wireV27Credentials()
        state.traceSeq = 99999
        List<String> traceIdsSeen = []
        driver.metaClass.httpPost = { Map params, Closure callback ->
            // Auth-flow body is pre-serialized to a JSON String (commit 058ac2f workaround
            // for Apache HttpClient chunked-encoding rejection on VeSync's OAuth endpoint);
            // parse it back to a Map to read the traceId field.
            Map parsedBody = new groovy.json.JsonSlurper().parseText(params.body as String) as Map
            traceIdsSeen << (parsedBody.traceId as String)
            if (params.uri.contains("authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success())
            } else {
                callback.call(exchangeStage2Success())
            }
        }

        when: "login is called (Stage 1 + Stage 2 each generate one traceId)"
        driver.login()

        then: "state.traceSeq wrapped to a small value (NOT 100001 or higher)"
        state.traceSeq == 2

        and: "Stage 1 traceId ends with the wrapped 5-digit suffix -00001"
        traceIdsSeen.size() == 2
        traceIdsSeen[0].endsWith("-00001")

        and: "Stage 2 traceId increments by 1 (still in the 5-digit range)"
        traceIdsSeen[1].endsWith("-00002")
    }

    def "V27.11 Stage 2 response without accountID falls back to stage1 accountID (W1 atomic-pair invariant)"() {
        // Regression guard for the acctId fallback branch in exchangeAuthCode():
        //   state.accountID = acctId ?: stage1AccountID
        // Stage 2's response normally echoes the same accountID that Stage 1 returned,
        // but if Stage 2 ever omits the field (server-side anomaly), this fork commits
        // the buffered stage1AccountID value so the atomic-pair invariant (state.token
        // and state.accountID are both set or both absent) holds. Without the fallback,
        // state.accountID would be null and the first device-list poll would silently
        // fail authorization.
        given:
        wireV27Credentials()

        driver.metaClass.httpPost = { Map params, Closure callback ->
            if (params.uri.contains("authByPWDOrOTM")) {
                callback.call(authByPWDStage1Success("auth-fallback", "acct-from-stage1"))
            } else {
                // Stage 2 response: token + countryCode present, accountID field OMITTED
                Expando r = new Expando()
                r.status = 200
                r.data = [
                    traceId: "test-trace-stage2-no-acctid",
                    code:    0,
                    msg:     "OK",
                    result:  [
                        // NO accountID field — server returned an anomalous shape
                        acceptLanguage: "en",
                        countryCode: "US",
                        token:       "bearer-fallback",
                        bizToken:    "",
                        currentRegion: ""
                    ]
                ]
                callback.call(r)
            }
        }

        when:
        driver.login()

        then: "state.token is set from Stage 2's response"
        state.token == "bearer-fallback"

        and: "state.accountID falls back to the value Stage 1 buffered (NOT null)"
        state.accountID == "acct-from-stage1"

        and: "no error logged — graceful fallback path"
        testLog.errors.isEmpty()
    }

    // -------------------------------------------------------------------------
    // captureDiagnosticsFor() — privacy-relevant truncation of state.terminalId
    //
    // The library renderer in LevoitDiagnosticsLib only displays the values
    // captureDiagnosticsFor returns; the truncation contract itself is
    // implemented in the parent driver's captureDiagnosticsFor() method. These
    // specs pin the contract directly so a future refactor that drops the
    // truncation (or expands it from 8 to 33 chars, leaking the full identifier)
    // is caught at the unit-test layer.
    // -------------------------------------------------------------------------

    def "captureDiagnosticsFor truncates state.terminalId to first 8 chars + ellipsis"() {
        given: "state.terminalId is set to a full 33-char identifier"
        state.terminalId = "2abcdef0123456789abcdef0123456789"

        when:
        Map ctx = driver.captureDiagnosticsFor("any-dni")

        then: "the returned terminalId is truncated to exactly first 8 chars + Unicode ellipsis"
        // Exact-equals (not contains) so a future change from .take(8) to
        // .take(33) (full leak) or to .take(4) (over-truncation) both fail.
        ctx.terminalId == "2abcdef0…"
        // Length sanity: 8 visible chars + 1 ellipsis = 9.
        (ctx.terminalId as String).length() == 9
    }

    def "captureDiagnosticsFor returns '(not set)' for terminalId when state.terminalId is null"() {
        given: "state.terminalId is not set (fresh install or pre-v2.7 state)"
        // Explicitly clear in case prior specs left it set.
        state.remove('terminalId')

        when:
        Map ctx = driver.captureDiagnosticsFor("any-dni")

        then: "the returned terminalId falls back to the documented sentinel"
        ctx.terminalId == "(not set)"
    }
}
