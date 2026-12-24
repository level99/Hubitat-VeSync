package drivers

import spock.lang.Specification
import spock.lang.Unroll

/**
 * CrossSlotDedupGuardSpec — BP30 Layer 3 cross-slot consistency (docs/BUG-PATTERNS.md, BP30).
 *
 * The storm dedup keeps one slot per command type ("mode", "speed", "fanSpeed", "fanLevel"). A
 * successful write of one type can change what another slot's last write set: a speed write puts
 * the purifier in manual mode, a mode change sets the speed it runs at. If the other slot is left
 * as it was, a repeat of its earlier command inside the 2 s window is dropped as a duplicate,
 * though the device no longer reflects it (speed low -> auto -> low sends only two writes).
 *
 * Class (authoritative predicate): in a driver family (a driver that #includes
 * level99.LevoitChildBase, plus the family libraries it includes; LevoitChildBase and
 * LevoitDiagnostics are infrastructure and left out) whose code records two or more distinct
 * dedup slots (`stormDuplicate("<slot>"` / `isDuplicateWrite("<slot>"`), every method that
 * assigns state.mode, state.speed, state.fanSpeed, state.fanLevel or state.lastFanSpeed must
 * also call clearDuplicateWriteUnless(...), the helper that aligns a sibling slot with the value
 * now in effect. A status-parse method (apply*, update, updated, installed, initialize,
 * uninstalled) only mirrors what the device reports and is out of scope, but only while its
 * body writes nothing (no hubBypass / sendBypassRequest call and no call of a write helper:
 * set*, handle*, doSet*, send*Level, on, off). A method that is correct without the call
 * carries a `// BP30 cross-slot waiver: <reason>` comment.
 *
 * Limits:
 *   - the check is per method, not per branch: one aligning call anywhere in the method
 *     satisfies it;
 *   - a slot name built at run time, or a state key assigned through a subscript
 *     (state["mode"] = ...), is not seen;
 *   - methods are found by a header regex (modifiers, def or a return type with optional
 *     generics, a parameter list that may span lines, then `{`): a parameter list containing
 *     a `)` (e.g. a default value calling a method) or a closure-typed field is not parsed;
 *   - a write made by a helper the method calls is seen only through the helper-name list above.
 */
class CrossSlotDedupGuardSpec extends Specification {

    static final File DRIVER_DIR = new File("Drivers/Levoit")
    static final List<String> INFRA_LIBS = ["LevoitChildBase", "LevoitDiagnostics"]
    static final String WAIVER = "BP30 cross-slot waiver:"
    static final def PARSE_METHOD = ~/apply\w*|update|updated|installed|initialize|uninstalled/
    // A parse-named method is exempt only when it writes nothing: no bypass call and no call of a
    // write helper (set*/handle*/doSet*/send*Level, on/off).
    // (handleEvent is the Core line's sendEvent wrapper, not a write.)
    static final def WRITES = ~/\bhubBypass\s*\(|\bsendBypassRequest\s*\(|(?<![\w.])(?:set[A-Z]\w*|handle(?!Event\b)[A-Z]\w*|doSet\w*|send\w*Level|on|off)\s*\(/
    static final def COMMIT = ~/\bstate\s*\.\s*(?:mode|speed|fanSpeed|fanLevel|lastFanSpeed)\s*=(?!=)/
    static final def ALIGN = ~/\bclearDuplicateWriteUnless\s*\(/
    static final def SLOT = ~/\b(?:stormDuplicate|isDuplicateWrite)\s*\(\s*"(\w+)"/

    /** Comments blanked (line breaks kept); string contents are kept, so slot names stay readable. */
    static String blankComments(String src) {
        StringBuilder out = new StringBuilder(src.length())
        int i = 0, n = src.length()
        while (i < n) {
            char c = src.charAt(i)
            char next = (i + 1 < n) ? src.charAt(i + 1) : (char) 0
            if (c == '/' && next == '/') {
                while (i < n && src.charAt(i) != '\n') { out.append(' '); i++ }
            } else if (c == '/' && next == '*') {
                while (i < n && !(src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/')) {
                    out.append(src.charAt(i) == '\n' ? '\n' : ' '); i++
                }
                if (i < n) { out.append("  "); i += 2 }
            } else if (c == '"' || c == '\'') {
                char q = c
                out.append(c); i++
                while (i < n && src.charAt(i) != q) {
                    if (src.charAt(i) == '\\' && i + 1 < n) { out.append(src.charAt(i)).append(src.charAt(i + 1)); i += 2; continue }
                    out.append(src.charAt(i)); i++
                }
                if (i < n) { out.append(src.charAt(i)); i++ }
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    /**
     * Only the comments of src, same length and line breaks: every character blankComments
     * replaced (a comment character) is kept, everything else becomes a space.
     */
    static String commentsOnly(String src, String blanked) {
        StringBuilder out = new StringBuilder(src.length())
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i)
            out.append(blanked.charAt(i) != c ? c : (c == '\n' ? '\n' : ' '))
        }
        return out.toString()
    }

    /** [name, start, end] of each top-level method, found on comment-blanked text by brace matching. */
    static List<List> methods(String blanked) {
        List<List> out = []
        // A method header: optional modifiers, then def or a return type (a primitive or a capitalised
        // type name, optionally generic, e.g. List<Map>), the name, and a parameter list that may
        // span lines, then the opening brace.
        def m = (blanked =~ /(?m)^[ \t]*(?:(?:private|public|protected|static|final)\s+)*(?:def|void|boolean|int|long|double|float|[A-Z][\w.]*(?:<[^>{};]*>)?(?:\[\])?)\s+(\w+)\s*\([^)]*\)\s*\{/)
        while (m.find()) {
            int open = m.end() - 1
            int depth = 0
            int j = open
            for (; j < blanked.length(); j++) {
                char ch = blanked.charAt(j)
                if (ch == '{') depth++
                else if (ch == '}') { depth--; if (depth == 0) break }
            }
            out << [m.group(1), m.start(), j]
        }
        return out
    }

    /**
     * Findings for one driver family: files maps file name -> source text (the driver and its
     * family libraries). Empty when the family records fewer than two dedup slots.
     */
    static List<String> findings(Map<String, String> files) {
        Set<String> slots = [] as Set
        files.each { name, src -> def s = SLOT.matcher(blankComments(src)); while (s.find()) slots << s.group(1) }
        if (slots.size() < 2) return []
        List<String> out = []
        files.each { String name, String src ->
            String blanked = blankComments(src)
            methods(blanked).each { List meth ->
                String mName = meth[0]; int start = meth[1]; int end = meth[2]
                String body = blanked.substring(start, end + 1)
                String inner = body.substring(body.indexOf('{') + 1)
                if (mName ==~ PARSE_METHOD && !WRITES.matcher(inner).find()) return
                if (!COMMIT.matcher(body).find()) return
                if (ALIGN.matcher(body).find()) return
                // A waiver is a line comment with a reason; the same words in a string do not count,
                // so the waiver is looked for in the comment text only.
                if (commentsOnly(src, blanked).substring(start, end + 1) =~ /\/\/\s*BP30 cross-slot waiver:\s*\S/) return
                int line = blanked.substring(0, start).count('\n') + 1
                out << "${name}:${line} ${mName}() commits a dedup-tracked state value but aligns no sibling slot (slots ${slots.sort()})"
            }
        }
        return out
    }

    /** Every real family: driver + its non-infrastructure #include'd libraries. */
    static List<Map<String, String>> families() {
        (DRIVER_DIR.listFiles() ?: [] as File[]).findAll { File f ->
            f.name.endsWith(".groovy") && f.getText("UTF-8") =~ /(?m)^\s*#include\s+level99\.LevoitChildBase\s*$/
        }.sort { it.name }.collect { File driver ->
            String text = driver.getText("UTF-8")
            Map<String, String> files = [(driver.name): text]
            (text =~ /(?m)^\s*#include\s+level99\.(\w+)/).collect { it[1] as String }
                .findAll { !(it in INFRA_LIBS) }
                .each { String lib ->
                    File lf = new File(DRIVER_DIR, "${lib}Lib.groovy")
                    if (lf.exists()) files[lf.name] = lf.getText("UTF-8")
                }
            files
        }
    }

    def "every multi-slot family aligns the sibling dedup slot when a write commits a tracked value"() {
        given:
        List<Map<String, String>> fams = families()
        assert fams.size() > 15 : "expected the child drivers under ${DRIVER_DIR} (working dir?)"
        assert fams.count { findings(it.collectEntries { k, v -> [k, v.replaceAll(/clearDuplicateWriteUnless/, "x")] }).size() > 0 } >= 4 :
            "expected the Core, Vital, V2-Air and fan families to be multi-slot families"

        when:
        List<String> found = fams.collectMany { findings(it) }.unique()

        then:
        assert found.isEmpty() :
            "write paths that leave a sibling dedup slot stale; call clearDuplicateWriteUnless(<slot>, " +
            "<value now in effect>) on the success path, or add a '// ${WAIVER} <reason>' comment:\n  " +
            found.join("\n  ")
    }

    @Unroll
    def "must catch: #label"() {
        expect:
        !findings(files).isEmpty()

        where:
        label                                              | files
        "a speed write commits manual mode, no alignment"  | ["F.groovy": '''
def setSpeed(s) {
    if (stormDuplicate("speed", s, "setSpeed")) return
    if (httpOk(hubBypass("setLevel", [l: 1]))) { state.speed = s; state.mode = "manual" }
}
def setMode(m) {
    if (stormDuplicate("mode", m, "setMode")) return
    if (httpOk(hubBypass("setPurifierMode", [m: m]))) { state.mode = m; clearDuplicateWriteUnless("speed", m) }
}
''']
        "only the B1 failure clear (clearDuplicateWrite)"  | ["F.groovy": '''
def setFanSpeed(s) {
    if (stormDuplicate("fanSpeed", s, "setFanSpeed")) return
    if (httpOk(hubBypass("setLevel", [l: s]))) { state.lastFanSpeed = s } else { clearDuplicateWrite("fanSpeed") }
}
def setMode(m) { if (isDuplicateWrite("mode", m)) return }
''']
        "slots split across a driver and its library"      | ["D.groovy": 'def setMode(m) { if (stormDuplicate("mode", m, "x")) return }',
                                                               "L.groovy": '''
private boolean sendLevel(Integer l) {
    if (stormDuplicate("fanLevel", l, "sendLevel")) return true
    if (httpOk(hubBypass("setLevel", [l: l]))) { state.fanLevel = l; return true }
}
''']
        "a write method named apply*"                      | ["F.groovy": '''
def applySpeed(s) {
    if (httpOk(hubBypass("setLevel", [l: s]))) { state.speed = s; state.mode = "manual" }
}
def setSpeed(s) { if (stormDuplicate("speed", s, "x")) return }
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a generic return type, multi-line header (private Map<String, Object>)" | ["F.groovy": '''
private Map<String, Object> setSpeedLevel(Integer level,
                                          Map opts) {
    if (stormDuplicate("speed", level, "x")) return [:]
    if (httpOk(hubBypass("setLevel", [l: level]))) { state.speed = level; return [ok: true] }
    return [:]
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a primitive-typed header (private int)"           | ["F.groovy": '''
private int writeSpeed(int level) {
    if (stormDuplicate("speed", level, "x")) return 0
    if (httpOk(hubBypass("setLevel", [l: level]))) { state.speed = level }
    return 1
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a // waiver comment inside a string is not a waiver" | ["F.groovy": '''
def setSpeed(s) {
    logDebug "see http://BP30 cross-slot waiver: t"
    if (stormDuplicate("speed", s, "x")) return
    state.speed = s
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a waiver token inside a string is not a waiver"   | ["F.groovy": '''
def setSpeed(s) {
    log.debug "BP30 cross-slot waiver: not a comment"
    if (stormDuplicate("speed", s, "x")) return
    state.speed = s
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
    }

    @Unroll
    def "must not catch: #label"() {
        expect:
        findings(files).isEmpty()

        where:
        label                                              | files
        "the write aligns the sibling slot"                | ["F.groovy": '''
def setSpeed(s) {
    if (stormDuplicate("speed", s, "setSpeed")) return
    if (httpOk(hubBypass("setLevel", [l: 1]))) { state.speed = s; clearDuplicateWriteUnless("mode", "manual") }
}
def setMode(m) { if (stormDuplicate("mode", m, "setMode")) return }
''']
        "a reasoned waiver comment"                        | ["F.groovy": '''
def setSpeed(s) {
    if (stormDuplicate("speed", s, "x")) return
    // BP30 cross-slot waiver: this speed write never changes the mode on this model
    state.speed = s
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a status parse mirrors the reported state (handleEvent is not a write)" | ["F.groovy": '''
def applyStatus(status) { state.mode = status.mode; state.speed = status.speed; handleEvent("mode", status.mode); device.sendEvent(name: "x", value: 1) }
def setSpeed(s) { if (stormDuplicate("speed", s, "x")) return }
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
        "a single-slot family has no sibling slot"         | ["F.groovy": '''
def setMode(m) {
    if (stormDuplicate("mode", m, "setMode")) return
    if (httpOk(hubBypass("setHumidityMode", [m: m]))) state.mode = m
}
''']
        "a slot name in a comment is not a slot"           | ["F.groovy": '''
// stormDuplicate("speed", s, "doc example")
def setMode(m) {
    if (stormDuplicate("mode", m, "setMode")) return
    if (httpOk(hubBypass("setHumidityMode", [m: m]))) state.mode = m
}
''']
        "a comparison is not a commit"                     | ["F.groovy": '''
def setSpeed(s) {
    if (stormDuplicate("speed", s, "x")) return
    if (state.mode == "manual") hubBypass("setLevel", [l: 1])
}
def setMode(m) { if (stormDuplicate("mode", m, "x")) return }
''']
    }
}
