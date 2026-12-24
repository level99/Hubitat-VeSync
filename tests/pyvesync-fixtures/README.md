# tests/pyvesync-fixtures/

Vendored pyvesync API fixture files used by `PyvesyncCoverageSpec.groovy` to assert
payload field-name parity between our driver fixtures and pyvesync's canonical requests.

## Pinned version

**pyvesync tag: 3.5.1 (commit 6ce2ae4 — 2026-11-08)**

Source: https://github.com/webdjoe/pyvesync/tree/3.5.1/src/tests/api/

## Format

Each file preserves the original pyvesync YAML schema exactly:

```yaml
<operation_name>:
  json_object:
    payload:
      method: <bypassV2 method name>
      source: APP
      data: { ... fields ... }
  method: post
  url: /cloud/v2/deviceManaged/bypassV2
```

`PyvesyncCoverageSpec` reads `[op_name].json_object.payload.method` and
`[op_name].json_object.payload.data.keySet()` from these files.

## Refresh protocol

When pyvesync releases a new version:
1. Run `uv run --python 3.12 tools/pyvesync-tracker/refresh.py <new_tag>` (the weekly
   tracker workflow does this). It re-vendors every file in the table below, bumps the
   pinned tag here, and regenerates the virtual parent's `FIXTURE_OPS`. Never hand-edit a
   fixture body here; to vendor a new file, add it to `FIXTURES` in `refresh.py` and to the
   table below, then run the refresh. `tests/test_pyvesync_vendoring.py` fails if a file
   here is not vendored that way.
2. Run `./gradlew test` — any payload field-name changes will cause `PyvesyncCoverageSpec` failures.
3. Investigate each failure: is the pyvesync change a confirmed API change, or a pyvesync bug fix?
4. Update our `tests/fixtures/*.yaml` driver fixtures and drivers to match confirmed changes.

## File mapping (pyvesync path -> this directory)

| pyvesync path | vendored as |
|---|---|
| `src/tests/api/vesyncpurifier/Core200S.yaml` | `Core200S.yaml` |
| `src/tests/api/vesyncpurifier/Core300S.yaml` | `Core300S.yaml` |
| `src/tests/api/vesyncpurifier/Core400S.yaml` | `Core400S.yaml` |
| `src/tests/api/vesyncpurifier/Core600S.yaml` | `Core600S.yaml` |
| `src/tests/api/vesyncpurifier/LAP-V102S.yaml` | `LAP-V102S.yaml` |
| `src/tests/api/vesyncpurifier/LAP-V201S.yaml` | `LAP-V201S.yaml` |
| `src/tests/api/vesyncpurifier/LAP-B851S-WUS.yaml` | `LAP-B851S-WUS.yaml` |
| `src/tests/api/vesyncpurifier/EL551S.yaml` | `EL551S.yaml` |
| `src/tests/api/vesynchumidifier/Classic200S.yaml` | `Classic200S.yaml` |
| `src/tests/api/vesynchumidifier/Classic300S.yaml` | `Classic300S.yaml` |
| `src/tests/api/vesynchumidifier/Dual200S.yaml` | `Dual200S.yaml` |
| `src/tests/api/vesynchumidifier/LUH-A602S-WUS.yaml` | `LUH-A602S-WUS.yaml` |
| `src/tests/api/vesynchumidifier/LUH-A603S-WUS.yaml` | `LUH-A603S-WUS.yaml` |
| `src/tests/api/vesynchumidifier/LUH-O451S-WUS.yaml` | `LUH-O451S-WUS.yaml` |
| `src/tests/api/vesynchumidifier/LUH-O451S-WEU.yaml` | `LUH-O451S-WEU.yaml` |
| `src/tests/api/vesynchumidifier/LUH-M101S-WUS.yaml` | `LUH-M101S-WUS.yaml` |
| `src/tests/api/vesynchumidifier/LEH-B381S.yaml` | `LEH-B381S.yaml` |
| `src/tests/api/vesynchumidifier/LEH-S601S.yaml` | `LEH-S601S.yaml` |
| `src/tests/api/vesyncfan/LTF-F422S.yaml` | `LTF-F422S.yaml` |
| `src/tests/api/vesyncfan/LPF-R423S.yaml` | `LPF-R423S.yaml` |
