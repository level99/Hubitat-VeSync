package drivers

import spock.lang.Specification
import spock.lang.Unroll

/**
 * BypassReplyPredicateGuardSpec — no child driver or family library decides on its own whether a
 * bypassV2 reply succeeded.
 *
 * Class (authoritative predicate): a read of a reply's HTTP status or of its outer / inner result
 * code — `<x>.status` compared or cast, `<x>.data.code`, `<x>.result.code` — in code (comments and
 * string literals blanked) of any `Drivers/Levoit/*.groovy` file that is either a library other
 * than LevoitChildBaseLib or a driver that #includes level99.LevoitChildBase. Those reads belong in
 * LevoitChildBaseLib only: `bypassVerdict(resp)` classifies a reply, `httpOk(resp)` adds the
 * reporting. A hand-rolled predicate is how the LV600S / Dual 200S / OasisMist 450S
 * sendModeRequest came to read a refusal carried only in the top-level code as success.
 *
 * Exemption: LevoitCorePurifierLib `checkHttpResponse`, the HTTP-status check of the Core status
 * reads (see BP29 in docs/BUG-PATTERNS.md). A new exemption needs a reason here.
 *
 * Limits: string contents are blanked whole, so a read inside a GString interpolation
 * (`"${resp.data.code}"`) is not seen; and only property access is matched, so a subscript or
 * getter form (`resp.data['code']`, `resp.data.get('code')`) is not seen either.
 */
class BypassReplyPredicateGuardSpec extends Specification {

    static final File DRIVER_DIR = new File("Drivers/Levoit")

    // [file name, method name] pairs whose bodies may read reply status / codes, with the reason.
    static final Map<List<String>, String> EXEMPT_METHODS = [
        ["LevoitCorePurifierLib.groovy", "checkHttpResponse"]:
            "HTTP-status check of the Core getPurifierStatus reads; a missing result is reported separately",
    ]

    static final List<java.util.regex.Pattern> READS = [
        ~/\.\s*status\s*(?:in\b|==|!=|>=|<=|>|<)/,       // resp.status in [...], resp?.status == 200
        ~/\.\s*status\s+as\s+Integer/,                     // resp.status as Integer
        ~/\bdata\s*\??\s*\.\s*code\b/,                    // resp.data.code / resp?.data?.code
        ~/\.\s*result\s*\??\s*\.\s*code\b/,               // resp.data.result.code / result?.code
    ]

    /** Comments and the contents of string literals replaced by spaces; line breaks kept. */
    static String blankCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length())
        int i = 0
        int n = src.length()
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
                out.append(' '); i++
                while (i < n && src.charAt(i) != q) {
                    if (src.charAt(i) == '\\' && i + 1 < n) { out.append("  "); i += 2; continue }
                    out.append(src.charAt(i) == '\n' ? '\n' : ' '); i++
                }
                if (i < n) { out.append(' '); i++ }
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    /** [start, end) character ranges of the named methods' bodies in blanked source. */
    static List<IntRange> methodBodies(String blanked, String methodName) {
        List<IntRange> ranges = []
        def m = (blanked =~ /(?m)^\s*(?:private\s+|public\s+)?(?:def|boolean|Boolean|void|Map|String|Integer|int)\s+${methodName}\s*\(/)
        while (m.find()) {
            int open = blanked.indexOf('{', m.end())
            if (open < 0) continue
            int depth = 0
            int j = open
            for (; j < blanked.length(); j++) {
                char ch = blanked.charAt(j)
                if (ch == '{') depth++
                else if (ch == '}') { depth--; if (depth == 0) break }
            }
            ranges << (m.start()..j)
        }
        return ranges
    }

    /** "line N: text" for each predicate read outside the exempted method bodies. */
    static List<String> findReads(String src, List<String> exemptMethods = []) {
        String blanked = blankCommentsAndStrings(src)
        List<IntRange> exempt = exemptMethods.collectMany { methodBodies(blanked, it) }
        List<String> hits = []
        for (def p : READS) {
            def m = p.matcher(blanked)
            while (m.find()) {
                int at = m.start()
                if (exempt.any { it.contains(at) }) continue
                int line = blanked.substring(0, at).count('\n') + 1
                hits << "line ${line}: ${src.readLines()[line - 1].trim()}"
            }
        }
        return hits.unique().sort()
    }

    /** The files in the class: non-ChildBase libraries and ChildBase-including drivers. */
    static List<File> scannedFiles() {
        (DRIVER_DIR.listFiles() ?: [] as File[]).findAll { File f ->
            if (!f.name.endsWith(".groovy") || f.name == "LevoitChildBaseLib.groovy") return false
            String text = f.getText("UTF-8")
            boolean isLibrary = text =~ /(?m)^\s*library\s*\(/
            boolean includesChildBase = text =~ /(?m)^\s*#include\s+level99\.LevoitChildBase\s*$/
            return isLibrary || includesChildBase
        }.sort { it.name }
    }

    def "every child driver and family library leaves reply success decisions to LevoitChildBase"() {
        given:
        List<File> files = scannedFiles()
        assert files.size() > 20 : "expected the child drivers and libraries under ${DRIVER_DIR} (working dir?)"

        when:
        List<String> found = files.collectMany { File f ->
            List<String> exempt = EXEMPT_METHODS.keySet().findAll { it[0] == f.name }.collect { it[1] }
            findReads(f.getText("UTF-8"), exempt).collect { "${f.name} ${it}" }
        }

        then:
        assert found.isEmpty() :
            "hand-rolled bypass reply predicate(s); use httpOk(resp), or bypassVerdict(resp) to react " +
            "to how a reply failed:\n  " + found.join("\n  ")
    }

    def "every exemption still names a method that exists"() {
        expect:
        EXEMPT_METHODS.each { List<String> key, String reason ->
            assert reason?.trim()
            String text = new File(DRIVER_DIR, key[0]).getText("UTF-8")
            assert !methodBodies(blankCommentsAndStrings(text), key[1]).isEmpty() : "stale exemption ${key}"
        }
    }

    @Unroll
    def "must catch: #label"() {
        expect:
        !findReads(code).isEmpty()

        where:
        label                                  | code
        "the old sendModeRequest predicate"    | 'boolean ok = bodyIsMap && (resp?.status in [200,201,204]) && (innerCode == null || innerCode == 0)'
        "an inner-code read"                   | 'def innerCode = bodyIsMap ? resp.data.result?.code : null'
        "an outer-code read"                   | 'def outer = resp?.data?.code'
        "a status comparison"                  | 'if (resp.status == 200) ok = true'
        "a status cast"                        | 'def st = resp?.status as Integer'
        "a spaced safe-navigation chain"       | 'x = resp ?. data ?. result ?. code'
    }

    @Unroll
    def "must not catch: #label"() {
        expect:
        findReads(code).isEmpty()

        where:
        label                                  | code
        "the shared success check"             | 'if (httpOk(resp)) { done() }'
        "the shared classifier"                | 'if (bypassVerdict(resp).kind == "inner") retry()'
        "a verdict field"                      | 'def innerCode = verdict.inner'
        "a line comment"                       | '// resp?.data?.result?.code would throw on a String body'
        "a block comment"                      | '/* resp.status in [200] */ ok()'
        "a string literal"                     | 'logDebug "resp.status == 200 and result.code"'
        "a timer id read"                      | 'def tid = (resp?.data instanceof Map) ? resp.data.result?.id : null'
        "a status passed through"              | 'result.httpStatus = v.status'
    }

    def "an exempted method body is skipped, the rest of the file is not"() {
        given:
        String src = '''
def checkHttpResponse(action, resp) {
    if (resp.status == 200) return true
}
def other(resp) {
    if (resp.status == 200) return true
}
'''

        expect:
        findReads(src, ["checkHttpResponse"]) == ["line 6: if (resp.status == 200) return true"]
    }
}
