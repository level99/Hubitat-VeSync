"""
lib_hook_contract.py — RULE58: a driver that ``#include``s a family library MUST provide the
host hooks that library requires — either defined in the driver itself, or supplied by another
library the driver also includes.

WHY: the shared family libs call back into host-provided "hook" methods (e.g. LevoitV2Air calls
``getValidModes()``; LevoitCorePurifier calls ``getSpeedBands()`` / ``supportsAutoMode()`` /
``supportedFanSpeedsJson()``). Today those contracts live only in a header comment. A new
family driver that forgets a hook COMPILES fine and then throws ``MissingMethodException`` on the
first command a user issues — a BP1-class "silently dead until used" bug, one level up. This rule
turns that runtime crash into a build-time FAIL.

Transitive resolution: a hook required by lib X is satisfied if it is defined in the driver OR in
any OTHER lib the driver includes (e.g. the AQ trio's ``mapIntegerToSpeed``, required by
LevoitCoreAQPurifier, is provided by the sibling LevoitCorePurifier they also include).

Scope: DRIVER files only (a `definition(`/`metadata {` file). Library files (`library(`) are the
things that REQUIRE hooks, not provide them, so they are skipped.

Maintenance: LIB_REQUIRED_HOOKS is the single source of truth. When a family lib adds/removes a
required host hook, update the row here in the same diff (RULE13 — the mechanism must track the
contract, not drift from it).
"""

import re
from pathlib import Path
from lint_rules._helpers import make_finding_for_file
from lint_rules.groovy_lite import clean_source

DRIVER_DIR_FRAGMENT = "Drivers/Levoit/"

# include-name (level99.<X>)  ->  host hooks the driver must provide
LIB_REQUIRED_HOOKS = {
    "LevoitCorePurifier":   ["getSpeedBands", "supportsAutoMode", "supportedFanSpeedsJson"],
    "LevoitCoreAQPurifier": ["mapIntegerToSpeed", "getAutoModes"],
    "LevoitV2Air":          ["getValidModes", "applyStatus"],
    "LevoitHumidifier":     ["powerPayload"],
}

_INCLUDE_RE = re.compile(r'#include\s+level99\.(\w+)')
# A method definition of any Groovy flavour: optional private/public/static, then def or a
# return-type token, then the name and an opening paren. Captures the method name.
_METHOD_DEF_RE = re.compile(
    r'^[ \t]*(?:(?:private|public|protected|static)\s+)*'
    r'(?:def|void|boolean|Boolean|int|Integer|long|Long|String|BigDecimal|Object|Map|List|[A-Z]\w*)\s+'
    r'(\w+)\s*\(',
    re.MULTILINE,
)


def _methods_defined_in(text):
    return set(_METHOD_DEF_RE.findall(text))


def check_rule58_lib_hook_contract(path, raw_lines, cleaned_lines, raw_text, config, rel_base):
    findings = []

    if path.suffix != '.groovy':
        return findings
    if DRIVER_DIR_FRAGMENT not in str(path).replace('\\', '/'):
        return findings
    # Only DRIVER files provide host hooks. Library files (they REQUIRE hooks) are skipped.
    if re.search(r'\blibrary\s*\(', raw_text):
        return findings

    includes = _INCLUDE_RE.findall(raw_text)
    required = [(inc, LIB_REQUIRED_HOOKS[inc]) for inc in includes if inc in LIB_REQUIRED_HOOKS]
    if not required:
        return findings

    # Available hooks = defined in this driver + defined in any included lib (1 level; libs may in
    # turn include others, but a family driver includes the full chain it uses directly).
    #
    # Detect hooks from COMMENT-STRIPPED text, never raw source: a commented-out
    # `// def getValidModes() {...}` (or a block-commented hook) is NOT provided at runtime,
    # so counting it would false-negative — the rule would pass while the driver throws
    # MissingMethodException on first use. `cleaned_lines` is already comment-stripped by the
    # lint framework (block + line comments); apply the same clean_source stripper to each
    # sibling-lib body before scanning it.
    available = _methods_defined_in("\n".join(cleaned_lines))
    drivers_dir = path.parent
    for inc in includes:
        lib_file = drivers_dir / f"{inc}Lib.groovy"
        if lib_file.exists():
            try:
                _, lib_cleaned_lines = clean_source(
                    lib_file.read_text(encoding='utf-8', errors='replace')
                )
                available |= _methods_defined_in("\n".join(lib_cleaned_lines))
            except OSError:
                pass

    file_rel = str(path.relative_to(rel_base)).replace('\\', '/')
    for inc, hooks in required:
        for hook in hooks:
            if hook not in available:
                findings.append(make_finding_for_file(
                    severity='FAIL',
                    rule_id='RULE58_lib_hook_contract',
                    title=(
                        f"driver #includes level99.{inc} but neither it nor any included library "
                        f"provides the required host hook '{hook}()' — the library calls it, so the "
                        f"driver will throw MissingMethodException at runtime"
                    ),
                    file_str=file_rel,
                    lineno=1,
                    context=f"    #include level99.{inc}  (requires host hook {hook}())",
                    why=(
                        f"LevoitLib '{inc}' calls back into host-provided '{hook}()'. Define it in "
                        f"this driver (or ensure an included sibling lib provides it). See the "
                        f"library's header 'HOST HOOKS' / 'REQUIRES: host driver provides' contract."
                    ),
                    fix=(
                        f"Add `def {hook}(...) {{ ... }}` to this driver returning what "
                        f"level99.{inc} expects, or #include the sibling lib that provides it."
                    ),
                ))
    return findings


ALL_RULES = [check_rule58_lib_hook_contract]
