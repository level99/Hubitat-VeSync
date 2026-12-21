package drivers

import org.yaml.snakeyaml.Yaml
import spock.lang.Shared
import spock.lang.Unroll
import support.HubitatSpec

/**
 * DriverFixtureConformanceSpec — the driver must send what its own request fixture says.
 *
 * tests/fixtures/<model>.yaml hand-describes, under `requests:`, the bypassV2 payload
 * each operation sends (`payload.method` + `payload.data`). PyvesyncCoverageSpec
 * compares those fixtures with pyvesync's canonical fixtures but never runs driver
 * code, so a driver could drift from its own fixture unnoticed. This spec closes that
 * link: for every operation in every request fixture it runs the mapped driver command
 * in the harness and asserts the request the driver actually sends has the fixture's
 * method and the fixture's data KEY set (values are not compared). Driver == fixture
 * (here) and fixture == pyvesync (PyvesyncCoverageSpec) together give driver == pyvesync.
 *
 * The mapping table FIXTURE_COMMANDS below is the one place an operation is tied to a
 * driver call. Rows are generated from the fixture files, not from the table, so:
 *   - a fixture file with a `requests:` section but no table entry FAILS,
 *   - an operation with no mapping FAILS,
 *   - a table operation that no longer exists in its fixture FAILS (stale mapping).
 * An operation that genuinely cannot be driven may be waived with a non-empty `waive:`
 * reason; waived rows pass but carry the reason in the test name, so nothing is
 * skipped silently. An open driver-vs-fixture finding may be recorded with `mismatch:`,
 * which names the wrong shape the driver sends. That row still runs the driver and
 * stays green only while the driver sends exactly that recorded shape and not the
 * fixture's; conformance, no request, or any other shape turns it red.
 *
 * Per-operation keys:
 *   call     — { driver -> ... } the command to run
 *   off      — true to start with switch=off (default: switch=on, so auto-on guards
 *              do not add a power write and C3 gates do not suppress the write)
 *   state    — Map merged into driver state before the call (e.g. hardware variant)
 *   exact    — true to also compare the data VALUES: every matching request's data must equal
 *              the fixture's payload.data (for payloads whose values the driver computes)
 *   waive    — reason string; the operation is not driven
 *   mismatch — [why: <reported finding>, sends: <method the driver sends>,
 *              keys: [<data keys the driver sends>]] for a known, reported mismatch
 *
 * Matching rule: among the requests sent during the call, the ones whose method equals
 * the fixture method are the operation's writes (an auto-on or follow-up write with a
 * different method is ignored). There must be at least one, and every one must carry
 * exactly the fixture's data keys.
 */
class DriverFixtureConformanceSpec extends HubitatSpec {

    // The base class compiles this once per spec; each row then swaps in its own
    // driver (compiled once per file via the @Shared driverClasses map).
    @Override
    String driverSourcePath() { "Drivers/Levoit/LevoitCore200S.groovy" }

    @Override
    Map defaultSettings() { [descriptionTextEnable: false, debugOutput: false] }

    static final Map<String, Map> FIXTURE_COMMANDS = [
        // ----- Purifiers: Core line (old API) -----
        "Core200S.yaml": [driver: "LevoitCore200S.groovy", ops: [
            turn_on:         [off: true, call: { d -> d.on() }],
            turn_off:        [call: { d -> d.off() }],
            set_fan_speed:   [call: { d -> d.setSpeed("high") }],
            set_manual_mode: [call: { d -> d.setMode("manual") },
                              mismatch: [why: "fixture and pyvesync send setLevel {id, level, type}; the cloud also accepts our setPurifierMode (live-verified 2026-11-30)",
                                         sends: "setPurifierMode", keys: ["mode"]]],
            set_sleep_mode:  [call: { d -> d.setMode("sleep") }],
            update:          [call: { d -> d.update() }],
        ]],
        "Core300S.yaml": [driver: "LevoitCore300S.groovy", ops: [
            turn_on:        [off: true, call: { d -> d.on() }],
            turn_off:       [call: { d -> d.off() }],
            set_fan_speed:  [call: { d -> d.setSpeed("high") }],
            set_auto_mode:  [call: { d -> d.setMode("auto") }],
            set_sleep_mode: [call: { d -> d.setMode("sleep") }],
            update:         [call: { d -> d.update() }],
        ]],
        "Core400S.yaml": [driver: "LevoitCore400S.groovy", ops: [
            turn_on:        [off: true, call: { d -> d.on() }],
            turn_off:       [call: { d -> d.off() }],
            set_fan_speed:  [call: { d -> d.setSpeed("high") }],
            set_auto_mode:  [call: { d -> d.setMode("auto") }],
            set_sleep_mode: [call: { d -> d.setMode("sleep") }],
            update:         [call: { d -> d.update() }],
        ]],
        "Core600S.yaml": [driver: "LevoitCore600S.groovy", ops: [
            turn_on:        [off: true, call: { d -> d.on() }],
            turn_off:       [call: { d -> d.off() }],
            set_fan_speed:  [call: { d -> d.setSpeed("high") }],
            set_auto_mode:  [call: { d -> d.setMode("auto") }],
            set_sleep_mode: [call: { d -> d.setMode("sleep") }],
            update:         [call: { d -> d.update() }],
        ]],

        // ----- Purifiers: V2-API line -----
        "LAP-V201S.yaml": [driver: "LevoitVital200S.groovy", ops: [
            turn_on:          [off: true, call: { d -> d.on() }],
            turn_off:         [call: { d -> d.off() }],
            set_fan_speed:    [call: { d -> d.setSpeed("high") }],
            set_manual_mode:  [call: { d -> d.setMode("manual") }],
            set_auto_mode:    [call: { d -> d.setMode("auto") }],
            set_sleep_mode:   [call: { d -> d.setMode("sleep") }],
            set_pet_mode:     [call: { d -> d.setMode("pet") }],
            turn_on_display:  [call: { d -> d.setDisplay("on") }],
            turn_off_display: [call: { d -> d.setDisplay("off") }],
            update:           [call: { d -> d.update() }],
        ]],
        "LAP-V102S.yaml": [driver: "LevoitVital100S.groovy", ops: [
            turn_on:          [off: true, call: { d -> d.on() }],
            turn_off:         [call: { d -> d.off() }],
            set_fan_speed:    [call: { d -> d.setSpeed("high") }],
            set_manual_mode:  [call: { d -> d.setMode("manual") }],
            set_auto_mode:    [call: { d -> d.setMode("auto") }],
            set_sleep_mode:   [call: { d -> d.setMode("sleep") }],
            set_pet_mode:     [call: { d -> d.setMode("pet") }],
            turn_on_display:  [call: { d -> d.setDisplay("on") }],
            turn_off_display: [call: { d -> d.setDisplay("off") }],
            update:           [call: { d -> d.update() }],
        ]],
        "LAP-B851S-WUS.yaml": [driver: "LevoitSproutAir.groovy", ops: [
            turn_on:                   [off: true, call: { d -> d.on() }],
            turn_off:                  [call: { d -> d.off() }],
            set_auto_mode:             [call: { d -> d.setMode("auto") }],
            set_sleep_mode:            [call: { d -> d.setMode("sleep") }],
            set_manual_mode_via_level: [call: { d -> d.setMode("manual") }],
            set_fan_speed:             [call: { d -> d.setSpeed("medium") }],
            turn_on_display:           [call: { d -> d.setDisplay("on") }],
            turn_off_display:          [call: { d -> d.setDisplay("off") }],
            turn_on_child_lock:        [call: { d -> d.setChildLock("on") }],
            turn_off_child_lock:       [call: { d -> d.setChildLock("off") }],
            set_nightlight_on:         [call: { d -> d.setNightlightMode("on") }],
            set_nightlight_dim:        [call: { d -> d.setNightlightMode("dim") }],
            set_nightlight_off:        [call: { d -> d.setNightlightMode("off") }],
            update:                    [call: { d -> d.update() }],
        ]],
        "LAP-EL551S-WUS.yaml": [driver: "LevoitEverestAir.groovy", ops: [
            turn_on:             [off: true, call: { d -> d.on() }],
            turn_off:            [call: { d -> d.off() }],
            set_auto_mode:       [call: { d -> d.setMode("auto") }],
            set_sleep_mode:      [call: { d -> d.setMode("sleep") }],
            set_turbo_mode:      [call: { d -> d.setMode("turbo") }],
            set_fan_speed_1:     [call: { d -> d.setSpeed("low") }],
            set_fan_speed_3:     [call: { d -> d.setSpeed("high") }],
            display_on:          [call: { d -> d.setDisplay("on") }],
            display_off:         [call: { d -> d.setDisplay("off") }],
            child_lock_on:       [call: { d -> d.setChildLock("on") }],
            light_detection_on:  [call: { d -> d.setLightDetection("on") }],
            light_detection_off: [call: { d -> d.setLightDetection("off") }],
            reset_filter:        [call: { d -> d.resetFilter() }],
            get_status:          [call: { d -> d.update() }],
        ]],

        // ----- Humidifiers: V2-API line -----
        "LEH-S601S.yaml": [driver: "LevoitSuperior6000S.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level:          [call: { d -> d.setMistLevel(2) }],
            set_humidity:            [call: { d -> d.setTargetHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            turn_off_drying_mode:    [call: { d -> d.setDryingMode("off") }],
            // Driver-only operations (no pyvesync fixture), live-verified 2026-12-13.
            set_humidity_mode:       [call: { d -> d.setMode("humidity") }],
            start_drying_2_hours:    [off: true, call: { d -> d.startDrying("2 hours") }],
            start_drying_30_minutes: [off: true, call: { d -> d.startDrying("30 minutes") }],
            // stopDrying is sent only while a cycle runs (with none, it would turn the unit off).
            stop_drying:             [state: [lastDryingMode: "active"], call: { d -> d.stopDrying() }],
            // exact: the body is a boolean, not the 0/1 the other switches send.
            turn_on_water_shortage_drying:  [exact: true, call: { d -> d.setWaterShortageDrying("on") }],
            turn_off_water_shortage_drying: [exact: true, call: { d -> d.setWaterShortageDrying("off") }],
            update:                  [call: { d -> d.update() }],
        ]],
        "LEH-B381S-WUS.yaml": [driver: "LevoitSproutHumidifier.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_sleep_mode:          [call: { d -> d.setMode("sleep") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level:          [call: { d -> d.setMistLevel(2) }],
            set_humidity:            [call: { d -> d.setHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_child_lock:      [call: { d -> d.setChildLock("on") }],
            turn_off_child_lock:     [call: { d -> d.setChildLock("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            turn_on_drying_mode:     [call: { d -> d.setDryingMode("on") }],
            turn_off_drying_mode:    [call: { d -> d.setDryingMode("off") }],
            turn_on_nightlight:        [call: { d -> d.setNightlight("on") }],
            turn_off_nightlight:       [call: { d -> d.setNightlight("off") }],
            set_nightlight_brightness: [call: { d -> d.setNightlight("on", 50) }],
            update:                  [call: { d -> d.update() }],
        ]],
        "LUH-M101S-WUS.yaml": [driver: "LevoitOasisMist1000S.groovy", ops: [
            turn_on:                   [off: true, call: { d -> d.on() }],
            turn_off:                  [call: { d -> d.off() }],
            set_auto_mode:             [call: { d -> d.setMode("auto") }],
            set_sleep_mode:            [call: { d -> d.setMode("sleep") }],
            set_manual_mode:           [call: { d -> d.setMode("manual") }],
            set_mist_level:            [call: { d -> d.setMistLevel(5) }],
            set_humidity:              [call: { d -> d.setHumidity(50) }],
            turn_on_display:           [call: { d -> d.setDisplay("on") }],
            turn_off_display:          [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:    [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop:   [call: { d -> d.setAutoStop("off") }],
            // The nightlight commands are gated to the EU variant (the only one with the hardware).
            turn_on_nightlight:        [state: [deviceType: "LUH-M101S-WEUR"], call: { d -> d.setNightlight("on") }],
            turn_off_nightlight:       [state: [deviceType: "LUH-M101S-WEUR"], call: { d -> d.setNightlight("off") }],
            set_nightlight_brightness: [state: [deviceType: "LUH-M101S-WEUR"], call: { d -> d.setNightlight("on", 70) }],
            update:                    [call: { d -> d.update() }],
        ]],
        "LUH-A603S-WUS.yaml": [driver: "LevoitLV600SHubConnect.groovy", ops: [
            turn_on:          [off: true, call: { d -> d.on() }],
            turn_off:         [call: { d -> d.off() }],
            set_auto_mode:    [call: { d -> d.setMode("auto") }],
            set_sleep_mode:   [call: { d -> d.setMode("sleep") }],
            set_manual_mode:  [call: { d -> d.setMode("manual") }],
            set_mist_level:   [call: { d -> d.setMistLevel(2) }],
            set_warm_level:   [call: { d -> d.setWarmMistLevel(3) }],
            set_humidity:     [call: { d -> d.setHumidity(50) }],
            turn_on_display:  [call: { d -> d.setDisplay("on") }],
            turn_off_display: [call: { d -> d.setDisplay("off") }],
            update:           [call: { d -> d.update() }],
        ]],

        // ----- Humidifiers: old API (VeSyncHumid200300S class) -----
        "Classic200S.yaml": [driver: "LevoitClassic200S.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level:          [call: { d -> d.setMistLevel(2) }],
            set_humidity:            [call: { d -> d.setHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            update:                  [call: { d -> d.update() }],
        ]],
        "Classic300S.yaml": [driver: "LevoitClassic300S.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_sleep_mode:          [call: { d -> d.setMode("sleep") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level:          [call: { d -> d.setMistLevel(2) }],
            set_humidity:            [call: { d -> d.setHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            set_nightlight_off:      [call: { d -> d.setNightLight("off") }],
            set_nightlight_dim:      [call: { d -> d.setNightLight("dim") }],
            set_nightlight_bright:   [call: { d -> d.setNightLight("bright") }],
            update:                  [call: { d -> d.update() }],
        ]],
        "LUH-D301S.yaml": [driver: "LevoitDual200S.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level_1:        [call: { d -> d.setMistLevel(1) }],
            set_mist_level_2:        [call: { d -> d.setMistLevel(2) }],
            set_humidity:            [call: { d -> d.setHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            update:                  [call: { d -> d.update() }],
        ]],
        "LUH-A602S.yaml": [driver: "LevoitLV600S.groovy", ops: [
            turn_on:                 [off: true, call: { d -> d.on() }],
            turn_off:                [call: { d -> d.off() }],
            set_auto_mode:           [call: { d -> d.setMode("auto") }],
            set_sleep_mode:          [call: { d -> d.setMode("sleep") }],
            set_manual_mode:         [call: { d -> d.setMode("manual") }],
            set_mist_level:          [call: { d -> d.setMistLevel(2) }],
            set_warm_level:          [call: { d -> d.setWarmMistLevel(3) }],
            set_warm_off:            [call: { d -> d.setWarmMistLevel(0) }],
            set_humidity:            [call: { d -> d.setHumidity(50) }],
            turn_on_display:         [call: { d -> d.setDisplay("on") }],
            turn_off_display:        [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:  [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop: [call: { d -> d.setAutoStop("off") }],
            update:                  [call: { d -> d.update() }],
        ]],
        "LUH-O451S-WUS.yaml": [driver: "LevoitOasisMist450S.groovy", ops: [
            turn_on:                    [off: true, call: { d -> d.on() }],
            turn_off:                   [call: { d -> d.off() }],
            set_auto_mode:              [call: { d -> d.setMode("auto") }],
            set_sleep_mode:             [call: { d -> d.setMode("sleep") }],
            set_manual_mode:            [call: { d -> d.setMode("manual") }],
            set_humidity_mode_REJECTED: [waive: "negative fixture: records the mode value the cloud rejects; no driver command sends it"],
            set_mist_level:             [call: { d -> d.setMistLevel(2) }],
            set_warm_level:             [call: { d -> d.setWarmMistLevel(2) }],
            set_warm_off:               [call: { d -> d.setWarmMistLevel(0) }],
            set_humidity:               [call: { d -> d.setHumidity(50) }],
            turn_on_display:            [call: { d -> d.setDisplay("on") }],
            turn_off_display:           [call: { d -> d.setDisplay("off") }],
            turn_on_automatic_stop:     [call: { d -> d.setAutoStop("on") }],
            turn_off_automatic_stop:    [call: { d -> d.setAutoStop("off") }],
            update:                     [call: { d -> d.update() }],
        ]],
        // The EU variant's RGB nightlight; the commands are gated to that variant.
        "LUH-O451S-WEU.yaml": [driver: "LevoitOasisMist450S.groovy", ops: [
            // exact: the RGB, brightness and slider are computed by the driver, so values are compared.
            set_rgb_nightlight:         [exact: true, state: [deviceType: "LUH-O451S-WEU"], call: { d -> d.setColor([hue: 3, saturation: 100, level: 100]) }],
            turn_off_rgb_nightlight:    [exact: true, state: [deviceType: "LUH-O451S-WEU", nightlightHue: 10.8, nightlightSaturation: 100,
                                                          nightlightBrightness: 40, nightlightColorMode: "color"],
                                         call: { d -> d.setNightlightSwitch("off") }],
        ]],

        // ----- Fans -----
        "LTF-F422S.yaml": [driver: "LevoitTowerFan.groovy", ops: [
            turn_on:              [off: true, call: { d -> d.on() }],
            turn_off:             [call: { d -> d.off() }],
            set_fan_speed:        [call: { d -> d.setSpeed(5) }],
            set_normal_mode:      [call: { d -> d.setMode("normal") }],
            set_turbo_mode:       [call: { d -> d.setMode("turbo") }],
            set_auto_mode:        [call: { d -> d.setMode("auto") }],
            set_sleep_mode:       [call: { d -> d.setMode("sleep") }],
            turn_on_oscillation:  [call: { d -> d.setOscillation("on") }],
            turn_off_oscillation: [call: { d -> d.setOscillation("off") }],
            turn_on_mute:         [call: { d -> d.setMute("on") }],
            turn_off_mute:        [call: { d -> d.setMute("off") }],
            turn_on_display:      [call: { d -> d.setDisplay("on") }],
            turn_off_display:     [call: { d -> d.setDisplay("off") }],
            set_timer_off:        [call: { d -> d.setTimer(3600, "off") }],
            set_timer_on:         [call: { d -> d.setTimer(1800, "on") }],
            clear_timer:          [state: [timerId: 42], call: { d -> d.cancelTimer() }],
            update:               [call: { d -> d.update() }],
        ]],
        "LPF-R432S.yaml": [driver: "LevoitPedestalFan.groovy", ops: [
            turn_on:                         [off: true, call: { d -> d.on() }],
            turn_off:                        [call: { d -> d.off() }],
            set_fan_speed:                   [call: { d -> d.setSpeed(5) }],
            set_normal_mode:                 [call: { d -> d.setMode("normal") }],
            set_turbo_mode:                  [call: { d -> d.setMode("turbo") }],
            set_eco_mode:                    [call: { d -> d.setMode("eco") }],
            set_sleep_mode:                  [call: { d -> d.setMode("sleep") }],
            turn_on_horizontal_oscillation:  [call: { d -> d.setHorizontalOscillation("on") }],
            turn_off_horizontal_oscillation: [call: { d -> d.setHorizontalOscillation("off") }],
            turn_on_vertical_oscillation:    [call: { d -> d.setVerticalOscillation("on") }],
            turn_off_vertical_oscillation:   [call: { d -> d.setVerticalOscillation("off") }],
            set_horizontal_range:            [call: { d -> d.setHorizontalRange(10, 80) }],
            set_vertical_range:              [call: { d -> d.setVerticalRange(20, 70) }],
            turn_on_mute:                    [call: { d -> d.setMute("on") }],
            turn_off_mute:                   [call: { d -> d.setMute("off") }],
            turn_on_display:                 [call: { d -> d.setDisplay("on") }],
            turn_off_display:                [call: { d -> d.setDisplay("off") }],
            update:                          [call: { d -> d.update() }],
        ]],
    ]

    static final File FIXTURE_DIR = new File("tests/fixtures")

    // Driver classes compiled once per file across all rows of this spec.
    @Shared Map<String, Class> driverClasses = [:]

    /** Every fixture file that carries a non-empty `requests:` section, sorted. */
    static List<File> requestFixtureFiles() {
        Yaml y = new Yaml()
        (FIXTURE_DIR.listFiles({ File f -> f.name.endsWith(".yaml") } as FileFilter) ?: [] as File[])
            .findAll { File f -> ((y.load(f.text) as Map)?.requests as Map) }
            .sort { it.name }
    }

    /** One row per (fixture, operation): [fixtureFile, opName, method, dataKeys]. */
    static List<List<Object>> buildRows() {
        Yaml y = new Yaml()
        List<List<Object>> rows = []
        for (File f in requestFixtureFiles()) {
            Map requests = (y.load(f.text) as Map).requests as Map
            requests.each { String op, Object body ->
                Map payload = (body as Map)?.payload as Map
                List keys = ((payload?.data as Map)?.keySet() ?: []) as List
                rows << [f.name, op, payload?.method as String, keys.sort()]
            }
        }
        return rows
    }

    @Shared List<List<Object>> rows = buildRows()

    private def driverFor(String driverFile) {
        Class cls = driverClasses.computeIfAbsent(driverFile) { String fn ->
            loadDriverClass("Drivers/Levoit/${fn}")
        }
        def d = cls.getDeclaredConstructor().newInstance()
        wireSandbox(d)
        return d
    }

    private static String rowLabel(String fixtureFile, String op) {
        Map fixtureEntry = FIXTURE_COMMANDS[fixtureFile] as Map
        if (!fixtureEntry) return "UNMAPPED fixture (no FIXTURE_COMMANDS entry)"
        Map entry = (fixtureEntry.ops as Map)?.get(op) as Map
        if (!entry) return "UNMAPPED operation"
        if (entry.containsKey("waive")) return "WAIVED (${entry.waive})"
        if (entry.containsKey("mismatch")) return "KNOWN MISMATCH (${(entry.mismatch as Map)?.why ?: entry.mismatch})"
        return "driver sends it"
    }

    private static List dataKeys(Map req) {
        (((req?.data ?: [:]) as Map).keySet() as List).sort()
    }

    /** Null when the sent requests conform to the fixture, else a description of why not. */
    private static String nonConformance(List<Map> sent, String method, List keys) {
        List<Map> matching = sent.findAll { it.method == method }
        if (!matching) {
            return "the driver sent no '${method}' request; requests sent: " +
                sent.collect { "${it.method} ${dataKeys(it)}" }
        }
        for (Map req : matching) {
            List actual = dataKeys(req)
            if (actual != keys) {
                return "'${method}' data keys differ from the fixture: driver ${actual}, fixture ${keys}, " +
                    "only in driver ${actual - keys}, only in fixture ${keys - actual}"
            }
        }
        return null
    }

    @Unroll
    def "#fixtureFile #opName: #label"() {
        given: "the fixture and operation are mapped to a driver command"
        Map fixtureEntry = FIXTURE_COMMANDS[fixtureFile] as Map
        assert fixtureEntry :
            "tests/fixtures/${fixtureFile} has a requests: section but no FIXTURE_COMMANDS entry " +
            "in DriverFixtureConformanceSpec; add its driver and an entry per operation"
        Map opEntry = (fixtureEntry.ops as Map)?.get(opName) as Map
        assert opEntry :
            "tests/fixtures/${fixtureFile} operation '${opName}' has no FIXTURE_COMMANDS mapping; " +
            "map it to the driver command that sends it, or waive it with a reason"
        assert fixtureMethod : "tests/fixtures/${fixtureFile} ${opName}: payload.method is missing"

        boolean waived = opEntry.containsKey("waive")
        boolean knownMismatch = opEntry.containsKey("mismatch")
        assert !(waived && knownMismatch) : "${fixtureFile} ${opName}: use waive OR mismatch, not both"
        if (waived) {
            assert (opEntry.waive as String)?.trim() : "a waiver needs a non-empty reason"
        } else {
            assert opEntry.call instanceof Closure : "${fixtureFile} ${opName}: mapping has no call closure"
        }
        Map mm = knownMismatch ? (opEntry.mismatch as Map) : null
        if (knownMismatch) {
            assert mm instanceof Map && (mm.why as String)?.trim() && (mm.sends as String)?.trim() &&
                   mm.keys instanceof List :
                "${fixtureFile} ${opName}: mismatch must be [why: <reason>, sends: <method>, keys: [<data keys>]]"
            assert !(mm.sends == fixtureMethod && (mm.keys as List).sort() == fixtureKeys) :
                "${fixtureFile} ${opName}: the recorded mismatch shape equals the fixture's shape"
        }

        when: "the mapped command runs (waived operations are not driven)"
        List<Map> sent = []
        if (!waived) {
            def d = driverFor(fixtureEntry.driver as String)
            String sw = opEntry.off ? "off" : "on"
            testDevice.sendEvent(name: "switch", value: sw)
            state.switch = sw
            state.putAll((opEntry.state ?: [:]) as Map)
            (opEntry.call as Closure).call(d)
            sent = testParent.allRequests.collect { it }
        }
        String problem = waived ? null : nonConformance(sent, fixtureMethod as String, fixtureKeys as List)

        then: "the driver's request has the fixture's method and data keys"
        if (knownMismatch) {
            // A recorded open finding: the row stays green only while the driver still sends
            // exactly the recorded wrong shape. Conformance, no request, or any other shape
            // turns it red, so the entry has to be revisited.
            assert problem != null :
                "${fixtureFile} ${opName}: the recorded mismatch no longer reproduces; the driver now " +
                "conforms, so remove the `mismatch:` key from FIXTURE_COMMANDS"
            String shapeProblem = nonConformance(sent, mm.sends as String, (mm.keys as List).sort())
            assert shapeProblem == null :
                "${fixtureFile} ${opName}: the driver no longer sends the recorded mismatch " +
                "(${mm.sends} ${(mm.keys as List).sort()}): ${shapeProblem}\n" +
                "  driver: Drivers/Levoit/${fixtureEntry.driver}"
        } else {
            assert problem == null :
                "${fixtureFile} ${opName}: ${problem}\n  driver: Drivers/Levoit/${fixtureEntry.driver}"
            if (opEntry.exact) {
                Map fixtureData = ((((new Yaml().load(new File(FIXTURE_DIR, fixtureFile as String).text) as Map)
                    .requests as Map)[opName] as Map).payload as Map).data as Map
                sent.findAll { it.method == fixtureMethod }.each { Map req ->
                    assert (req.data as Map) == fixtureData :
                        "${fixtureFile} ${opName}: data values differ: driver ${req.data}, fixture ${fixtureData}"
                }
            }
        }

        where:
        [fixtureFile, opName, fixtureMethod, fixtureKeys] << rows
        label = rowLabel(fixtureFile as String, opName as String)
    }

    def "every FIXTURE_COMMANDS entry still matches a fixture file and operation"() {
        given:
        Yaml y = new Yaml()
        List<String> stale = []

        when:
        FIXTURE_COMMANDS.each { String fixtureFile, Map entry ->
            File f = new File(FIXTURE_DIR, fixtureFile)
            Map requests = f.exists() ? ((y.load(f.text) as Map)?.requests as Map) : null
            if (requests == null) {
                stale << "${fixtureFile}: no such fixture file with a requests: section"
                return
            }
            assert new File("Drivers/Levoit/${entry.driver}").exists() :
                "${fixtureFile}: mapped driver Drivers/Levoit/${entry.driver} does not exist"
            ((entry.ops as Map).keySet() - requests.keySet()).each { stale << "${fixtureFile}: ${it}" }
        }

        then:
        assert stale.isEmpty() :
            "FIXTURE_COMMANDS maps operations no fixture defines any more (remove them): ${stale}"
    }

    def "the request fixtures and FIXTURE_COMMANDS cover exactly the same files"() {
        given: "the rows are generated from the fixture directory, so an empty or unread directory would pass vacuously"
        Set<String> fixtureNames = requestFixtureFiles()*.name as Set
        Set<String> mapped = FIXTURE_COMMANDS.keySet()

        expect:
        assert !fixtureNames.isEmpty() : "no tests/fixtures/*.yaml with a requests: section was found (working dir?)"
        assert fixtureNames == mapped :
            "request fixtures without a mapping: ${(fixtureNames - mapped).sort()}; " +
            "mappings without a request fixture: ${(mapped - fixtureNames).sort()}"
        assert rows.size() == FIXTURE_COMMANDS.values().sum { ((it as Map).ops as Map).size() } :
            "the generated rows and the mapped operations differ in count"
    }
}
