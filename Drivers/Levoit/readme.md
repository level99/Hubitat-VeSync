## VeSync: Levoit Air Purifier, Humidifier, and Fan Drivers (Community Fork)

Hubitat drivers for Levoit air purifiers, humidifiers, and fans, controlled via the VeSync cloud API.

This is a **community fork** of [NiklasGustafsson/Hubitat](https://github.com/NiklasGustafsson/Hubitat). It preserves the original Core 200S/300S/400S/600S drivers and adds:

- **Levoit Vital 200S Air Purifier** (LAP-V201S) — full controls, AQ/PM2.5 sensors, timer
- **Levoit Vital 100S Air Purifier** (LAP-V102S) — same V2 platform as Vital 200S, no light-detection feature *(v2.1)*
- **Levoit Superior 6000S Humidifier** (LEH-S601S) — mist control, wick drying (start/stop, after power-off, on water shortage), auto-stop, water-pump cleaning, ambient temp sensor
- **Levoit Classic 300S Humidifier** (LUH-A601S) — mist 1-9, target humidity, 3-step night light *(v2.1)*
- **Levoit OasisMist 450S Smart Humidifier** (LUH-O451S, LUH-O601S) — mist 1-9 + warm mist 0-3, auto-stop *(v2.1)*. EU variant `LUH-O451S-WEU` adds RGB color nightlight via standard Hubitat ColorControl *(v2.2)*
- **Levoit LV600S Humidifier** (LUH-A602S, all 6 regional variants) — mist 1-9, warm mist 0-3, target humidity 30-80, auto-stop *(v2.2)*
- **Levoit Dual 200S Humidifier** (LUH-D301S, all 5 regional variants) — mist 1-2 (2-level hardware), target humidity 30-80, auto/manual modes only *(v2.2)*
- **Levoit Classic 200S Humidifier** (Classic200S) — VeSyncHumid200S class, mist 1-9, auto-stop, no nightlight *(v2.3 preview)*
- **Levoit LV600S Hub Connect Humidifier** (LUH-A603S-WUS) — VeSyncLV600S class, V2 payloads, warm mist 0-3 *(v2.3 preview)*
- **Levoit OasisMist 1000S Humidifier** (LUH-M101S, US + EU) — VeSyncHumid1000S class, EU adds nightlight *(v2.3 preview)*
- **Levoit Sprout Humidifier** (LEH-B381S) — VeSyncSproutHumid, drying mode, color-temp nightlight *(v2.3 preview)*
- **Levoit Sprout Air Purifier** (LAP-B851S, LAP-BAY-MAX01S) — VeSyncAirSprout, full AQ suite (PM2.5/PM1/PM10/VOC/CO2) *(v2.3 preview)*
- **Levoit EverestAir Air Purifier** (LAP-EL551S, all 4 regional variants) — VeSyncAirBaseV2, first TURBO mode + VENT_ANGLE feature *(v2.3 preview)*
- **Levoit Tower Fan** (LTF-F422S) — 12-speed fan, oscillation, mute, ambient temperature *(v2.1)*
- **Levoit Pedestal Fan** (LPF-R432S) — 12-speed fan, 2-axis oscillation with range control, ambient temperature *(v2.1)*
- **EU region support** — `VeSync API region` parent preference (US/EU) routes API calls to the appropriate VeSync cloud host *(v2.2 preview)*
- **Parent driver fix**: humidifier devices were silently failing every poll because the parent always sent `getPurifierStatus`. The parent now branches by device type.
- **Connection-pool retry logic** for transient HTTP failures.

Installing the integration driver and configuring it with your VeSync account credentials will automatically discover existing equipment, as long as it has been set up in the VeSync app.

Equipment found will be added as child devices under the VeSync Integration parent device, named to match the labels in the VeSync app. Pressing 'Resync Equipment' will discover newly added devices.

The Core 200S installs as two child devices (purifier + night light). All other models install as a single child device. Devices show up as fans, switches, dimmers, humidity sensors, or temperature sensors depending on capabilities. There's also an `info` attribute that's useful for dashboard tiles.

## Installation

### Via Hubitat Package Manager (recommended)

1. In Hubitat: Apps → Hubitat Package Manager → Install → From a URL
2. Manifest URL: `https://raw.githubusercontent.com/level99/Hubitat-VeSync/main/levoitManifest.json`
3. Install only the drivers for the device types you own (the integration driver is required).

### Manual install

Copy the relevant `.groovy` files from the `Drivers/Levoit/` directory into Hubitat's "Drivers Code" page. Use the **Raw** view of each file in GitHub.

| File | Purpose |
| --- | --- |
| `VeSyncIntegration.groovy` | **Required.** Parent driver — represents the VeSync account, polls all devices. |
| `LevoitCore200S.groovy` | Levoit Core 200S air purifier |
| `LevoitCore200S Light.groovy` | Night light child for Core 200S |
| `LevoitCore300S.groovy` | Levoit Core 300S air purifier |
| `LevoitCore400S.groovy` | Levoit Core 400S air purifier |
| `LevoitCore600S.groovy` | Levoit Core 600S air purifier |
| `LevoitVital100S.groovy` | Levoit Vital 100S air purifier *(v2.1 preview)* |
| `LevoitVital200S.groovy` | Levoit Vital 200S / 200S-P air purifier |
| `LevoitClassic300S.groovy` | Levoit Classic 300S humidifier *(v2.1 preview)* |
| `LevoitSuperior6000S.groovy` | Levoit Superior 6000S evaporative humidifier |
| `LevoitOasisMist450S.groovy` | Levoit OasisMist 450S Smart Humidifier (US) *(v2.1 preview)* |
| `LevoitLV600S.groovy` | Levoit LV600S Humidifier *(v2.2 preview)* |
| `LevoitDual200S.groovy` | Levoit Dual 200S Humidifier *(v2.2 preview)* |
| `LevoitClassic200S.groovy` | Levoit Classic 200S Humidifier *(v2.3 preview)* |
| `LevoitLV600SHubConnect.groovy` | Levoit LV600S Hub Connect Humidifier (LUH-A603S) *(v2.3 preview)* |
| `LevoitOasisMist1000S.groovy` | Levoit OasisMist 1000S Humidifier (LUH-M101S) *(v2.3 preview)* |
| `LevoitSproutHumidifier.groovy` | Levoit Sprout Humidifier (LEH-B381S-WUS, LEH-B381S-WEU) *(v2.3 preview)* |
| `LevoitSproutAir.groovy` | Levoit Sprout Air Purifier (LAP-B851S-*, LAP-BAY-MAX01S) *(v2.3 preview)* |
| `LevoitEverestAir.groovy` | Levoit EverestAir Air Purifier (LAP-EL551S-WUS/-WEU/-AEUR/-AUS) *(v2.3 preview)* |
| `LevoitTowerFan.groovy` | Levoit Tower Fan *(v2.1 preview)* |
| `LevoitPedestalFan.groovy` | Levoit Pedestal Fan *(v2.1)* |
| `LevoitGeneric.groovy` | **Fall-through diagnostic driver** — any unrecognized Levoit model code. Best-effort power control + `captureDiagnostics()` for filing new-device-support requests. |

### Setup

After installing the drivers:

1. Add a virtual device with type **VeSync Integration**.
2. Configure email + password for your VeSync account, plus a refresh (polling) interval.
3. Hit **Save Preferences**, then press **Resync Equipment**. Child devices come online within a few seconds.

The refresh interval (default 30 s) determines how often the drivers poll device status. For mostly-automated use, 60–120 s is plenty and reduces total API load.

### VeSync Integration parent preferences

| Preference | Default | Description |
| --- | --- | --- |
| Email Address | — | VeSync account email |
| Password | — | VeSync account password |
| Refresh Interval | 30 s | How often to poll device status |
| VeSync API region | US | `US` → `smartapi.vesync.com`; `EU` → `smartapi.vesync.eu`. EU is **preview** — no EU hardware live-verified. Changing region clears stored auth and forces re-login. |
| Enable descriptive logging | true | INFO-level user events (power, mode, etc.) |
| Enable debug logging | false | Internal trace + raw API response dump. Auto-disables after 30 min. |
| Verbose API response logging | false | Full request/response body on every call. Use only when triaging API drift. |

## For contributors

`VeSyncIntegrationVirtual.groovy` is a fixture-driven virtual test parent included in this package as an optional dev tool. It spawns child devices backed by canned pyvesync API responses, letting contributors verify child driver attribute parsing on a real Hubitat hub without owning the target hardware. See [`CONTRIBUTING.md`](../../CONTRIBUTING.md) for setup and usage. **Do not install this driver for normal use** — it does not connect to the VeSync cloud.

## Migration from legacy hand-installed drivers

If you previously hand-pasted "Levoit Vital200S/V201S Air Purifier (...)" or "Levoit 600S Humidifier" drivers into your hub, the new drivers in this fork have different metadata names. To migrate:

1. Install the fork drivers (HPM or manual).
2. For each existing device:
   - Open device page → **Type** dropdown → pick the new driver name (e.g. **Levoit Vital 200S Air Purifier** or **Levoit Superior 6000S Humidifier**).
   - **Save Device**. Hit **Refresh** to repopulate state.
3. Once all devices are on the new drivers, the old hand-installed drivers can be deleted from "Drivers Code".

Existing rules / dashboards continue to work — same commands, same attributes (plus several new ones).

## Events / attributes

The parent **VeSync Integration** has one event attribute: `heartbeat` (`syncing`, `synced`, `not synced`). Use `not synced` in a rule to detect prolonged loss of contact with VeSync servers.

### Common attributes (all child devices)

| Attribute | Values | Description |
| --- | --- | --- |
| online | true, false | Offline detection state managed by the parent. Set to `false` after 3 consecutive failed self-heal attempts; returns to `true` on the next successful poll. Use in Rule Machine to detect chronically-offline devices and trigger an alert. |
| diagnostics | markdown | One-click bug-report data. Click the **captureDiagnostics** command on the device page to populate. Contains driver version, device metadata, recent error history, and an attribute snapshot, plus a pre-filled GitHub issue link. From v2.7 onwards the parent-state section also surfaces `countryCode` (your VeSync account's region — US, DE, FR, etc.) and a truncated `terminalId` (first 8 chars + ellipsis of the per-install identifier — useful for confirming "is this report from the same install as the last one?"). Does not capture account credentials, token, email, or the full terminalId. |

### Core 200S

| event | Values | Description |
| --- | --- | --- |
| filter | 0-100 | Remaining filter life (%) |
| mode | manual, sleep | Current mode |
| childLock | on, off | Front-panel button-lock state. Called "Display Lock" in the VeSync mobile app for Core line. |
| display | on, off | Front-panel display state. |
| timerRemain | seconds | Auto-off timer remaining (0 if no timer set). |
| info | HTML | Dashboard-tile-friendly summary |
| switch | on, off | Power state |
| speed | off, low, medium, high | Fan speed |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |

Commands: `setDisplay`, `setSpeed`, `setMode`, `setChildLock`, `setTimer` (seconds), `cancelTimer`, `resetFilter`, `toggle`, `update` (refresh).

Note: in the VeSync mobile app, the child-lock feature is labeled "Display Lock" for Core line devices. We expose it here as `childLock` for Hubitat cross-driver consistency with the Vital line drivers.

**Timer units:** `setTimer` accepts seconds for Core line (matches the Levoit V1 API). The Vital line's `setTimer` accepts minutes — be aware if you have both device families.

### Core 300S

| event | Values | Description |
| --- | --- | --- |
| filter | 0-100 | Filter life (%) |
| mode | manual, sleep, auto | Current mode |
| auto_mode | default, quiet, efficient | Auto-mode preference |
| childLock | on, off | Front-panel button-lock state. Called "Display Lock" in the VeSync mobile app for Core line. |
| display | on, off | Front-panel display state. |
| timerRemain | seconds | Auto-off timer remaining (0 if no timer set). |
| pm25 | µg/m³ | Real-time PM2.5 reading. |
| airQualityIndex | 1-4 | Levoit's categorical air-quality (1=excellent, 4=very bad). Distinct from the driver-computed US AQI (`aqi` attribute). |
| airQuality | 0-500 | US-formula AQI (same value as `aqi`). This is an **additional convenience attribute** under the conventional name — it does NOT satisfy the Hubitat AirQuality capability requirement. The AirQuality capability requires the `airQualityIndex` attribute (the row above), which this driver populates with Levoit's native 1–4 categorical scale. Bind either attribute in automations; the capability requirement is met by `airQualityIndex`. |
| aqi | 0-500 | US-formula AQI |
| aqiDanger | string | Risk level for tile display |
| aqiColor | hex | Color for HTML |
| info | HTML | Tile summary |
| switch | on, off | Power |
| speed | off, sleep, low, medium, high | Fan speed |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |

Commands: `setDisplay`, `setSpeed`, `setMode`, `setAutoMode`, `setChildLock`, `setTimer` (seconds), `cancelTimer`, `resetFilter`, `toggle`, `update` (refresh).

Note: in the VeSync mobile app, the child-lock feature is labeled "Display Lock" for Core line devices. We expose it here as `childLock` for Hubitat cross-driver consistency with the Vital line drivers.

**Timer units:** `setTimer` accepts seconds for Core line (matches the Levoit V1 API). The Vital line's `setTimer` accepts minutes — be aware if you have both device families.

**`airQuality` attribute type differs by family:** on Core 300S/400S/600S, EverestAir, and Sprout Air the `airQuality` attribute is a **number** (US AQI, 0–500). On Vital 100S/200S and the Generic driver it is a **string** (a categorical label such as "good" or "poor"). A Rule Machine condition or dashboard binding that compares `airQuality` numerically (e.g., `airQuality > 100`) will work correctly on Core devices but will not behave as expected on Vital or Generic devices — and vice versa for string comparisons. Do not copy automations that reference `airQuality` across the Core ↔ Vital boundary without updating the comparison type.

### Core 400S

Same as Core 300S except `speed` adds `max`.

Note: in the VeSync mobile app, the child-lock feature is labeled "Display Lock" for Core line devices. We expose it here as `childLock` for Hubitat cross-driver consistency with the Vital line drivers.

**Timer units:** `setTimer` accepts seconds for Core line (matches the Levoit V1 API). The Vital line's `setTimer` accepts minutes — be aware if you have both device families.

**Model codes:** `Core400S`, `LAP-C401S-WJP`, `LAP-C401S-WUSR`, `LAP-C401S-WAAA`, `LAP-C401S-KUSR` (PlasmaPro 400S-P black variant, v2.3). All use the same VeSyncAirBypass API class.

### Core 600S

Same as Core 400S; `auto_mode` adds `eco`.

Note: in the VeSync mobile app, the child-lock feature is labeled "Display Lock" for Core line devices. We expose it here as `childLock` for Hubitat cross-driver consistency with the Vital line drivers.

**Timer units:** `setTimer` accepts seconds for Core line (matches the Levoit V1 API). The Vital line's `setTimer` accepts minutes — be aware if you have both device families.

### Vital 200S (LAP-V201S-*, LAP-V201-AUSR¹)

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| speed | off, sleep, low, medium, high, max | Fan speed (off when device is off) |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |
| mode | manual, auto, sleep, pet | Current mode |
| petMode | on, off | True if mode is "pet" |
| filter | 0-100 | Filter life (%) |
| pm25 | µg/m³ | Real-time PM2.5 reading |
| airQualityIndex | 1-4 | Levoit-internal AQ index |
| airQuality | good, moderate, poor, very poor, unknown | Categorical AQ label; index 0=unknown, 1=good, 2=moderate, 3=poor, 4=very poor |
| autoPreference | default, efficient, quiet | Auto-mode preference |
| roomSize | sq ft | User-configured room size for auto mode |
| lightDetection | on, off | Whether light-detection is enabled |
| lightDetected | yes, no | Whether ambient light is detected |
| childLock | on, off | Child-lock state |
| display | on, off | Front-panel display state |
| errorCode | int | Device error code (0 = healthy) |
| timerRemain | seconds | Auto-off timer remaining |
| info | HTML | Tile summary |

Commands: `setSpeed`, `setMode`, `setPetMode`, `setAutoPreference`, `setRoomSize`, `setLightDetection`, `setChildLock`, `setDisplay`, `setTimer` (minutes), `cancelTimer`, `resetFilter`, `toggle`, `update` (refresh).

### Vital 100S (LAP-V102S) *— v2.1 preview*

Same V2 platform as Vital 200S. Differs in one capability: **no light-detection** (the field is present in the API response but the V100S has no LIGHT_DETECT feature flag in pyvesync; reads are intentionally ignored).

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| speed | off, sleep, low, medium, high, max | Fan speed (off when device is off) |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |
| mode | manual, auto, sleep, pet | Current mode |
| petMode | on, off | True if mode is "pet" |
| filter | 0-100 | Filter life (%) |
| pm25 | µg/m³ | Real-time PM2.5 reading |
| airQualityIndex | 1-4 | Levoit-internal AQ index |
| airQuality | good, moderate, poor, very poor, unknown | Categorical AQ label; index 0=unknown, 1=good, 2=moderate, 3=poor, 4=very poor |
| autoPreference | default, efficient, quiet | Auto-mode preference |
| roomSize | sq ft | User-configured room size for auto mode |
| childLock | on, off | Child-lock state |
| display | on, off | Front-panel display state |
| errorCode | int | Device error code (0 = healthy) |
| timerRemain | seconds | Auto-off timer remaining |
| info | HTML | Tile summary |

Commands: `setSpeed`, `setMode`, `setPetMode`, `setAutoPreference`, `setRoomSize`, `setChildLock`, `setDisplay`, `setTimer` (minutes), `cancelTimer`, `resetFilter`, `toggle`, `update` (refresh).

### Superior 6000S Humidifier (LEH-S601S)

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | manual, auto, sleep, humidity | Current mode (auto is "autoPro" internally) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| temperature | °F or °C | Ambient temp from onboard sensor |
| mistLevel | 1-9 | Actual reported mist level |
| virtualLevel | 1-9 | Set/requested mist level |
| level | 0-100 | SwitchLevel mapping (mistLevel mapped to %) |
| water | ok, empty, removed | Water-tank state |
| displayOn | on, off | Front-panel display |
| childLock | on, off | Child-lock state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| dryingMode | active, paused, idle, off | Wick drying: `active` = drying now; `paused` = a cycle was stopped before it finished; `idle` = no cycle, Dry Mode: Power Off on; `off` = no cycle, Dry Mode: Power Off off |
| dryingTimeRemain | seconds | Time remaining in drying cycle (frozen while paused) |
| waterShortageDrying | on, off | Dry Mode: Water Shortage: dry the wick automatically when the water tank runs out (separate from Dry Mode: Power Off). Stays unset until the humidifier reports it or accepts Set Water Shortage Drying |
| pumpCleanStatus | cleaning, idle | Water pump self-clean cycle |
| pumpCleanRemain | seconds | Time remaining in clean cycle |
| wickFilterLife | 0-100 | Wick filter life (%) |
| timerRemain | seconds | Auto-off timer remaining |
| info | HTML | Tile summary |

Commands: `setMode` (auto/manual/sleep/humidity), `setMistLevel`, `setTargetHumidity`, `setDisplay`, `setChildLock`, `setAutoStop`, `setDryingMode`, `setWaterShortageDrying`, `startDrying`, `stopDrying`, `toggle`.

Wick drying:
- `startDrying` starts a drying cycle. Its optional Cycle is "2 hours" or "30 minutes"; left blank, it uses the unit's last cycle length (2 hours if none is known). The humidifier turns itself on to dry, whether it was off or on.
- `stopDrying` pauses a running cycle (`dryingMode` becomes `paused`) and leaves the humidifier **off**, even if it was humidifying before the cycle started; `switch` reads `off` right away. `stopDrying` checks the humidifier's current state before sending anything (if that check gets no answer, it goes by the last state it knows). When no cycle is running (paused or done, including one ended or paused in the VeSync app), it sends nothing and logs why: VeSync accepts the same stop with no cycle running and turns the humidifier off. Within 3 minutes of a `startDrying` the stop is sent anyway, because the humidifier can take a moment to report the new cycle.
- Turning the humidifier off, or changing its mode, during a cycle pauses the cycle (`dryingMode` becomes `paused`; after a mode change the humidifier stays on). Turning it on or changing the mist level during a cycle leaves the cycle running, unless the humidifier is in sleep mode: a mist level change first switches it to manual mode, which pauses the cycle.
- If VeSync refuses a new cycle, `startDrying` reports it as a failure carrying VeSync's own code and message, and changes nothing.
- The app has two automatic drying options, each with its own command:
  - `setDryingMode` (on/off) sets "Dry Mode: Power Off": dry the wick **after the humidifier is turned off**. Its state shows in `dryingMode` (`idle` when on, `off` when off, while no cycle runs).
  - `setWaterShortageDrying` (on/off) sets "Dry Mode: Water Shortage": dry the wick **when the water tank runs out**. Its state shows in `waterShortageDrying`.
  - Neither starts a cycle by itself; `startDrying` does that.
- While a cycle runs, VeSync reports the humidifier as powered on, so `switch` reads `on`. To tell drying from humidifying in a rule, check `dryingMode` is `active`. While drying, `mistLevel` reads 0 and the info tile shows the mist as off; `virtualLevel` and `level` keep the mist setpoint, as they do while the humidifier is off.

### Classic 300S Humidifier (LUH-A601S) *— v2.1 preview*

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, sleep, manual | Current mode (firmware that reports auto as `humidity` or `autoPro` shows `auto`) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| nightLight | off, dim, bright | Discrete 3-step night light (HA finding #9) |
| nightLightBrightness | 0, 50, 100 | Raw API value (0 = off, 50 = dim, 100 = bright) |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| humidityHigh | yes, no | Whether humidity exceeds the high-alarm threshold |
| info | HTML | Tile summary |

Commands: `setMode`, `setMistLevel` (1-9), `setHumidity` (30-80), `setNightLight` (off/dim/bright), `setDisplay`, `setAutoStop`, `toggle`.

### OasisMist 450S Smart Humidifier (LUH-O451S-*, LUH-O601S-*) *— v2.1/v2.2 preview*

Builds on the Classic 300S API platform. Adds warm-mist (3 levels). Differs from Classic 300S: **no night-light hardware** on US/KUS variants (no `setNightLight` command), and `setMode` excludes `humidity` as a user-settable mode (device firmware universally rejects that mode per pyvesync issue #295; v2.2 transparently handles firmware variants where `humidity` is the internal auto-mode payload). Target humidity range is 40-80 (firmware floor of 40, per pyvesync issue #296).

Covers 5 model codes: LUH-O451S-WUS, LUH-O451S-WUSR, LUH-O451S-WEU (EU 4.5L variant, added v2.2), LUH-O601S-WUS, LUH-O601S-KUS.

**LUH-O451S-WEU (EU variant) only:** RGB nightlight support added in v2.2. Hubitat `ColorControl` capability is declared for all variants (static metadata limitation); commands gate at runtime on the detected model code. Non-WEU users see the ColorControl commands on their device page; they no-op with an INFO log ("RGB nightlight not supported on this hardware variant"). Based on [pyvesync PR #502](https://github.com/webdjoe/pyvesync/pull/502) (merged upstream; the color math matches the merged version) — **ships as preview** pending EU community hardware validation.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, sleep, manual | Current mode (no `humidity` mode — see CROSS-CHECK in source) |
| humidity | % | Current ambient humidity |
| targetHumidity | 40-80 | Auto-mode target humidity (firmware-clamped) |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| warmMistLevel | 0-3 | Warm-mist level (0 = warm-mist off) |
| warmMistEnabled | on, off | Boolean derived from warmMistLevel (on if 1-3, off if 0) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| humidityHigh | yes, no | Whether humidity exceeds the high-alarm threshold |
| info | HTML | Tile summary |
| nightlightSwitch | on, off | RGB nightlight power state (**LUH-O451S-WEU only**) |
| nightlightBrightness | 40-100 | RGB nightlight brightness: the level the light is on at, or comes back at while it is off (use `nightlightSwitch` to check whether it is on) (**LUH-O451S-WEU only**; firmware floor at 40) |
| hue | 0-100 | ColorControl hue (0-100 Hubitat scale) (**LUH-O451S-WEU only**) |
| saturation | 0-100 | ColorControl saturation (**LUH-O451S-WEU only**) |
| colorMode | RGB | Color mode (**LUH-O451S-WEU only**) |

Commands: `setMode`, `setMistLevel` (1-9), `setHumidity` (40-80), `setWarmMistLevel` (0-3), `setDisplay`, `setAutoStop`, `toggle`.

RGB commands (**LUH-O451S-WEU only** — no-op with INFO log on other variants): `setNightlightSwitch` (on/off), `setColor` (Hubitat ColorControl map: hue 0-100, saturation 0-100, level 0-100), `setHue` (0-100), `setSaturation` (0-100).

Each RGB command keeps whatever it doesn't change: `setNightlightSwitch` keeps the color, brightness, light mode (`white`, `color`, `flow` or `marquee`) and animation speed; `setHue` keeps saturation and brightness (if the light is white, `setHue` uses full saturation so the hue shows); `setSaturation` keeps hue and brightness; `setColor` without a level keeps brightness. The kept values are the ones the humidifier last reported, so a color chosen in the VeSync app carries over. Picking a color (`setColor`, `setHue`, `setSaturation`) switches the light to `color` mode. With nothing known yet, or when `setColor` gets a level that isn't a number, brightness is 40. While the light is off, `nightlightBrightness` keeps showing the level it will come back at, even if VeSync reports 0. The stored color, brightness, mode and animation speed are kept when you click Save Preferences. For 3 minutes after an RGB command, the driver ignores the nightlight values the humidifier reports, because VeSync can report the old values for a while after a change.

### LV600S Humidifier (LUH-A602S-*) *— v2.2 preview*

Same VeSyncHumid200300S API class as Classic 300S + OasisMist 450S. Adds warm-mist (0-3 levels). Humidity range 30-80 (base class default; differs from OasisMist 450S 40-80). No night-light hardware. **Important:** auto mode may report as `humidity` mode in status on some EU firmware variants — see [pyvesync PR #505](https://github.com/webdjoe/pyvesync/pull/505) (closed without merging) and inline CROSS-CHECK in driver source. The driver shows it as `auto`. When `setMode("auto")` is refused for its mode value, the driver retries once with `humidity` and remembers which one the humidifier accepts; a command VeSync refuses for any other reason is reported as failed without that retry.

Covers all 6 model codes: LUH-A602S-WUSR, LUH-A602S-WUS, LUH-A602S-WEUR, LUH-A602S-WEU, LUH-A602S-WJP, LUH-A602S-WUSC.

**Naming trap:** LUH-A602S (this driver) uses class VeSyncHumid200300S. LUH-A603S (NOT covered here) uses a different class VeSyncLV600S with different API conventions. Both are marketed as "LV600S" by Levoit.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, sleep, manual | Current mode (EU firmware that reports auto as `humidity` shows `auto` — see PR #505, closed without merging) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| warmMistLevel | 0-3 | Warm-mist level (0 = warm-mist off) |
| warmMistEnabled | on, off | Boolean derived from warmMistLevel (on if 1-3, off if 0) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| info | HTML | Tile summary |

Commands: `setMode`, `setMistLevel` (1-9), `setHumidity` (30-80), `setWarmMistLevel` (0-3), `setDisplay`, `setAutoStop`, `toggle`. (No `setNightLight` — hardware absent.)

### Dual 200S Humidifier (LUH-D301S-*) *— v2.2 preview*

Same VeSyncHumid200300S API class as Classic 300S + LV600S. **Key differences from Classic 300S:** mist range is 1-2 only (not 1-9); supported modes are auto and manual only (no sleep per pyvesync device_map.py LUH-D301S entry); no warm mist; no nightlight command (nightlight feature flag absent — `nightLightBrightness` is a read-only passive attribute). EU SKUs (LUH-D301S-WEU, LUH-D301S-KEUR) apply the same multi-firmware auto-mode try-fallback as LV600S (the risk pyvesync PR #505 described; that PR was closed without merging).

Covers all 5 model codes: `Dual200S` (literal device type reported by some firmware), `LUH-D301S-WUSR`, `LUH-D301S-WJP`, `LUH-D301S-WEU`, `LUH-D301S-KEUR`.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, manual | Current mode (auto/manual only; sleep not supported per device_map.py) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-2 | Reported mist level (0 = inactive; max 2 per hardware spec) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| nightLightBrightness | 0, 50, 100 | Night-light brightness from API (read-only; no setter command) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/manual), `setMistLevel` (1-2), `setHumidity` (30-80), `setDisplay`, `setAutoStop`, `toggle`. (No `setNightLight` — feature flag absent; no `setWarmMistLevel` — hardware absent.)

### Classic 200S Humidifier (`Classic200S`) *— v2.3 preview*

pyvesync class: `VeSyncHumid200S` (subclass of `VeSyncHumid200300S`). The **one** meaningful difference from Classic 300S / LV600S (A602S) is the display command: Classic 200S uses `setIndicatorLightSwitch {enabled: bool, id: 0}` rather than `setDisplay {state: bool}`. All other modes, mist levels, target-humidity, and auto-stop behavior are inherited from the VeSyncHumid200300S base class and match Classic 300S conventions.

**CROSS-CHECK — Classic 200S vs Classic 300S naming trap:**
- `Classic200S` (this driver) → `VeSyncHumid200S`; device code literal `Classic200S`; display = `setIndicatorLightSwitch`; modes auto/manual only; no night-light command.
- `Classic300S` (separate `LevoitClassic300S.groovy`) → `VeSyncHumid200300S` base class; device codes `LUH-A601S-*`; display = `setDisplay`; modes auto/sleep/manual; 3-step night-light.
Do NOT add LUH-A601S codes to this driver and do NOT add `Classic200S` to the Classic 300S driver.

Modes: auto and manual only (no sleep per `device_map.py`). Mist levels 1-9.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, manual | Current mode (auto/manual only; sleep not supported per device_map.py) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| nightLightBrightness | 0, 50, 100 | Night-light brightness from API (read-only passive; no setter) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/manual), `setMistLevel` (1-9), `setHumidity` (30-80), `setDisplay`, `setAutoStop`, `toggle`. (No `setNightLight` — feature flag absent per `device_map.py`; no `setWarmMistLevel` — hardware absent.)

### LV600S Hub Connect Humidifier (LUH-A603S-WUS) *— v2.3 preview*

pyvesync class: `VeSyncLV600S` — **distinct from `VeSyncHumid200300S`** used by the existing `LevoitLV600S.groovy` (A602S). Despite both being marketed as "LV600S", A603S and A602S use entirely different API conventions.

**CROSS-CHECK — A603S vs A602S naming trap:**
- `LUH-A603S-WUS` (this driver) → `VeSyncLV600S`; V2-style payload conventions (camelCase, `powerSwitch`/`switchIdx`, `workMode`, `levelIdx`/`virtualLevel`/`levelType`); auto mode wire value = `"humidity"`; no `setAutoStop` (device_map.py features=[WARM_MIST]); `setWarmMistLevel` uses API method `setLevel`.
- `LUH-A602S-*` (separate `LevoitLV600S.groovy`) → `VeSyncHumid200300S`; V1-style payload conventions (snake_case, `enabled`/`id`, `mode`, `id`/`level`/`type`); auto mode wire value = `"auto"`; has `setAutoStop`.
Do NOT add `LUH-A603S` to `LevoitLV600S.groovy` and do NOT add `LUH-A602S` codes to this driver.

Auto mode sends `workMode: "humidity"` on the wire (normalized to `"auto"` in the driver's state and events). Warm mist 0-3. No auto-stop command (feature flag absent; `autoStopSwitch`/`autoStopState` from status are exposed as passive read-only attributes).

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, sleep, manual | Current mode (`"humidity"` on wire normalized to `"auto"` in state/events) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| warmMistLevel | 0-3 | Warm-mist level (0 = warm-mist off) |
| warmMistEnabled | on, off | Boolean derived from warmMistLevel (on if 1-3, off if 0) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop config (passive read from `autoStopSwitch` — no setter) |
| autoStopReached | yes, no | Whether auto-stop is currently active (passive read from `autoStopState`) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/sleep/manual), `setMistLevel` (1-9), `setWarmMistLevel` (0-3), `setHumidity` (30-80), `setDisplay`, `toggle`. (No `setAutoStop` — WARM_MIST is the only feature flag per `device_map.py`.)

### OasisMist 1000S Humidifier (LUH-M101S-WUS, LUH-M101S-WUSR, LUH-M101S-WEUR) *— v2.3 preview*

pyvesync class: `VeSyncHumid1000S` (inherits `VeSyncHumid200300S`; overrides key write methods). All three model codes route to this single driver. EU variant (`LUH-M101S-WEUR`) adds nightlight hardware.

**CROSS-CHECK — OasisMist 1000S vs sibling classes:**
- vs `VeSyncHumid200300S` (Classic 300S, OasisMist 450S, LV600S A602S, Dual 200S): switch uses `powerSwitch/switchIdx` (not `enabled/id`); mode uses `workMode` field (not `mode`); mist level uses the same API method `setVirtualLevel` but with a `levelIdx/virtualLevel/levelType` payload (not `id/level/type`); target humidity is camelCase top-level `targetHumidity` (not nested `configuration.auto_target_humidity`); display uses `screenSwitch` integer (not `state: bool`); auto-stop uses `setAutoStopSwitch` method (not `setAutomaticStop`).
- vs `VeSyncLV600S` (LV600S Hub Connect LUH-A603S): both use V2-style payloads; 1000S auto mode wire value is `'auto'` (A603S uses `'humidity'`); 1000S has nightlight (WEUR only); A603S has warm mist; 1000S has auto-stop, A603S does not.
- vs `VeSyncHumid200S` (Classic 200S): same V2-payload divergences from 200300S base, but Classic 200S display is `setIndicatorLightSwitch`; 1000S display is `setDisplay {screenSwitch}`.

Nightlight gating: US/WUSR variants have `AUTO_STOP` feature only — no nightlight hardware. WEUR variant adds `NIGHTLIGHT + NIGHTLIGHT_BRIGHTNESS`. The `setNightlight` command is declared for all variants (Hubitat static-metadata limitation); it no-ops with an INFO log on US/WUSR.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| mode | auto, sleep, manual | Current mode |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 0-9 | Reported mist level (0 = inactive) |
| waterLacks | yes, no | Water-tank low/empty or tank removed |
| displayOn | on, off | Front-panel display state |
| autoStopEnabled | on, off | Auto-stop-when-target-reached config |
| autoStopReached | yes, no | Whether auto-stop is currently active |
| nightlightOn | on, off | Nightlight power state (**WEUR only**; passive read on US/WUSR) |
| nightlightBrightness | 0-100 | Nightlight brightness (**WEUR only**; passive read on US/WUSR) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/sleep/manual), `setMistLevel` (1-9), `setHumidity` (30-80), `setDisplay`, `setAutoStop`, `setNightlight` (on/off + brightness 0-100; **WEUR only** — no-ops with INFO log on US/WUSR), `toggle`. (No `setWarmMistLevel` — 1000S has no warm mist hardware.)

### Sprout Humidifier (LEH-B381S-WUS, LEH-B381S-WEU) *— v2.3 preview*

pyvesync class: `VeSyncSproutHumid` (inherits `BypassV2Mixin` + `VeSyncHumidifier` directly — **not** a subclass of `VeSyncHumid200300S`). V2-style payload conventions (camelCase field names, `powerSwitch`/`switchIdx`). Both WUS and WEU model codes are supported by this single driver with the same feature set, including the nightlight with full color-temperature control (pyvesync `device_map.py` lists both codes under one entry with no per-variant feature gating).

**CROSS-CHECK — Sprout Humidifier vs siblings:**
- Auto mode wire value is `"autoPro"` (NOT `"auto"` — different from Classic/LV600S A602S/Dual 200S). Driver normalizes `"autoPro"` → `"auto"` in state and events.
- Mist API method is `setVirtualLevel` (same as OasisMist 1000S). Payload: `{levelIdx:0, virtualLevel:1-2, levelType:"mist"}`.
- Mist range: **1-2 only** (2-level hardware per pyvesync `device_map.py`).
- Nightlight API: `setLightStatus {brightness, colorTemperature, nightLightSwitch}` — colorTemperature in Kelvin (2000-3500). This is distinct from OasisMist 1000S nightlight which omits colorTemperature.
- No warm mist hardware.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power state |
| mode | auto, sleep, manual | Current mode (`"autoPro"` on wire normalized to `"auto"` in state/events) |
| humidity | % | Current ambient humidity |
| targetHumidity | 30-80 | Auto-mode target humidity |
| mistLevel | 1-2 | Active mist level (0 when device is off) |
| waterLacks | yes, no | Water-tank low/empty indicator |
| displayOn | on, off | Front-panel display state |
| childLock | on, off | Child-lock state |
| autoStopEnabled | on, off | Auto-stop config (set with `setAutoStop`) |
| autoStopReached | yes, no | Whether auto-stop is currently active (passive read) |
| dryingEnabled | on, off | Whether auto-drying mode is enabled |
| filterLife | 0-100 | Primary filter life (%) |
| hepaFilterLife | 0-100 | HEPA filter life (%), if separately tracked by firmware |
| nightlightOn | on, off | Nightlight power state |
| nightlightBrightness | 0-100 | Nightlight brightness: the level the light is on at, or comes back at while it is off (use `nightlightOn` to check whether it is on) |
| nightlightColorTemp | 2000-3500 | Nightlight color temperature in Kelvin |
| temperature | °F | Ambient temperature from onboard sensor (raw value / 10) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/sleep/manual), `setMistLevel` (1-2), `setHumidity` (30-80), `setDisplay`, `setChildLock`, `setAutoStop`, `setDryingMode` (on/off), `setNightlight` (on/off + optional brightness 0-100 + optional colorTemp 2000-3500), `toggle`.

Nightlight brightness is remembered across off and on, and across Save Preferences: `setNightlight("off")` turns the light off without resetting its brightness, and a later `setNightlight("on")` with no brightness comes back at the last level (100 if none is known yet). A blank brightness (an empty Rule Machine field) counts as no brightness. `nightlightBrightness` keeps that level while the light is off, so use `nightlightOn` to check whether it is on.

`setDryingMode` is labeled "Dry Mode: Power Off", the app's name for it: after the humidifier is turned off, the fan runs without mist to dry it (the same setting as on the Superior 6000S).

### Sprout Air Purifier (LAP-B851S-*, LAP-BAY-MAX01S) *— v2.3 preview*

pyvesync class: `VeSyncAirSprout` (inherits `VeSyncAirBaseV2` → `VeSyncAirBypass`). V2-style payload conventions. Supports all 6 model codes: `LAP-B851S-WEU`, `LAP-B851S-WNA`, `LAP-B851S-AEUR`, `LAP-B851S-AUS`, `LAP-B851S-WUS`, `LAP-BAY-MAX01S`.

**CROSS-CHECK — Sprout Air vs Vital line:**
- Manual mode is established via `setLevel` (fan speed) — **NOT** `setPurifierMode {workMode:"manual"}`. pyvesync `VeSyncAirBaseV2.set_mode()` delegates `manual` to `set_fan_speed(1)`. Calling `setPurifierMode` with `workMode:"manual"` returns inner code -1.
- Fan speed range: **1-3** (Sprout hardware). Different from Vital 200S (1-4) and Core 600S (1-5).
- Nightlight uses `setNightLight {night_light: "on"|"off"|"dim"|"auto"}` string enum via inherited `VeSyncAirBypass.set_nightlight_mode()`. This is **completely different** from humidifier nightlight (`setLightStatus`).
- Modes: `auto`, `manual`, `sleep` only — pyvesync `VeSyncAirSprout` lists `SLEEP/MANUAL/AUTO` (no `turbo`; turbo is an EverestAir-only mode).
- Full AQ sensor suite: AQLevel (1-4), PM2.5, PM1.0, PM10, VOC, CO2 (where available in response).

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power state |
| mode | auto, manual, sleep | Current mode |
| fanSpeed | 0-3 | Active fan speed (0 when device is off; 255 sentinel mapped to 0) |
| speed | off, low, medium, high, sleep, auto | Standard FanControl attribute — named mirror of `fanSpeed`/mode ("off" when device off; low/medium/high for fan levels 1/2/3; "sleep"/"auto" reflect mode) |
| supportedFanSpeeds | JSON list | Standard FanControl attribute — the fan-speed picker options (published once at init) |
| level | 0-100 | Standard SwitchLevel attribute — 0-100 band mirroring the active fan level (0 when off; 33/66/100 for fan levels 1/2/3) |
| airQualityIndex | 1-4 | Levoit categorical AQ index (1=excellent, 4=very bad) |
| airQuality | 0-500 | Standard AirQuality-capability attribute: a US-AQI computed from PM2.5 (same formula as the Core 300S/400S/600S purifiers). Numeric — bind it for the AirQuality dashboard tile / numeric Rule Machine air-quality conditions. |
| pm25 | µg/m³ | Real-time PM2.5 reading |
| pm1 | µg/m³ | Real-time PM1.0 reading (if present in response) |
| pm10 | µg/m³ | Real-time PM10 reading (if present in response) |
| aqi | 0-500 | US-formula AQI computed from PM2.5 |
| voc | number | VOC level (if present in response) |
| co2 | ppm | CO2 level (if present in response) |
| displayOn | on, off | Front-panel display state |
| childLock | on, off | Child-lock state |
| nightlightOn | on, off | Nightlight power state (on if mode is `on` or `dim`) |
| nightlightBrightness | 0-100 | Nightlight brightness (100 for `on`, 50 for `dim`, 0 for `off`) |
| humidity | % | Ambient humidity from onboard sensor (if present in response) |
| temperature | °F | Ambient temperature from onboard sensor (if present in response) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/sleep — manual mode use `setFanSpeed`/`setSpeed` instead), `setFanSpeed` (1-3; also establishes manual mode), `setSpeed` (FanControl enum: off/low/medium/high/sleep/auto/on — low/medium/high map to fan levels 1/2/3; sleep/auto delegate to `setMode`), `cycleSpeed` (FanControl; advances 1→2→3→1, auto-on from off), `setLevel` (SwitchLevel 0-100 → fan level 1/2/3; 0 turns off; auto-on from off), `setDisplay`, `setChildLock`, `setNightlightMode` (on/off/dim), `toggle`.

> Note: `on` is accepted as a `setSpeed` command value (and appears in `supportedFanSpeeds`); the `speed` attribute itself normally reads only `off`/`low`/`medium`/`high`/`sleep`/`auto`, though `on` can appear briefly as a placeholder if `setSpeed('on')` is called before any speed is known, reconciling to the real speed on the next poll.

### EverestAir Air Purifier (LAP-EL551S-WUS/-WEU/-AEUR/-AUS) *— v2.3 preview*

pyvesync class: `VeSyncAirBaseV2` — same base class as Vital 200S and Sprout Air. No separate VeSyncAirEverest class exists in pyvesync; all four regional model codes map directly to `VeSyncAirBaseV2`. Single driver for all variants. "EverestAir-P" is a marketing name, not a distinct API class.

**CROSS-CHECK — EverestAir vs sibling VeSyncAirBaseV2 purifiers:**
- vs Vital 200S: EverestAir adds TURBO mode and VENT_ANGLE; Vital 200S has PET mode and LIGHT_DETECT instead. Fan range 1–3 vs 1–4.
- vs Vital 100S: same as Vital 200S comparison; EverestAir additionally has LIGHT_DETECT (Vital 100S intentionally omits it despite API field being present).
- vs Sprout Air: EverestAir has TURBO + VENT_ANGLE + LIGHT_DETECT; Sprout Air has NIGHTLIGHT. Both have AIR_QUALITY and fan levels 1–3.
- vs Core line (VeSyncAirBypass): EverestAir uses V2-style payloads (`powerSwitch`/`switchIdx`, `workMode`, `manualSpeedLevel`/`levelIdx`/`levelType`). Core line uses V1 conventions (`switch`/`id`, `mode`, `level`/`id`/`type`).

**TURBO mode** (first in this codebase): `workMode:"turbo"` via `setPurifierMode` — the same pathway as auto/sleep. No separate `setTurbo` command exists in pyvesync or this driver. Convention: turbo-as-mode is handled by `setMode("turbo")`.

**VENT_ANGLE** (first in this codebase): `fanRotateAngle` is a **passive read-only** status field. pyvesync `VeSyncAirBaseV2._set_state()` reads it but no setter method exists anywhere in the class hierarchy. The driver exposes it as a `ventAngle` NUMBER attribute for dashboard observation. Exact unit (degrees or discrete position enum) TBD pending community hardware reports. If a write payload is discovered, a `setVentAngle` command can be added in a patch release.

**LIGHT_DETECT**: `setLightDetection {lightDetectionSwitch: int}` — same API as Vital 200S. Two attributes: `lightDetection` (feature enabled/disabled) and `lightDetected` (whether ambient light is currently sensed).

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power state |
| mode | auto, sleep, manual, turbo | Current mode (`"turbo"` is first new mode value in this codebase) |
| fanSpeed | 0-3 | Active fan speed (0 when device is off; 255 sentinel mapped to 0) |
| speed | off, low, medium, high, sleep, auto | Standard FanControl attribute — named mirror of `fanSpeed`/mode ("off" when device off; low/medium/high for fan levels 1/2/3; "sleep"/"auto" reflect mode; turbo reports as "high") |
| supportedFanSpeeds | JSON list | Standard FanControl attribute — the fan-speed picker options (published once at init) |
| level | 0-100 | Standard SwitchLevel attribute — 0-100 band mirroring the active fan level (0 when off; 33/66/100 for fan levels 1/2/3) |
| airQualityIndex | 1-4 | Levoit categorical AQ index (1=excellent, 4=very bad) |
| airQuality | 0-500 | Standard AirQuality-capability attribute: a US-AQI computed from PM2.5 (same formula as the Core 300S/400S/600S purifiers). Numeric — bind it for the AirQuality dashboard tile / numeric Rule Machine air-quality conditions. |
| pm25 | µg/m³ | Real-time PM2.5 reading |
| pm1 | µg/m³ | Real-time PM1.0 reading (if present in response) |
| pm10 | µg/m³ | Real-time PM10 reading (if present in response) |
| aqPercent | 0-100 | Levoit's own AQ percent index (AQPercent field) |
| filterLife | 0-100 | Filter life (%) |
| timerRemain | seconds | Auto-off timer remaining (0 if no timer) |
| displayOn | on, off | Front-panel display state |
| childLock | on, off | Child-lock state |
| lightDetection | on, off | Whether light-detection feature is enabled (user setting) |
| lightDetected | yes, no | Whether ambient light is currently detected (passive read) |
| ventAngle | number | Vent/fan rotation angle from `fanRotateAngle` response field (**passive read only** — no write path in pyvesync; exact unit TBD) |
| info | HTML | Tile summary |

Commands: `setMode` (auto/sleep/manual/turbo), `setFanSpeed` (1-3; also establishes manual mode), `setSpeed` (FanControl enum: off/low/medium/high/sleep/auto/on — low/medium/high map to fan levels 1/2/3; sleep/auto delegate to `setMode`; turbo is not a speed value, use `setMode("turbo")`), `cycleSpeed` (FanControl; advances 1→2→3→1, auto-on from off), `setLevel` (SwitchLevel 0-100 → fan level 1/2/3; 0 turns off; auto-on from off), `setDisplay`, `setChildLock`, `setLightDetection` (on/off), `setTimer` (seconds + on/off action; 0 cancels), `cancelTimer`, `resetFilter`, `toggle`. (No `setVentAngle` — no write path in pyvesync. No `setNightlightMode` — NIGHTLIGHT feature flag absent.)

> Note: `on` is accepted as a `setSpeed` command value (and appears in `supportedFanSpeeds`); the `speed` attribute itself normally reads only `off`/`low`/`medium`/`high`/`sleep`/`auto` (turbo reports as `high`), though `on` can appear briefly as a placeholder if `setSpeed('on')` is called before any speed is known, reconciling to the real speed on the next poll.

### Tower Fan (LTF-F422S) *— v2.1 preview*

First fan device supported by this fork. Mode `sleep` maps to API literal `advancedSleep` internally; users see/use `sleep`. Temperature is divided by 10 from the raw response (e.g. `717` → `71.7°F`, matching the HA fixture's empirical reading).

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| speed | 1-12 | Fan speed (off when device is off) |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |
| level | 0-100 | SwitchLevel mapping (1-12 mapped to %) |
| mode | normal, turbo, auto, sleep | Current mode |
| oscillation | on, off | Single-axis oscillation state |
| mute | on, off | Mute state |
| displayOn | on, off | Front-panel display state |
| temperature | °F | Ambient temperature (raw / 10) |
| timerRemain | seconds | Active timer remaining |
| errorCode | int | Device error code (0 = healthy) |
| displayingType | 0, 1 | Read-only diagnostic — pyvesync notes "unknown functionality"; exposed for observation |
| sleepPreferenceType | string | Read-only nested response field (e.g. `default`, `advanced`) |
| info | HTML | Tile summary |

Commands: `setMode`, `setSpeed` (1-12), `setOscillation`, `setMute`, `setDisplay`, `setTimer` (seconds + on/off action), `cancelTimer`, `toggle`.

**Known issue:** `setTimer` and `cancelTimer` do not work on the LTF-F422S: VeSync rejects them, so no timer is set or cleared. Use a timer in the VeSync app, or a Rule Machine delay, until a fix ships.

### Pedestal Fan (LPF-R432S)

2-axis oscillation (horizontal + vertical, controlled separately). Mode `sleep` maps to `advancedSleep` like Tower Fan; mode `eco` is the Pedestal Fan's auto-equivalent (Tower Fan has `auto`; do not confuse). `childLock` became writable in v2.4 (live-hardware verified). Timer write commands are omitted (no community-confirmed write payload); the `timerRemain` attribute is now populated from status polls.

Covers LPF-R432S-AEU, LPF-R432S-AUS, and LPF-R432S-AUK (UK market variant, v2.3). (pyvesync's fixture filename is a typo — `LPF-R423S.yaml` — but real device codes are `LPF-R432S`.)

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power |
| speed | 1-12 | Fan speed (off when device is off) |
| supportedFanSpeeds | JSON list | FanControl capability: JSON list of the speeds this model supports, published once on `initialize()` so the dashboard fan-speed picker populates. |
| level | 0-100 | SwitchLevel mapping (1-12 mapped to %) |
| mode | normal, turbo, eco, sleep | Current mode |
| horizontalOscillation | on, off | Horizontal oscillation toggle |
| verticalOscillation | on, off | Vertical oscillation toggle |
| oscillationLeft | 0-90 | Horizontal left bound |
| oscillationRight | 0-90 | Horizontal right bound |
| oscillationTop | 0-120 | Vertical top bound |
| oscillationBottom | 0-120 | Vertical bottom bound |
| oscillationYaw | number | Current head yaw position (read-only) |
| oscillationPitch | number | Current head pitch position (read-only) |
| mute | on, off | Mute state |
| displayOn | on, off | Front-panel display state |
| temperature | °F | Ambient temperature (raw / 10) |
| childLock | on, off | Child-lock state *(writable since v2.4)* |
| errorCode | int | Device error code (0 = healthy) |
| sleepPreferenceType | string | Read-only nested response field |
| oscillationCalibrationState | idle, calibrating | Oscillation auto-calibration state *(v2.4)* |
| oscillationCalibrationProgress | 0-100 | Calibration progress percentage *(v2.4)* |
| highTemperature | °F | User-set high-temperature alert threshold *(v2.4)* |
| highTemperatureReminder | on, off | High-temperature reminder enabled *(v2.4)* |
| smartCleaningReminder | on, off | Smart-cleaning reminder enabled *(v2.4)* |
| timerRemain | seconds | Auto-off timer remaining (0 if no timer) |
| info | HTML | Tile summary |

Commands: `setMode`, `setSpeed` (1-12), `setHorizontalOscillation`, `setVerticalOscillation`, `setHorizontalRange` (left + right), `setVerticalRange` (top + bottom), `setMute`, `setDisplay`, `setChildLock` *(v2.4)*, `setSmartCleaningReminder` *(v2.4)*, `toggle`. (No timer commands — no community-confirmed payload.)

Setting a range also turns that oscillation on: `setVerticalRange` starts the up/down sweep and `setHorizontalRange` the side-to-side sweep, even if it was off. A range change sent a few seconds after the fan is switched on can time out (VeSync reports the fan as unreachable); in a rule, wait about 20 seconds after turning the fan on.

### Generic Device (any unrecognized model)

When a Levoit device is discovered whose model code is not recognized (not in the Core/Vital/Superior families), it is automatically assigned the **Levoit Generic Device** driver instead of being silently skipped.

| event | Values | Description |
| --- | --- | --- |
| switch | on, off | Power state (best-effort) |
| compat | string | Detected API shape ("v2-api purifier (N fields)", "v2-api humidifier (N fields)", "unknown shape") |
| diagnostics | markdown | Copy-paste block for new-device-support issue filing |
| humidity | % | Current humidity, if humidifier-shape response |
| airQualityIndex | number | Levoit AQ index (1-4) or PM2.5 ug/m3 proxy, if purifier-shape response. Required by Hubitat AirQuality capability. |
| airQuality | good, moderate, poor, very poor, unknown | Categorical label derived from AQLevel, if present. Not emitted for PM25-only devices. |
| level | 0-100 | Speed/mist level mapped to %, if present in response |
| mode | string | Current mode if present in response |
| filter | 0-100 | Filter/wick life %, if present in response |
| info | HTML | Tile summary |

Commands: `captureDiagnostics`, `toggle`, `on`, `off`.

**Humidifier auto-poll limitation:** The parent driver's polling logic branches on the child driver's type name — it sends `getPurifierStatus` for purifier children and `getHumidifierStatus` for humidifier children. The Generic driver's type name (`Levoit Generic Device`) does not contain "Humidifier", so the parent always polls it with `getPurifierStatus`. Devices that respond to `getHumidifierStatus` (not `getPurifierStatus`) will therefore show `compat="unknown shape"` on every background poll cycle.

This does not affect manual operation:

- The `captureDiagnostics()` command probes **both** `getPurifierStatus` and `getHumidifierStatus` and gives an accurate compat reading regardless of the poll path.
- The `refresh` button (and the `update()` self-fetch) also tries both methods, so it will find the right shape.

The background-poll limitation is intentional for this v2.0 release — the Generic driver is a diagnostic aid, not a production control driver. For reliable ongoing control of a humidifier-shape device, [file a new-device-support issue](https://github.com/level99/Hubitat-VeSync/issues/new?template=new_device_support.yml) with your `captureDiagnostics` output so a proper humidifier-aware driver can be authored. Once that driver ships, you can re-assign the device to it without losing your automations.

## Filing a new-device-support request

If your device was discovered but placed in the Generic driver, it can often be fully supported with a single community contribution. Here's how to file a useful request:

1. On the **Generic Device** child device page, click **captureDiagnostics**.
2. Wait a few seconds, then find the `diagnostics` attribute (it updates after the fetch completes).
3. Copy the entire `diagnostics` attribute value.
4. Open a [new-device-support issue](https://github.com/level99/Hubitat-VeSync/issues/new?template=new_device_support.yml) and paste the diagnostics block into the provided field.

The diagnostics block includes:
- Your device's VeSync model code
- The results of both `getPurifierStatus` and `getHumidifierStatus` probe calls (inner codes + field lists)
- The detected API shape

This gives a driver developer everything they need to add full support without needing physical access to your device.

Note: the diagnostics block does NOT include your account credentials, token, or email — those are never recorded.

## Reporting issues

If something doesn't work right, capture a debug log and post it ([Hubitat community thread](https://community.hubitat.com/t/release-levoit-air-purifiers-humidifiers-and-fans/163499) or [GitHub issue](https://github.com/level99/Hubitat-VeSync/issues)):

1. On the **VeSync Integration** parent device, set **Enable debug logging** to **true** and **Save Preferences**.
2. Trigger or wait for the issue (e.g. press the misbehaving button, or wait one poll cycle for status issues).
3. In Hubitat → **Logs**, copy any lines mentioning the affected device.

Account email, accountID, and auth token are auto-redacted in every log line — you can post directly without scrubbing. Debug logging auto-disables 30 minutes after enabling.

If a maintainer asks for deeper API output, they'll point you to the **Verbose API response logging** preference on the parent device — same procedure, that toggle additionally captures the full API response body.

¹ `LAP-V201-AUSR` (no `S` after `V201`) is an intentional typo SKU — this is the literal model code the VeSync cloud API emits for AU-market V201S hardware per pyvesync `device_map.py`. The driver routes it to the Vital 200S child device. Do not assume it is a different model.

## Acknowledgements

The Groovy code is loosely based on the Python library at: https://github.com/webdjoe/pyvesync

The original Core 200S/300S/400S/600S drivers and the VeSyncIntegration framework are by **Niklas Gustafsson**.

Thank you to **elfege** for adding `setLevel()` and figuring out the 'max' speed was missing on Core 600S.

The Vital 200S, Superior 6000S, parent driver fixes, and v2.0 fork release are by **Dan Cox**, with payload research from pyvesync's test fixtures (`LAP-V201S.yaml`, `LEH-S601S.yaml`).

The v2.1 preview drivers (Vital 100S, Classic 300S, OasisMist 450S, Tower Fan) are also by **Dan Cox**, and shipped as **preview drivers**: the maintainer did not own this hardware at v2.1 ship time. (Pedestal Fan also shipped as v2.1 preview but moved out of preview in v2.4 after live hardware verification — see CHANGELOG.) Each driver was built from canonical pyvesync fixtures plus cross-checks against Home Assistant's `vesync` integration and the SmartThings/Homebridge community drivers. Inline `CROSS-CHECK` comment blocks document every contentious decision (decision/rationale/source/refutation criteria) so users reporting hardware behavior contradicting our blind decisions have a clear reference. If your device behaves differently than this driver expects, please [open an issue](https://github.com/level99/Hubitat-VeSync/issues) with a `captureDiagnostics` paste and a debug log — we'll iterate.

If you're a Vital 200S or Superior 6000S user who tried this integration before and hit "device discovered but data retrieval fails" — that's the bug fixed in v2.0.
