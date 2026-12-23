# Roadmap

What's planned for upcoming releases of the **Hubitat-VeSync** community fork. This is a living document; items may shift between releases as community demand surfaces, hardware becomes available for testing, or implementation effort gets re-estimated.

For what's already shipped, see [`CHANGELOG.md`](CHANGELOG.md). For day-to-day in-flight work, see the maintainer's local `TODO.md` (gitignored — not present in clones).

---

## v2.12 — next release candidates

Items for the next release because they're internally actionable (no external blockers).

### Fixes

- **The switch can flip back for one poll after an on/off command, on every device family.** A status poll fetched while a power command is still in flight can be applied after it, so the switch tile briefly shows the old state, and a quick second toggle can go the wrong way (seen live on a Tower Fan whose power-off took several seconds). Planned fix, in one shared place: ignore a poll's on/off value for a few seconds after a successful power command, and make every driver's toggle use the last commanded state.
- **Retry a command when VeSync can't reach the device.** A command sent while a device is briefly unreachable (VeSync's device-timeout codes, e.g. a Pedestal Fan range change a few seconds after power-on) fails outright today. Planned: retry only those timeouts, a few times over about a minute with growing gaps, scheduled rather than waited on; a newer command for the same setting cancels a pending retry, and old retries are dropped. Real refusals (bad request, device off, refused in sleep mode) are never retried. Shares the write path with the switch fix above and the failure-reason item below, so build them together; then drop the readme's "wait about 20 seconds" advice for Pedestal Fan ranges.
- **Tower and Pedestal Fan `mode` keeps showing `turbo` after a speed change until the next poll.** A speed change takes the fan out of turbo (confirmed live), so the driver can show `normal` right away.

### Device support

- **New-device requests with a diagnostic capture:** Eleva 320 Air Purifier (`LAP-C311S-WUSR`, issue #19) and Superior Studio Smart Humidifier (`LEH-S451S-WUS`, issue #20). Neither is listed in pyvesync yet; each request includes a `captureDiagnostics` dump from the Generic driver.
- **Models added in pyvesync 3.6.0 (issue #22):** `LAP-C341S` (`VeSyncAirEleva`, sold as Core 300S MaxAQ / Eleva 300X), `LAP-C511S` (`VeSyncAirEleva500`, Eleva 500X), `LAP-P201S` (`VeSyncAirVitalPet`, Vital Pet) and `LAP-P501S` (`VeSyncAirVitalPetPro`, Vital Pet Pro). Triage each: extend an existing driver where the pyvesync class matches one, otherwise follow the new-device flow in `CONTRIBUTING.md`.
- **Tower Fan timer commands.** On an `LTF-F422S-WUS`, VeSync rejects the driver's `setTimer` and `clearTimer` requests (inner code -1), so Set Timer and Cancel Timer do nothing, while the newer timer read `getTimerV2` answers. Plan: find the newer timer write payload, probe it on the fan, then switch both commands to it.
- **Tower Fan: keep oscillation off at power-on.** An `LTF-F422S-WUS` resets its oscillation setting to on at every power-on, including power-ons from the VeSync app (seen live: `oscillationSwitch` 0 before a power cycle, 1 after). Oscillation stops wherever the fan is pointing when it's turned off, so turning it off later from a rule can leave the fan at a random angle. Planned: a preference "Oscillation at power-on" (default: leave it to the fan; option: off) that sends the oscillation-off command right after a power-on is accepted, skipping the usual "already off" check, because the displayed value is still the one from before power-off. Depends on the command retry under Fixes, since a device can be briefly unreachable right after power-on. Check the Pedestal Fan for the same reset before applying it there.
- **Tower Fan sleep preference.** The `LTF-F422S-WUS` knows the `setSleepPreference` method but refused a flat `{sleepPreferenceType}` body (code 11000000), so a different body shape is needed. Probe candidate shapes on the fan before adding a command.

### Troubleshooting

- **Keep VeSync's own reason when a command fails, on every driver.** A failed command logs an error and records it for diagnostics, but for most commands the record holds only the driver's own label (for example "Mode write failed: manual"), not the code and message VeSync replied with, so the cause (device offline, tank removed, refused in sleep mode) is lost. The Superior 6000S drying commands already attach it. Plan: attach VeSync's reply to every failure record, with a lint rule so new commands can't leave it out.
- **A per-device "send raw request" command for diagnosing untested models.** Lets an owner send one request to their own device and post the logged reply, so a new model or a renamed VeSync field can be checked without a test driver. Refuses unless a "developer commands" preference is on (off by default), because Hubitat shows every declared command on the device page and to Rule Machine, Maker API and dashboards. Sends only to that device, through the existing child request path, with replies logged through the usual redaction; no parent-level version, because that could reach account endpoints.

---

## Tooling scope decisions and deferred lint rules

Recorded so they aren't re-proposed without context.

- **RULE37 / RULE39 deferred-coverage scope decisions.** Three theoretical bypass shapes are known but unexercised by any current driver or CHANGELOG and are intentionally not covered: snake_case setter names; multi-param command methods where only the first arg is guarded (the rest's casts aren't checked); and a `####` sub-header nested inside a changelog section (which wouldn't reset the section-scope tracker). All three are deliberate scope calls — widen reactively if a real instance ever appears.
- **RULE39's internal-jargon name set is curated-small by design, not exhaustive.** Compound-camelCase identifiers that can legitimately appear in technical `### Fixed`/`### Added` prose — VeSync API fields, parent-driver internals, API method names — are deliberately excluded so the rule doesn't strip audience-meaningful fix-mechanism detail that power-users and Maker API integrators rely on. Grow the set only when such a name lands in prose as a jargon-dump rather than as fix-explanation context.
- **APP_VERSION ↔ pyvesync drift monitoring lint rule (BP27 pattern).** The v2.7 release migrated the auth flow to pyvesync 3.4.1's two-stage OAuth after VeSync deprecated the legacy `/cloud/v1/user/login` endpoint via an appVersion gate. The coverage sub-agent flagged the lack of an automated drift-detection lint rule (compare this fork's `@Field static final String APP_VERSION` against pyvesync's `src/pyvesync/const.py` `APP_VERSION` at lint time). Deferred per the sub-agent's own calibration: a missing lint rule for a NEW bug-pattern category is WARN-not-FAIL on the first occurrence; the rule should be added when the pattern recurs. Add when (a) VeSync deprecates a second endpoint via the same appVersion gate (BP27 catalog entry would then have a `Fix scope: class-wide` shape), or (b) a non-trivial pyvesync APP_VERSION update is shipped and we miss the drift signal. Mechanism: a lint rule that fetches pyvesync's const.py from GitHub at lint time (offline mode tolerates fetch failure) and compares the two values; a delta of more than one minor version surfaces a WARN. Verified 2026-12-14: no drift — the fork's `APP_VERSION` matches pyvesync 3.6.0 `const.py`.

---

## Awaiting external input — release-agnostic

Items here can ship in any future release once the external signal arrives. Listed without a release-version label because we can't anticipate when the signal lands. Each item names the specific signal that unblocks it.

### Upstream pyvesync (merge / patch pending)

- **Pyvesync PR #505 (LV600S auto mode = `humidity`) — ✅ RESOLVED: CLOSED without merging 2026-07-11.** Upstream rejected the static `"auto"→"humidity"` flip, which validates our adaptive try-both retry in `LevoitLV600S.setMode` (tries canonical `"auto"`, falls back to `"humidity"` once, caches `state.firmwareVariant` — strictly dominates either static value). **No action needed** — our logic already handles both firmware variants. (Kept as institutional memory: do NOT adopt a static mist-mode flip if the question resurfaces.)
- **Upstream pyvesync PR — regional code roll-up.** Single PR contributing model codes back upstream that we cover but pyvesync's `device_map.py` doesn't enumerate: `LAP-V201S-WUSR`, `LAP-V201S-WEUR` (Vital 200S), `LAP-C201S-WUSR` (Core 200S), `LAP-C401S-KUSR` (PlasmaPro 400S-P black), `LPF-R432S-AUK` (UK Pedestal Fan), `LTF-F362S-WUSR` (36-inch Tower Fan, with note that hardware is sibling of F422S). Low-controversy patch; eliminates 6 of our enumeration gaps in one upstream merge. **Action:** we can write the patch ourselves and file the PR; benefit unlocks once pyvesync maintainer merges.
- **New Levoit models in-flight upstream (device-support pipeline — watch for a pyvesync release).** Checked 2026-12-14 against pyvesync 3.6.0:
  - **#541** — Levoit **NeoClassic 450S** humidifier (`LUH-N451S-WEU`): still open, not in 3.6.0.
  - **#525** — Levoit **Corebreeze 382S** Pedestal Fan (`LPF-R382S-AE…`), a sibling of our shipped Pedestal Fan (`LPF-R432S`): closed without merging; not in 3.6.0.
  - The Eleva 300X PRs (#548 / #546) were closed, but `LAP-C341S` landed in 3.6.0 another way; it is now tracked under v2.12 above (issue #22).
  - #547 (separating the OasisMist 450S `LUH-O451S-WUS` from `WUSR`/601S) was closed without merging; 3.6.0 still groups `LUH-O451S-WUS` with the 601S models, as our driver does.

  **Action:** none until a pyvesync release lands one of these (the tracker then files a new-device-support issue). A community owner of any of these can still request support ahead of upstream, using the PR source as the fixture reference.

### Hubitat platform (parser fix pending)

- **Hubitat platform bug BP20 — library `/* */` doc-header parser fails save.** Filed at [community thread 163611](https://community.hubitat.com/t/bug-report-library-save-returns-internal-error-on-doc-header-block-fw-2-4-4-156-2-5-0-126/163611). Workaround in place: lint RULE29 + `// line comments` in library source. As of 2026-12-14 the bug thread has no reply or fix report; not re-tested on platform 2.5.3. **When Hubitat fixes the parser:** revert the in-source NOTE block + `// → /* */` conversion in `LevoitDiagnosticsLib.groovy`, drop RULE29 from lint, scrub BP20 mentions from CONTRIBUTING.md / CLAUDE.md / dev+QA agents.

### Community signal (user report needed)

- **OasisMist 1000S WEUR nightlight payload fallback** — only if community reports failure with the current pyvesync-class pattern. Pyvesync's WEUR fixture doesn't actually exercise nightlight, leaving the payload underspecified upstream. Fallback: switch to spkesDE's single-method `setNightLightBrightness {nightLightBrightness: N}` pattern (1-line change in `LevoitOasisMist1000S.groovy:setNightlight`).
- **Sprout Air VOC/CO2 attribute population verification** — driver declares `voc` + `co2` attributes (Sprout Air is Levoit's air-quality flagship per marketing) but pyvesync's device_map.py doesn't list explicit VOC/CO2 features. Driver is null-safe — attributes stay null if API doesn't return them. Action if community reports null values: confirm pyvesync feature gap + drop attributes (or document as marketing-aspirational).

### Hardware / API capture availability

- **Plain (non-RGB) brightness nightlight for `LUH-O451S-WUSR`** — per pyvesync issue #500 refutation of the v2.1 "no nightlight (hardware lacks it)" CROSS-CHECK decision. WUSR variant DOES have a nightlight per the user report; investigate, capture/validate, re-add nightlight conditionally for that specific variant.
- **Tower Fan write-path parity with Pedestal Fan: the 36-inch `LTF-F362S`.** Probed on an `LTF-F422S-WUS` (2026-12-14): it rejects `setChildLock`, `setSmartCleaningReminder`, `setHighTemperatureReminder`, `setDeviceDisplay` and `setOscillationCalibration` (inner code -1), and its status reports none of those settings, so the 42-inch model gets none of them. Its `setDisplay` works as the driver sends it. The `LTF-F362S` is untested; it needs an owner to check whether it reports or accepts any of these.

- **Pedestal Fan write-path commands — refuted, awaiting API capture.** Seven Pedestal Fan setter commands and the Tower Fan `setSleepPreference` are blocked on API-shape discovery. Each was attempted with educated-guess payloads against real hardware; all refuted by VeSync API inner code (method-doesn't-exist or payload-format-wrong). Read-side fields populate correctly on poll, so the device hardware tracks this state — the cloud write paths via guessed method names are simply wrong.

  **Refuted attempts (don't repeat):**

  | Command | Payloads tried | Inner code | Notes |
  |---|---|---|---|
  | `setTimer` | `{action:"on"\|"off", total:N}` | -1 | pyvesync has no timer methods; HA PR #163353 still open |
  | `cancelTimer` | `clearTimer + {}` | -1 | Paired with setTimer failure |
  | `setSleepPreference` | flat `{sleepPreferenceType}` AND nested `{sleepPreference:{...}}` | 11000000 | Both "advanced" and "default" values tried; same shape on Tower Fan |
  | `setHighTemperatureThreshold` | `setHighTemperature + {highTemperature: degF×10}` | -1 | |
  | `setHighTemperatureReminder` | `{highTemperatureReminderState: 1\|0}` | -1 | |
  | `setLevelMemory` | `{workMode, level, enable}` | -1 | |
  | `runOscillationCalibration` | `oscillationCalibration + {}` | -1 | May be local-network only |

  **Hypothesis:** VeSync mobile app likely uses a different API namespace for several of these — possibly "schedule"-style for timer-related operations, possibly local-network (not cloud) for oscillation calibration.

  **Resolution path:** mitmproxy capture of the VeSync mobile app's actual request for each feature. iOS/Android with the app installed; trigger each feature once; capture the corresponding `/cloud/v2/deviceManaged/bypassV2` request body. Read-only attributes for these fields remain declared in the driver so users can see device state.

- **Coverage gaps — 4 Levoit devices unsupported.** Each blocked on external work: pyvesync upstream enumeration, community `state.deviceType` capture from real device, or product not yet shipping publicly.

  | Device | Model code(s) | Likely pyvesync class | Blocker |
  |---|---|---|---|
  | Classic 36-Inch Smart Tower Fan | `LTF-F362S-WUSR` (+ likely region siblings) | Likely `VeSyncTowerFan` (same as 42-inch `LTF-F422S`) | pyvesync has not yet enumerated the dev_type. Either wait for upstream, or one community owner can share their device's `state.deviceType` from a Hubitat Generic-driver install + a debug-log payload sample to confirm the class is identical. May need fan-level cap adjustment if the smaller fan has fewer than 12 speeds. |
  | Core Mini / Core Mini-P | `LAP-C161-WUS`, `LAP-C161-KUS` | Unknown — could be `VeSyncAirBypass` (Tier 2 sibling of Core 200S) OR could be BLE-only | pyvesync has zero entries for `LAP-C161`. First action: open a pyvesync issue with a deviceType capture from a real Mini, or wait for a community report. |
  | CirculAir Oscillating Fan (2-in-1 pedestal/tabletop) | Model code unknown publicly (likely `LSF-*` or `LCF-*` per naming pattern) | Unknown | Model code itself isn't surfaced in any retailer listing reviewed. Need a community owner to share `state.deviceType` from a Hubitat install via existing parent's Generic-driver fall-through. Pyvesync class TBD. |
  | Pet Odor & Hair Air Purifier (CES 2025 announce, Q2 2026 launch) | TBD — not yet shipping | Likely `VeSyncAirBaseV2` sibling but unverified | Product hadn't shipped publicly as of Levoit's CES 2025 press release. pyvesync 3.6.0 added Vital Pet (`LAP-P201S`) and Vital Pet Pro (`LAP-P501S`), which may be this product; triage under issue #22. |

  If you own one of these and your Hubitat hub is connected to the VeSync cloud via this fork's parent driver, please share the `state.deviceType` value (visible on the Generic child device's State Variables) on the [Hubitat community thread](https://community.hubitat.com/t/release-levoit-air-purifiers-humidifiers-and-fans/163499) — that's what unblocks adding support.

---

## Beyond next release — unscheduled

Items below are not yet locked to a release. They're available for community pickup or maintainer prioritization as time permits.

### Tier 4 — out-of-scope unless demand surfaces

- **LV-PUR131S** / **LV-RH131S** — older WiFi 131 line. Different API entirely (NOT bypassV2). Older Wi-Fi cloud protocol with different envelope; would need a separate `sendV1Request` path. Substantial separate code path for products that are EOL (~2018-2020 generation). **Recommend SKIP** unless explicit community demand justifies the infrastructure work.

### Features

- **Show the schedules stored on a device.** Schedules made in the VeSync app run from VeSync, not from Hubitat, so a device can change on its own with nothing in the hub's logs to explain it. Bypass-V2 status replies carry a `scheduleCount`, and on a Superior 6000S the list is readable with the bypassV2 request `getSchedulesV3 {index: 0}` (paged by `index`). Each schedule carries an id, an enabled flag, a weekday bitmask, a time in seconds since local midnight, and its actions; there is no name. On that unit the device's enabled flags did not match what the VeSync app showed, which is a further reason to make them visible. First step: a read-only command that lists each schedule's on/off state, days, time and action, plus a `scheduleCount` attribute. Turning schedules on or off from Hubitat would be a later, separate step. Many Levoit models have app schedules, so check which families answer the request before deciding where it lives (per driver or in a shared library).

### User-visible polish

- **BREAKING (future major) — Unify `airQuality` attribute type across Core and Vital/Generic families.** Core 300S/400S/600S emit `airQuality` as a **number** (US AQI, 0–500, same value as `aqi`). Vital 100S/200S and Generic emit `airQuality` as a **string** (categorical label: "good", "moderate", "poor", "very poor"). The two representations are incompatible for cross-family Rule Machine conditions and dashboard bindings. The correct long-term fix is to pick one canonical type — most likely **number (AQI)** for all purifier families — and migrate the Vital/Generic drivers from the categorical string to the computed AQI value. This is BP9-breaking: Vital's string `airQuality` has shipped since v2.1; changing its type orphans any existing Rule Machine conditions or dashboard tiles that compare it as a string (e.g., `IF airQuality = "good"`). Deferred out of the v2.6 additive line on those grounds. Schedule for a future major release where BREAKING changes are expected and documented in the migration guide.

- **Hide `duration` parameter from `setLevel` UI on Levoit drivers (UX polish).** Hubitat's `SwitchLevel` capability advertises `setLevel(level, duration)` in the device-page command card and Rule Machine "Set Level" action. For VeSync devices the duration parameter is a no-op (no hardware fade exists; we ignore it). Showing the input field anyway is bad UX — users may enter a value expecting it to take effect. Fix pattern: declare a custom command override alongside the capability declaration: `command "setLevel", [[name: "Level*", type: "NUMBER", description: "0-100"]]`. This narrows the device-page UI to a single Level field while leaving the capability contract (and the 2-arg implementation that v2.4 added) intact. Caveats: the override may not affect Rule Machine's "Set Level" action editor (RM uses its own action-template system); per-Hubitat-version variance — older platform versions ignore command overrides on capability-provided methods. Pre-flight verification on FW 2.5.0.126+ before applying across every driver that declares `SwitchLevel`.

### Tooling & dev experience

- **NUMBER-input "NaN" UI quirk on `setSpeed`/`setMistLevel`/`setHumidity`/etc.** Hubitat's device-page command card renders `<input type="number">` for `NUMBER`-typed parameters. With no value bound, browsers display "NaN" until the user types. Affects every `NUMBER` command across this fork (Pedestal/Tower Fan `setSpeed`, all humidifiers' `setMistLevel` + `setHumidity`, EverestAir/Sprout `setFanSpeed`, etc.) and is a Hubitat platform behavior, not a per-driver bug. Speculative `range:` / `defaultValue:` keys on the parameter map were tried in v2.4 and don't take effect (not in Hubitat's documented command-parameter spec). Possible fix: convert `setSpeed` (and similar) to `ENUM` with explicit string constraints — gives a dropdown, eliminates NaN. Tradeoff: programmatic callers must handle string-typed input (a 1-line `setSpeed(val) { setSpeed(val as Integer) }` shim covers it). FanControl capability's own `setSpeed(named)` is unaffected. Worth doing as a cross-driver UX polish pass.
- **PyvesyncCoverageSpec — class-source introspection (post-MVP).** Current MVP is fixture-vs-fixture parity (method name + data key set). Misses: payload data values, response field coverage, structural depth, and class-source-vs-port mismatches like the OasisMist 1000S WEUR nightlight ambiguity (pyvesync class CODE has the split but the FIXTURE doesn't exercise it). Extension: parse pyvesync's `vesyncfan.py` symbolically, compare method signatures + payload-builder logic against our drivers, surface gaps the fixture-only gate can't see. Higher build cost; do only if the auto-tracking bot's Output A/B reveals a real need.

### Speculative / unresolved API questions

Open questions about VeSync API behavior that we haven't fully resolved. If you find answers, update this section in the same PR.

1. **Why Superior 6000S responses double-wrap and Vital 200S responses don't.** Both use bypassV2. Pyvesync handles both via `process_bypassv2_result` helper that abstracts the unwrap. The actual cloud-side reason isn't documented.
2. **Whether VeSync rate-limits per-account or per-IP.** Empty-result polls are common (~10-30% on healthy installs). We assume rate-limiting; could also be transient cloud failures. Real cap is unknown.
3. **Whether older firmware on Vital 200S returns the same fields.** Our diagnostic-confirmed field set is from one user's device. Older units might have different fields; the V102S fixture in pyvesync suggests the field set has evolved over firmware versions.
4. **Whether EU VeSync accounts require the EU host (`smartapi.vesync.eu`) for initial login, or only for device commands.** Region routing via the `VeSync API region` preference is in place; the login-vs-command distinction is unconfirmed. Community EU-hardware reports welcome on the [Hubitat thread](https://community.hubitat.com/t/release-levoit-air-purifiers-humidifiers-and-fans/163499).

### Adjacent product directions

- **Alexa voice-control richness — RESEARCHED 2026-06-14: not worth pursuing as an "add richer capabilities" effort; capped by Hubitat's built-in Amazon Echo Skill.** The built-in skill is a fixed, capability-driven gateway. It exposes `Switch` (on/off), `SwitchLevel` (percentage — the *reliable* speed path), `FanControl` (named speeds, but community-reported flaky), and `TemperatureMeasurement` (readable). It does **not** expose `AirQuality` or `RelativeHumidityMeasurement` (no humidity/AQI readout by voice — also an Amazon-side gap), does **not** surface custom commands (`setMode`/`setMistLevel`/`setHumidity` — so "set the purifier to auto" is unreachable), and does **not** map any Hubitat capability to Alexa's ModeController/RangeController (those are custom-Smart-Home-skill-only — adding Hubitat capabilities cannot conjure them). Richer semantics (modes, humidity/AQI, an "Air Purifier"/"Humidifier" device category) require authoring a custom Alexa Smart Home skill (AWS Lambda) — a separate project, out of scope for a driver. Echo Speaks is TTS/media, not richer device control. Sources: Hubitat `docs2.hubitat.com/en/apps/amazon-echo-skill` (verbatim supported-capability list) + community threads on humidity/fan-control exposure + Alexa Smart Home `ModeController`/`RangeController` docs. **The only reachable improvement the research surfaced** is an under-declaration gap (EverestAir + Sprout Air have a `setFanSpeed` command but declare neither `SwitchLevel` nor `FanControl`, so they're on/off-only via Alexa/RM/dashboards while Core/Vital purifiers get percentage speed) — rolled into the capability-alignment audit rather than treated as an Alexa feature.
- **Migration guide for users coming from a Home Assistant + Homebridge bridge.** Some community users used HA-as-bridge to get Vital 200S working before our v2.0 native support; a migration-from-bridge guide could ease their transition.

### Far backlog — maybe (not committed)

Items that have been considered but aren't priorities. Recorded so they don't get re-proposed without context. Build only if a specific need emerges.

- **Release automation Tier 1 — `scripts/release.sh`.** A bash/Python implementation of the mechanical parts of the `/cut-release` slash command (version bumps + lockstep + manifest reconciliation + drift detection). Doesn't replace the prose-generation parts (releaseNotes content, CHANGELOG bullets, PR body) which still need a human or Claude session. Maintainer always uses the Claude-driven flow today, so this only matters if the maintainer wants to cut releases outside Claude OR a non-Claude fork wants its own release flow. ~2-3 hr build cost; net ROI low at current scale.

---

## Critical naming traps

When adding new device support, watch for these — they've bitten contributors before:

- **`LUH-A602S` vs `LUH-A603S`** — both branded "LV600S", but DIFFERENT pyvesync classes (`VeSyncHumid200300S` vs `VeSyncLV600S`). Different mode-name conventions.
- **`LEH-S601S` vs `LUH-S601S` vs `LUH-M101S`** — Superior 6000S vs OasisMist 1000S, completely different products with confusingly similar codes. Parent `deviceType()` regex matching needs to be precise.
- **`LUH-O451S` vs `LUH-O601S`** — pyvesync groups `-O601S` under OasisMist 450S (NOT OasisMist 1000S) per real-device behavior.
- **`VeSyncHumid200S` vs `VeSyncHumid200300S`** — different classes for Classic 200S vs Classic 300S/Dual 200S/LV600S/OasisMist 450S. The "200/300" in the class name is concatenation, not a range.

---

## Things we explicitly won't do

- **Don't trust Homebridge plugin code as canonical.** Pyvesync only.
- **Don't change `name:` metadata of an existing driver.** Always add new drivers; never rename. (The Hubitat platform associates devices to drivers by name; changing it orphans every device the maintainer has installed.)
- **Don't hardcode hub IPs, device IDs, or other per-install identifiers** in committed files (agent definitions, fixtures, etc.). Per-install context belongs in local config or test fixtures only.

---

## How to contribute to a roadmap item

Each item here is fair game for a community PR. The general path:

1. **Read [`CONTRIBUTING.md`](CONTRIBUTING.md)** for the codebase tour, conventions, test runners and PR flow ([`CLAUDE.md`](CLAUDE.md) adds the AI pipeline on top).
2. **Pyvesync first.** For any new device support, start at [pyvesync](https://github.com/webdjoe/pyvesync) — `src/pyvesync/device_map.py` for device class assignment, `src/tests/api/...` for canonical request/response fixtures. Don't trust other reverse-engineered clients as the source of truth.
3. **Open an issue** before doing a large diff so we can confirm scope + sequencing (e.g. "I want to add &lt;new device&gt; — does that fit the next release or should it land later?").
4. **Run the Spock harness + lint locally** before opening a PR. CI gates both, but local fast-feedback saves round-trips.
5. **Live-test if you have the hardware.** If you don't, note that in the PR — the maintainer or another community user with matching hardware can test before merge.
