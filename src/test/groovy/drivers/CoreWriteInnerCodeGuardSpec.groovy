package drivers

import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/**
 * CoreWriteInnerCodeGuardSpec — static source guard: a child cloud WRITE must decide success from
 * httpOk() (which checks VeSync's outer and inner result codes), never from the HTTP status, and
 * must commit state / events only once httpOk has decided. (Named for the Core line, where it
 * started; it now covers every child driver.)
 *
 * Bug class: VeSync refuses a change with HTTP 200 + a non-zero result code. A write that decided
 * success from the HTTP status (checkHttpResponse, or a resp.status comparison) committed state,
 * emitted events and logged success for a change the device never took.
 *
 * Scope (membership-based, see scopeFiles()): every Drivers/Levoit driver that #includes
 * level99.LevoitChildBase (every child cloud driver, plus the virtual test parent), and every
 * library those drivers include, except the infrastructure libraries LevoitChildBase and
 * LevoitDiagnostics (they implement hubBypass / httpOk; they make no writes). bypassVerdict()
 * (ChildBase's outer + inner code classifier, used by diagnostic probes) counts as a decider
 * beside httpOk for V2 / V7, and a `.status` read on a bypassVerdict result is not a V5 read.
 *
 * Each file is scanned with comments AND string-literal contents blanked (offsets preserved), so
 * text inside a comment or a log string never counts. The payload method name for V1 is read from
 * the comment-blanked text at the same offsets. Method bodies are found by a definition regex
 * (modifiers, primitive / capitalised / generic return types) plus brace matching. Violations:
 *
 *   V0  a hubBypass( call that is not inside any parsed method body (the guard must see every
 *       write; an unrecognised definition shape would otherwise hide one).
 *   V1  a parent.sendBypassRequest( call whose payload method is not a status read (READ_METHODS):
 *       a write that bypasses hubBypass + httpOk.
 *   V2  a method that calls hubBypass( where httpOk( never appears in a deciding position
 *       (directly after `if (` / `return` / `=`, optionally negated).
 *   V3  a method that calls hubBypass( and also calls checkHttpResponse(.
 *   V5  a method that calls hubBypass( and reads `<receiver>.status` / `<receiver>?.status` in
 *       code, for any receiver other than state / device / settings / location (e.g.
 *       `httpOk(resp) || resp.status == 200`, or httpOk followed by a status check).
 *   V6  a method that calls hubBypass( and has a literal `return true`, after its first hubBypass(
 *       call, outside httpOk's success branch (a `return true` before the first write is a C3 /
 *       dedup short-circuit, not a write decision). A success branch is (see returnTrueGated):
 *         - the body of an `if` (at any nesting depth) whose whole condition is `httpOk(<id>)` or a
 *           variable assigned from httpOk, optionally followed by `&& ...` (a condition containing
 *           `||` never gates);
 *         - the code after the END of an early exit at the TOP LEVEL of the method body (brace
 *           depth 0 relative to the body), where an early exit is either
 *             an `if (!httpOk(<id>))` / `if (!v)` block whose condition is exactly that, or
 *             the `else` block attached to a top-level `if (httpOk(<id>))` / `if (v)`,
 *           and its last top-level statement is an unconditional `return` / `throw`. A nested early
 *           exit (inside another `if`, a loop or a closure) does not gate the code after it.
 *       An unbraced if body may start on the next line.
 *   V7  a hubBypass( call whose result is not assigned (`<var> = hubBypass(`; the assignment may
 *       end the previous non-blank line, `<var> =` then hubBypass( on the next line), or whose
 *       variable is not decided by httpOk(<var>) in a V2 position before it is next reassigned:
 *       a second, discarded or unchecked write in a method that also has a checked one.
 *   V4  a statement-position call to a boolean Core write helper (WRITE_HELPERS) — at line start,
 *       or right after `;`, `{`, `}`, `else`, `)` (a single-statement if/while body) or `->` — i.e.
 *       its success result is discarded. A line start does not count when the previous non-blank
 *       line ends in a continuation token (CONTINUATION_TAILS: an operator, `(`, `,`, `=`, `?`,
 *       `:`, `[`), except `->`. A closure body `{ handleMode(x) }` counts even when the closure's
 *       value is used; write the use explicitly instead.
 *   V8  a scanned file containing a triple-quoted string (`"""` or `'''`) anywhere, comments
 *       included. The blanker handles single- and double-quoted strings only, so it refuses to
 *       scan such a file rather than risk mis-blanking it silently.
 *   V9  a method that calls hubBypass( and ORs httpOk(...) with another test, in an `if`
 *       condition, a `return` or an assignment (`if (httpOk(resp) || resp?.data?.code == 0)`):
 *       the other test can turn a refused write into a success.
 *   V10 a method that calls hubBypass( and commits state or an event — `sendEvent(`, or an
 *       assignment to `state.<key>` / `state[<key>]` — after its first hubBypass( call, outside
 *       every httpOk-decided region: the success branch (as for V6), or the failure branch (a
 *       negated-gate body or the else of a positive gate, at any depth), which httpOk decided
 *       too. Catches a failure branch that reports without returning and then commits, and a
 *       commit gated on the reply (`if (resp)`) instead of the httpOk result.
 *
 * Known limits (each a deliberate trade-off, fixed by rewriting the code shape):
 *   - V10 sees direct commits only; a commit made inside a helper the method calls is not traced.
 *   - V6 / V10 do not check what happens before the first hubBypass( call: a `return true` on a
 *     dedup hit (the method reports success for a write it did not send) is not flagged.
 *   - V6 checks literal `return true` only; a success value carried in a variable
 *     (`r = true; ... return r`) is not traced.
 *   - V7 flags a hubBypass( on the right of a ternary (`def r = c ? hubBypass(..) : x`) as
 *     unassigned; assign it on its own line instead.
 *   - V4 treats a line ending in `i++` / `i--` as a continuation (it ends in `+` / `-`), so a
 *     helper call on the following line is not checked; end such a statement with `;`.
 *
 * Out of scope: what callers of the public setters (setMode/setSpeed) do with their return value
 * (the setters report their own failures); runtime behaviour, which the driver specs cover.
 */
class CoreWriteInnerCodeGuardSpec extends Specification {

    static final List<String> READ_METHODS = ["getPurifierStatus", "getHumidifierStatus",
                                              "getTowerFanStatus", "getFanStatus"]
    static final List<String> WRITE_HELPERS = ["handlePower", "handleSpeed", "handleMode",
                                               "handleAutoMode", "writeAutoPreference"]
    /** Infrastructure libraries: they implement hubBypass / httpOk / logging, they make no writes. */
    static final List<String> INFRA_LIBS = ["LevoitChildBase", "LevoitDiagnostics"]

    /** `#include level99.<X>` names in a file (comment-free, anchored at line start). */
    static List<String> includesOf(File f) {
        def m = blank(f.getText("UTF-8"), false) =~ /(?m)^[ \t]*#include\s+level99\.(\w+)\s*$/
        List<String> out = []
        while (m.find()) out << m.group(1)
        return out
    }

    /**
     * The scanned set: every driver that #includes level99.LevoitChildBase (the child-write
     * infrastructure, so every child cloud driver), plus every library those drivers include,
     * minus the infrastructure libraries themselves. Membership-based, so a new driver or family
     * library is covered without editing this list.
     */
    static List<File> scopeFiles() {
        File dir = new File("Drivers/Levoit")
        List<File> drivers = dir.listFiles().findAll { it.name.endsWith(".groovy") && "LevoitChildBase" in includesOf(it) }
        Set<String> libs = (drivers.collectMany { includesOf(it) } as Set) - INFRA_LIBS
        List<File> libFiles = libs.collect { new File(dir, "${it}Lib.groovy") }.findAll { it.exists() }
        return (drivers + libFiles).sort { it.name }
    }

    @Shared List<File> scopedFiles = scopeFiles()

    // ---------------------------------------------------------------------------------------
    // Predicate implementation
    // ---------------------------------------------------------------------------------------

    /**
     * Blank comments (always) and, when blankStrings, string-literal contents (quotes kept).
     * Offsets and newlines are preserved so positions map between the two blanked versions.
     */
    static String blank(String src, boolean blankStrings) {
        StringBuilder out = new StringBuilder(src)
        int i = 0, n = src.length()
        Character quote = null
        while (i < n) {
            char c = src.charAt(i)
            if (quote != null) {
                if (c == '\\' as char) {
                    if (blankStrings) {
                        out.setCharAt(i, ' ' as char)
                        if (i + 1 < n && src.charAt(i + 1) != '\n' as char) out.setCharAt(i + 1, ' ' as char)
                    }
                    i += 2; continue
                }
                if (c == quote) { quote = null; i++; continue }
                if (blankStrings && c != '\n' as char) out.setCharAt(i, ' ' as char)
                i++; continue
            }
            if (c == '"' as char || c == '\'' as char) { quote = c; i++; continue }
            if (c == '/' as char && i + 1 < n && src.charAt(i + 1) == '/' as char) {
                while (i < n && src.charAt(i) != '\n' as char) { out.setCharAt(i, ' ' as char); i++ }
                continue
            }
            if (c == '/' as char && i + 1 < n && src.charAt(i + 1) == '*' as char) {
                while (i < n && !(src.charAt(i) == '*' as char && i + 1 < n && src.charAt(i + 1) == '/' as char)) {
                    if (src.charAt(i) != '\n' as char) out.setCharAt(i, ' ' as char)
                    i++
                }
                if (i < n) { out.setCharAt(i, ' ' as char); out.setCharAt(i + 1, ' ' as char); i += 2 }
                continue
            }
            i++
        }
        return out.toString()
    }

    /** Index of the bracket closing the one at `open` (same bracket kind), or -1. */
    static int matching(String s, int open) {
        char o = s.charAt(open)
        char cl = (o == '(' as char) ? ')' as char : '}' as char
        int depth = 0
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i)
            if (c == o) depth++
            else if (c == cl) { depth--; if (depth == 0) return i }
        }
        return -1
    }

    static final String METHOD_DEF = /(?m)^[ \t]*(?:(?:private|public|protected|static|final|synchronized|abstract)\s+)*/ +
            /(?:def|void|boolean|int|long|double|float|short|byte|char|[A-Z]\w*(?:\s*<[^<>()=;]*(?:<[^<>()=;]*>[^<>()=;]*)*>)?(?:\[\])?)/ +
            /\s+(\w+)\s*\(/

    /** [name, bodyStart, bodyEnd(inclusive)] for every method definition in the blanked source. */
    static List<List> methods(String s) {
        def result = []
        def m = s =~ METHOD_DEF
        while (m.find()) {
            int paren = m.end() - 1
            int pclose = matching(s, paren)
            if (pclose < 0) continue
            int j = pclose + 1
            while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++
            if (j >= s.length() || s.charAt(j) != '{' as char) continue
            int bclose = matching(s, j)
            if (bclose < 0) continue
            result << [m.group(1), j, bclose]
        }
        return result
    }

    static int lineOf(String s, int idx) { s.substring(0, idx).count('\n') + 1 }

    /**
     * The body of the `if` whose condition closes at `close`: [start, end] inclusive. The body
     * starts after spaces/tabs and at most one newline (an unbraced body on the next line); it is
     * the braced block, or the single statement up to `;` or end of line. Null if unparseable.
     */
    static List<Integer> ifBody(String body, int close) {
        int j = close + 1
        boolean nl = false
        while (j < body.length()) {
            char ch = body.charAt(j)
            if (ch == ' ' as char || ch == '\t' as char || ch == '\r' as char) { j++; continue }
            if (ch == '\n' as char && !nl) { nl = true; j++; continue }
            break
        }
        if (j >= body.length()) return null
        if (body.charAt(j) == '{' as char) {
            int end = matching(body, j)
            return end < 0 ? null : [j, end]
        }
        int semi = body.indexOf(';', j), eol = body.indexOf('\n', j)
        int end = [semi, eol, body.length() - 1].findAll { it >= 0 }.min()
        return [j, end]
    }

    /** True when the block's last top-level statement is an unconditional `return` / `throw`. */
    static boolean endsInExit(String block) {
        String b = block.trim()
        if (b.startsWith("{") && b.endsWith("}")) b = b.substring(1, b.length() - 1)
        List<String> stmts = b.split(/[;\n]/)*.trim().findAll { it }
        return stmts && (stmts[-1] ==~ /(?:return|throw)\b.*/)
    }

    /** Brace depth at `at`, relative to a method body that starts with its own `{` (top level = 1). */
    static int depthAt(String body, int at) {
        int d = 0
        for (int i = 0; i < at; i++) {
            char ch = body.charAt(i)
            if (ch == '{' as char) d++
            else if (ch == '}' as char) d--
        }
        return d
    }

    /** The `else` block directly after index `after` (an if body's end), or null if there is none. */
    static List<Integer> elseBody(String body, int after) {
        def m = body.substring(after + 1) =~ /^\s*else\b/
        if (!m.find()) return null
        int elseEnd = after + 1 + m.end()
        // ifBody expects the index of a closing paren; elseEnd - 1 is the last char of `else`.
        return ifBody(body, elseEnd - 1)
    }

    /**
     * V6 predicate. Every literal `return true` in the (blanked) body must lie in httpOk's success
     * branch, which is one of:
     *   - the body of an `if` (any depth) whose whole condition is `httpOk(<id>)` or `v` (v assigned
     *     from httpOk), optionally followed by `&& ...`; a condition containing `||` never gates;
     *   - after the END of a top-level early exit: an `if (!httpOk(<id>))` / `if (!v)` block whose
     *     condition is exactly that, or the `else` block of a top-level positive gate, whose last
     *     top-level statement is an unconditional `return` / `throw`.
     * Returns false when some `return true` lies outside every success branch. A success value
     * carried in a variable (`r = true; ... return r`) is not traced.
     */
    static boolean returnTrueGated(String body) {
        Map<String, List<List<Integer>>> r = httpOkRegions(body)
        def first = body =~ /\bhubBypass\s*\(/
        int from = first.find() ? first.start() : 0
        def rt = body =~ /\breturn\s+true\b/
        while (rt.find()) {
            if (rt.start() < from) continue   // a pre-write short-circuit (C3 gate, dedup) is not a write decision
            if (!inSuccess(r, rt.start())) return false
        }
        return true
    }

    /**
     * The httpOk-decided regions of a (blanked) method body:
     *   pos   — bodies of `if` gates whose whole condition is httpOk(<id>) / a variable assigned from
     *           it, optionally `&& ...` (a condition with `||` never gates), at any depth;
     *   exit  — top-level early exits (an `if (!gate)` block, or the else of a top-level positive
     *           gate) whose last top-level statement is an unconditional return / throw: the code
     *           after their end runs only on success;
     *   fail  — every negated-gate body and every else of a positive gate, at any depth: the
     *           failure branch, which httpOk also decided.
     */
    static Map<String, List<List<Integer>>> httpOkRegions(String body) {
        List<String> vars = []
        def asg = body =~ /\b(\w+)\s*=\s*httpOk\s*\(/
        while (asg.find()) vars << asg.group(1)
        String gate = vars ? /(?:httpOk\s*\(\s*\w+\s*\)|(?:${vars.join('|')})\b)/ : /httpOk\s*\(\s*\w+\s*\)/
        List<List<Integer>> pos = [], neg = [], fail = []
        def iff = body =~ /\bif\s*\(/
        while (iff.find()) {
            int open = iff.end() - 1
            int close = matching(body, open)
            if (close < 0) continue
            String cond = body.substring(open + 1, close).trim()
            if (cond.contains("||")) continue
            boolean isPos = cond ==~ /(?s)${gate}\s*(?:&&.*)?/
            boolean isNeg = cond ==~ /!\s*${gate}/
            if (!isPos && !isNeg) continue
            List<Integer> range = ifBody(body, close)
            if (range == null) continue
            boolean topLevel = depthAt(body, iff.start()) == 1
            if (isPos) {
                pos << range
                List<Integer> els = elseBody(body, range[1])
                if (els != null) {
                    fail << els
                    if (topLevel && endsInExit(body.substring(els[0], els[1] + 1))) neg << els
                }
            } else {
                fail << range
                if (topLevel && endsInExit(body.substring(range[0], range[1] + 1))) neg << range
            }
        }
        return [pos: pos, exit: neg, fail: fail]
    }

    /** True when `at` lies in a success branch: a positive gate body, or after a top-level early exit. */
    static boolean inSuccess(Map<String, List<List<Integer>>> r, int at) {
        r.pos.any { at >= it[0] && at <= it[1] } || r.exit.any { at > it[1] }
    }

    /** A state / event commit: `sendEvent(` (any receiver) or an assignment to a `state` key. */
    static final String COMMIT = /\bsendEvent\s*\(|\bstate\s*\??\.\s*\w+\s*(?:[-+*\/]?=)(?!=)|\bstate\s*\[[^\]]*\]\s*=(?!=)/

    /**
     * V10 predicate: positions of state / event commits that follow the method's first hubBypass(
     * call and lie outside every httpOk-decided region (success branch, or the failure branch,
     * which httpOk decided too). Commits before the first write are not write results.
     */
    static List<Integer> ungatedCommits(String body) {
        def first = body =~ /\bhubBypass\s*\(/
        if (!first.find()) return []
        int from = first.start()
        Map<String, List<List<Integer>>> r = httpOkRegions(body)
        List<Integer> out = []
        def cm = body =~ COMMIT
        while (cm.find()) {
            int at = cm.start()
            if (at < from) continue
            if (inSuccess(r, at) || r.fail.any { at >= it[0] && at <= it[1] }) continue
            out << at
        }
        return out
    }

    /** True when `text` calls httpOk( without a `!` directly in front (a success test). */
    static boolean hasPositiveHttpOk(String text) {
        def m = text =~ /\bhttpOk\s*\(/
        while (m.find()) {
            if (!text.substring(0, m.start()).replaceAll(/\s+$/, "").endsWith("!")) return true
        }
        return false
    }

    /**
     * V9 predicate: an `if` condition, `return` or assignment that ORs a non-negated httpOk(...)
     * with another test. `!httpOk(resp) || x` only adds failure conditions, so it is not flagged.
     */
    static List<Integer> httpOkOrs(String body) {
        List<Integer> out = []
        def iff = body =~ /\bif\s*\(/
        while (iff.find()) {
            int open = iff.end() - 1
            int close = matching(body, open)
            if (close < 0) continue
            String cond = body.substring(open + 1, close)
            if (hasPositiveHttpOk(cond) && cond.contains("||")) out << iff.start()
        }
        def stmt = body =~ /(?m)(?:\breturn\b|(?<![=!<>])=(?!=))[^;\n]*\bhttpOk\s*\([^;\n]*/
        while (stmt.find()) {
            if (stmt.group().contains("||") && hasPositiveHttpOk(stmt.group())) out << stmt.start()
        }
        return out
    }

    /**
     * The inner-code-aware deciders: httpOk (writes and status reads) and bypassVerdict (the
     * ChildBase classifier diagnostic probes use, which reads the outer and inner codes too).
     */
    static final String DECIDER = /(?:httpOk|bypassVerdict)/

    /** Deciding-position use of a DECIDER on the given variable (V2 positions). */
    static String decidingHttpOk(String v) { /(?:\bif\s*\(\s*|\breturn\s+|=\s*)!?\s*${DECIDER}\s*\(\s*${v}\s*\)/ }

    /**
     * V7 predicate: names of the problems with hubBypass results in the body. Each hubBypass( call
     * must be the right-hand side of `<var> = hubBypass(`, and a deciding httpOk(<var>) must follow
     * it before <var> is assigned again. Returns a list of problem strings (empty when clean).
     */
    static List<String> hubBypassResultProblems(String body) {
        List<String> problems = []
        def hb = body =~ /\bhubBypass\s*\(/
        while (hb.find()) {
            int at = hb.start()
            int lineStart = body.lastIndexOf('\n', at) + 1
            String pre = body.substring(lineStart, at)
            if (pre.trim().isEmpty()) {
                // `<var> =` may end the previous non-blank line (multi-line assignment).
                String prev = body.substring(0, lineStart).replaceAll(/\s+$/, "")
                pre = prev.substring(prev.lastIndexOf('\n') + 1)
            }
            def lhs = pre =~ /(?<![=!<>])\b(\w+)\s*=\s*$/
            if (!lhs.find()) {
                problems << "hubBypass result discarded (line ${lineOf(body, at)} of the method)"
                continue
            }
            String v = lhs.group(1)
            def nextAsg = body.substring(hb.end()) =~ /\b${v}\s*=(?!=)/
            int limit = nextAsg.find() ? hb.end() + nextAsg.start() : body.length()
            if (!(body.substring(hb.end(), limit) =~ decidingHttpOk(v)))
                problems << "hubBypass result '${v}' never decided by httpOk(${v})"
        }
        return problems
    }

    /** A `.status` read on a reply-like receiver (`resp.status`, `r?.status`); not state/device/settings/location. */
    static final String STATUS_READ = /\b(?!(?:state|device|settings|location)\b)(\w+)\s*\??\.\s*status\b/

    /**
     * V5 predicate: `.status` reads on a reply-like receiver, other than a variable assigned from
     * bypassVerdict(...) (its map carries the HTTP status as one field beside the outer and inner
     * codes; reading it is not an HTTP-status decision).
     */
    static boolean statusReads(String body) {
        Set<String> verdicts = [] as Set
        def vm = body =~ /\b(\w+)\s*=\s*bypassVerdict\s*\(/
        while (vm.find()) verdicts << vm.group(1)
        def m = body =~ STATUS_READ
        while (m.find()) {
            if (!(m.group(1) in verdicts)) return true
        }
        return false
    }

    /** Violation strings for one file's source; empty when the file honours the contract. */
    static List<String> violations(String fileName, String raw) {
        // V8: the blanker only understands single- and double-quoted strings. Refuse a file with a
        // triple-quoted string (checked on the raw text, comments included) instead of scanning it.
        if (raw.contains('"""') || raw.contains("'''"))
            return ["${fileName} V8 triple-quoted string present; the guard's blanker cannot scan it safely".toString()]
        String c = blank(raw, false)   // comments blanked; strings intact (payload method names)
        String s = blank(raw, true)    // comments and string contents blanked
        List<String> out = []
        List<List> ms = methods(s)

        // V0: every hubBypass( call lies inside a parsed method body.
        def hb = s =~ /\bhubBypass\s*\(/
        while (hb.find()) {
            int at = hb.start()
            if (!ms.any { at > (it[1] as int) && at < (it[2] as int) })
                out << "${fileName}:${lineOf(s, at)} V0 hubBypass call outside any method body the guard parses"
        }

        // V1: direct sendBypassRequest whose payload method is not a status read.
        def call = s =~ /\bsendBypassRequest\s*\(/
        while (call.find()) {
            // A parent that DEFINES sendBypassRequest (the virtual test parent) serves writes; its
            // own definition line is not a call.
            String linePre = s.substring(s.lastIndexOf('\n', call.start()) + 1, call.start())
            if (linePre =~ /^[ \t]*(?:(?:private|public|protected|static|final)\s+)*(?:def\s+)?(?:[A-Z]\w*|def|void|boolean)\s+$/) continue
            int open = call.end() - 1
            int close = matching(s, open)
            String args = close > 0 ? c.substring(open, close + 1) : c.substring(open)
            def mm = args =~ /["']?method["']?\s*:\s*["'](\w+)["']/
            String method = mm.find() ? mm.group(1) : "<unknown>"
            if (!(method in READ_METHODS))
                out << "${fileName}:${lineOf(s, open)} V1 direct sendBypassRequest write '${method}' bypasses hubBypass + httpOk"
        }

        // V2 / V3 / V5: per-method hubBypass discipline.
        ms.each { List mdef ->
            String name = mdef[0]
            String body = s.substring(mdef[1] as int, (mdef[2] as int) + 1)
            if (!(body =~ /\bhubBypass\s*\(/)) return
            if (!(body =~ /(?:\bif\s*\(\s*|\breturn\s+|=\s*)!?\s*${DECIDER}\s*\(/))
                out << "${fileName} V2 ${name}() calls hubBypass but httpOk() never decides the outcome"
            if (body =~ /\bcheckHttpResponse\s*\(/)
                out << "${fileName} V3 ${name}() decides a hubBypass write with checkHttpResponse (HTTP status only)"
            if (statusReads(body))
                out << "${fileName} V5 ${name}() tests .status in a hubBypass write (HTTP status decides, not httpOk)"
            if (!returnTrueGated(body))
                out << "${fileName} V6 ${name}() returns a literal true outside httpOk's success branch"
            hubBypassResultProblems(body).each { String p ->
                out << "${fileName} V7 ${name}(): ${p}"
            }
            httpOkOrs(body).each { int at ->
                out << "${fileName}:${lineOf(s, (mdef[1] as int) + at)} V9 ${name}() ORs httpOk() with another test, so a refused write can still count as success"
            }
            ungatedCommits(body).each { int at ->
                out << "${fileName}:${lineOf(s, (mdef[1] as int) + at)} V10 ${name}() commits state or an event after a write, outside httpOk's success branch"
            }
        }

        // V4: statement-position call to a boolean write helper (result discarded). A line start
        // counts only when the previous non-blank line does not end in a continuation token.
        def bare = s =~ /(?m)(^|[;{}]|\belse\b|\)|->)[ \t]*(${WRITE_HELPERS.join('|')})\s*\(/
        while (bare.find()) {
            if (bare.group(1) == "" && continuesPreviousLine(s, bare.start())) continue
            out << "${fileName}:${lineOf(s, bare.start(2))} V4 bare-statement ${bare.group(2)}(...) discards its success result"
        }
        return out
    }

    static final List<String> CONTINUATION_TAILS = ["&&", "||", "(", ",", "=", "?", ":", "+", "-",
                                                    "*", "/", "<", ">", "!", "&", "|", "["]

    /** True when the last non-blank line before `lineStart` ends in a continuation token. */
    static boolean continuesPreviousLine(String s, int lineStart) {
        String before = s.substring(0, lineStart).replaceAll(/\s+$/, "")
        if (before.endsWith("->")) return false   // a closure arrow starts a statement body
        return before && CONTINUATION_TAILS.any { before.endsWith(it) }
    }

    // ---------------------------------------------------------------------------------------
    // Gate: the real Core sources
    // ---------------------------------------------------------------------------------------

    def "the scanned set is every ChildBase driver and its family libraries (guard is not vacuous)"() {
        expect: "every child cloud driver + every family library"
        scopedFiles*.name.containsAll([
            "LevoitCore200S.groovy", "LevoitCore300S.groovy", "LevoitCore400S.groovy",
            "LevoitCore600S.groovy", "LevoitCore200S Light.groovy",
            "LevoitCorePurifierLib.groovy", "LevoitCoreAQPurifierLib.groovy",
            "LevoitVital100S.groovy", "LevoitVital200S.groovy", "LevoitVitalPurifierLib.groovy",
            "LevoitEverestAir.groovy", "LevoitSproutAir.groovy", "LevoitV2AirLib.groovy",
            "LevoitTowerFan.groovy", "LevoitPedestalFan.groovy", "LevoitFanLib.groovy",
            "LevoitClassic200S.groovy", "LevoitClassic300S.groovy", "LevoitDual200S.groovy",
            "LevoitLV600S.groovy", "LevoitLV600SHubConnect.groovy", "LevoitOasisMist450S.groovy",
            "LevoitOasisMist1000S.groovy", "LevoitSproutHumidifier.groovy",
            "LevoitSuperior6000S.groovy", "LevoitHumidifierLib.groovy", "LevoitGeneric.groovy"])

        and: "the infrastructure libraries and the non-ChildBase parent are out of scope"
        !scopedFiles*.name.any { it in ["LevoitChildBaseLib.groovy", "LevoitDiagnosticsLib.groovy",
                                         "VeSyncIntegration.groovy", "Notification Tile.groovy"] }
    }

    def "the parser sees the Core write helpers (method parsing is not vacuous)"() {
        given:
        String lib = blank(new File("Drivers/Levoit/LevoitCorePurifierLib.groovy").getText("UTF-8"), true)
        String aq  = blank(new File("Drivers/Levoit/LevoitCoreAQPurifierLib.groovy").getText("UTF-8"), true)

        expect:
        methods(lib)*.get(0).containsAll(["handlePower", "handleSpeed", "handleMode", "setChildLock", "setTimer"])
        methods(aq)*.get(0).containsAll(["writeAutoPreference", "handleAutoMode", "setAutoMode"])
    }

    @Unroll
    def "#name: every child write is decided by httpOk, not the HTTP status"() {
        expect:
        violations(name, file.getText("UTF-8")) == []

        where:
        file << scopedFiles
        name = file.name
    }

    // ---------------------------------------------------------------------------------------
    // Fixtures: must-catch
    // ---------------------------------------------------------------------------------------

    def "must-catch V1: the verbatim pre-fix handleMode (sendBypassRequest write + checkHttpResponse)"() {
        given:
        String src = '''
def handleMode(mode) {

    def result = false

    parent.sendBypassRequest(device, [
                data: [ "mode": mode ],
                "method": "setPurifierMode",
                "source": "APP"
            ]) { resp ->
			if (checkHttpResponse("handleMode", resp))
			{
                logDebug "Set mode"
				result = true
			}
		}
    return result
}
'''
        expect:
        violations("fixture", src).any { it.contains("V1") && it.contains("setPurifierMode") }
    }

    def "must-catch V1: the pre-fix Core 200S Light setNightLight write (unquoted method key)"() {
        given:
        String src = '''
def setNightLight(mode) {
    def result = false
    parent.sendBypassRequest(device, [data:[night_light:m], method:"setNightLight"]) { resp ->
        if (checkHttpResponse("setNightLight", resp)) { result = true }
    }
    return result
}
'''
        expect:
        violations("fixture", src).any { it.contains("V1") && it.contains("setNightLight") }
    }

    def "must-catch V2: a hubBypass write that never consults httpOk"() {
        given:
        String src = '''
def handleSpeed(speed) {
    def resp = hubBypass("setLevel", [level: 2, id: 0, type: "wind"], "handleSpeed")
    return true
}
'''
        expect:
        violations("fixture", src).any { it.contains("V2") && it.contains("handleSpeed") }
    }

    def "must-catch V2: httpOk called as a bare statement, its result ignored"() {
        given:
        String src = '''
def handleSpeed(speed) {
    def resp = hubBypass("setLevel", [level: 2, id: 0, type: "wind"], "handleSpeed")
    httpOk(resp)
    return true
}
'''
        expect:
        violations("fixture", src).any { it.contains("V2") && it.contains("handleSpeed") }
    }

    def "must-catch V5: httpOk called, then the outcome decided by resp.status"() {
        given:
        String src = '''
def handleSpeed(speed) {
    def resp = hubBypass("setLevel", [level: 2, id: 0, type: "wind"], "handleSpeed")
    boolean ok = httpOk(resp)
    if (resp.status == 200) return true
    return false
}
'''
        expect:
        violations("fixture", src).any { it.contains("V5") && it.contains("handleSpeed") }
    }

    def "must-catch V5: httpOk(resp) || resp.status == 200"() {
        given:
        String src = '''
def handleMode(mode) {
    def resp = hubBypass("setPurifierMode", [mode: mode], "handleMode")
    if (httpOk(resp) || resp?.status == 200) return true
    return false
}
'''
        expect:
        violations("fixture", src).any { it.contains("V5") && it.contains("handleMode") }
    }

    def "must-catch V3: a hubBypass write decided by checkHttpResponse"() {
        given: "no httpOk at all, so V3 fires on its own (V2 fires too)"
        String src = '''
def handlePower(on) {
    def resp = hubBypass("setSwitch", [enabled: on, id: 0], "handlePower")
    if (checkHttpResponse("handlePower", resp)) return true
    return false
}
'''
        expect:
        violations("fixture", src).any { it.contains("V3") && it.contains("handlePower") }
    }

    def "must-catch V4: a bare-statement call to a write helper (#helper) discards its result"() {
        given:
        String src = """
def setLevel(value) {
    ensureSwitchOn(); ${helper}("manual")
    device.sendEvent(name: "level", value: value)
}
def other() {
    ${helper}("low")
}
"""
        expect:
        violations("fixture", src).count { it.contains("V4") && it.contains(helper) } == 2

        where:
        helper << WRITE_HELPERS
    }

    def "must-catch V6: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V6") && it.contains("handleSpeed") }

        where:
        shape                                             | src
        "httpOk branch only logs; return true after it"   | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) { logDebug "ok" }; return true\n}\n'
        "return true in the else of if (httpOk)"          | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) { return false } else { return true }\n}\n'
        "return true inside the if (!httpOk) block"       | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(resp)) { return true }\n    return false\n}\n'
        "assigned var, return true outside if (ok)"       | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    boolean ok = httpOk(resp)\n    if (ok) logDebug "ok"\n    return true\n}\n'
    }

    def "must-not-catch V6: #shape"() {
        expect:
        violations("fixture", src) == []

        where:
        shape                                       | src
        "return true inside if (httpOk) block"      | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) {\n        logDebug "ok"\n        return true\n    }\n    return false\n}\n'
        "single-statement if (httpOk) return true"  | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) return true\n    return false\n}\n'
        "negated early exit, then return true"      | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(resp)) { reportWriteError("x", [method:"m"]); return false }\n    return true\n}\n'
        "assigned var gates return true"            | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    boolean ok = httpOk(resp)\n    if (ok) { return true }\n    return false\n}\n'
        "(c) unbraced if (httpOk) body on next line"| 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp))\n        return true\n    return false\n}\n'
        "negated early exit ending in throw"        | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(resp)) {\n        reportWriteError("x", [method:"m"])\n        throw new IllegalStateException("x")\n    }\n    return true\n}\n'
        "positive gate with && conjunct"            | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp) && s) { return true }\n    return false\n}\n'
    }

    def "must-catch V6 early-exit/||/order: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V6") && it.contains("handleSpeed") }

        where:
        shape                                                   | src
        "negated block that does not exit, then return true"    | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(resp)) { logDebug "failed" }; return true\n}\n'
        "(a) condition with || does not gate"                   | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp) || s) { return true }\n    return false\n}\n'
        "(b) return true before the negated early exit"         | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (s) return true\n    if (!httpOk(resp)) return false\n    return true\n}\n'
        "negated block whose exit is conditional"               | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(resp)) {\n        if (s) return false\n    }\n    return true\n}\n'
    }

    def "must-catch V6 nesting/else: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V6") && it.contains("handleSpeed") }

        where:
        shape                                                   | src
        "negated early exit nested in another if"               | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (s) { if (!httpOk(resp)) return false }; return true\n}\n'
        "negated early exit inside a closure"                   | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    [1].each { if (!httpOk(resp)) return false }\n    return true\n}\n'
        "else of if (httpOk) that does not exit"                | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) { logDebug "ok" } else { reportWriteError("x", [method:"m"]) }; return true\n}\n'
        "else exit of a NESTED if (httpOk)"                     | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (s) { if (httpOk(resp)) { logDebug "ok" } else { return false } }\n    return true\n}\n'
    }

    def "must-not-catch V6 nesting/else: #shape"() {
        expect:
        violations("fixture", src) == []

        where:
        shape                                                   | src
        "else of top-level if (httpOk) ends in return"          | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) { logDebug "ok" } else { reportWriteError("x", [method:"m"]); return false }; return true\n}\n'
        "unbraced else return false"                            | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(resp)) logDebug "ok"\n    else return false\n    return true\n}\n'
        "positive gate nested in another if"                    | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    if (s) { if (httpOk(resp)) return true }\n    return false\n}\n'
    }

    def "must-not-catch V7: assignment split across lines (`def resp =` then hubBypass on the next line)"() {
        given:
        String src = '''
def handleSpeed(s) {
    def resp =
        hubBypass("setLevel", [level: 1], "t")
    if (httpOk(resp)) return true
    return false
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-catch V7: a hubBypass on the line after a comparison operator is not an assignment"() {
        given:
        String src = '''
def handleSpeed(s) {
    def resp = hubBypass("setLevel", [level: 1], "t")
    boolean same = s ==
        hubBypass("setPurifierMode", [mode: "manual"], "t2")
    if (httpOk(resp)) return true
    return false
}
'''
        expect:
        violations("fixture", src).any { it.contains("V7") && it.contains("discarded") }
    }

    def "must-catch V8: a scanned file with a #quotes triple-quoted string is refused"() {
        expect:
        violations("fixture", src).any { it.contains("V8") }

        where:
        quotes   | src
        'double' | 'def f() {\n    String t = """multi\nline"""\n}\n'
        'single' | "def f() {\n    String t = '''multi\nline'''\n}\n"
        'comment'| '// example: """ inside a comment\ndef f() { return 1 }\n'
    }

    def "must-catch V7: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V7") && it.contains("handleSpeed") }

        where:
        shape                                                   | src
        "second write discarded (bare hubBypass statement)"     | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    hubBypass("setPurifierMode", [mode: "manual"], "t2")\n    if (httpOk(resp)) return true\n    return false\n}\n'
        "second write assigned but never checked"               | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    def r2 = hubBypass("setPurifierMode", [mode: "manual"], "t2")\n    if (httpOk(resp)) return true\n    return false\n}\n'
        "same variable reassigned before its first check"       | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    resp = hubBypass("setPurifierMode", [mode: "manual"], "t2")\n    if (httpOk(resp)) return true\n    return false\n}\n'
        "result used only in a non-deciding call"               | 'def handleSpeed(s) {\n    def resp = hubBypass("setLevel", [level: 1], "t")\n    logDebug(resp)\n    return httpOk(other)\n}\n'
    }

    def "must-not-catch V7: two writes, each decided by httpOk on its own variable"() {
        given:
        String src = '''
def handleSpeed(s) {
    def r1 = hubBypass("setPurifierMode", [mode: "manual"], "t1")
    if (!httpOk(r1)) { reportWriteError("Mode write failed", [method:"m"]); return false }
    def r2 = hubBypass("setLevel", [level: 1], "t2")
    boolean ok = httpOk(r2)
    return ok
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch V4: a helper call on a continuation line is part of the expression, not a statement"() {
        given:
        String src = '''
def f(x, list) {
    boolean ok = validate(x) &&
        handleMode(x)
    boolean b = check(x) ||
        handleSpeed("low")
    def args = [
        handlePower(true),
    ]
    def r = x ?
        handleAutoMode(x) :
        writeAutoPreference([type: x], x)
    return ok && b
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-catch V4: a helper call right after a closure arrow at line end is still a statement"() {
        given:
        String src = '''
def f(list) {
    list.each { x ->
        handlePower(true)
    }
}
'''
        expect:
        violations("fixture", src).count { it.contains("V4") && it.contains("handlePower") } == 1
    }

    def "must-catch V4: #shape"() {
        expect:
        violations("fixture", src).count { it.contains("V4") && it.contains(helper) } == 1

        where:
        shape                                   | helper        | src
        "else handleMode(x)"                    | "handleMode"  | 'def f(x) {\n    if (x) { log.debug "a" } else handleMode(x)\n}\n'
        "if (c) handleSpeed(s) (single stmt)"   | "handleSpeed" | 'def f(c, s) {\n    if (c) handleSpeed(s)\n}\n'
        "{ x -> handlePower(true) }"            | "handlePower" | 'def f(list) {\n    list.each { x -> handlePower(true) }\n}\n'
    }

    def "must-catch V0: a hubBypass call in a definition shape the parser does not recognise"() {
        given: "a closure field, not a method — the guard must flag it rather than skip it"
        String src = '''
def writeIt = { mode ->
    def resp = hubBypass("setPurifierMode", [mode: mode], "writeIt")
    return resp.status == 200
}
'''
        expect:
        violations("fixture", src).any { it.contains("V0") }
    }

    // ---------------------------------------------------------------------------------------
    // Fixtures: must-not-catch
    // ---------------------------------------------------------------------------------------

    def "must-not-catch: the fixed handleMode (hubBypass + httpOk + reportWriteError)"() {
        given:
        String src = '''
def handleMode(mode, String failTag = null, Map ctx = null) {
    def resp = hubBypass("setPurifierMode", [ "mode": mode ], "handleMode(${mode})")
    if (httpOk(resp)) {
        logDebug "Set mode"
        return true
    }
    reportWriteError(failTag ?: "Mode write failed: ${mode}", ctx ?: [method:"setMode"])
    return false
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: httpOk deciding via return, assignment and negated if"() {
        given:
        String src = '''
def a(on) {
    def resp = hubBypass("setSwitch", [enabled: on, id: 0], "a")
    return httpOk(resp)
}
private static boolean b(Map data) {
    def resp = hubBypass("setAutoPreference", data, "b")
    boolean ok = httpOk(resp)
    return ok
}
protected Map<String, Object> c(x) {
    def resp = hubBypass("setLevel", [level: x], "c")
    if (!httpOk(resp)) { reportWriteError("Speed write failed", [method:"c"]); return [:] }
    return [ok: true]
}
'''
        expect: "every definition shape is parsed (no V0) and each write is decided by httpOk"
        violations("fixture", src) == []
    }

    def "must-not-catch: a getPurifierStatus status read may keep checkHttpResponse"() {
        given:
        String src = '''
def update() {
    def result = null
    parent.sendBypassRequest(device,  [
                "method": "getPurifierStatus",
                "source": "APP",
                "data": [:]
            ]) { resp ->
			if (checkHttpResponse("update", resp))
			{
                def status = (resp?.data instanceof Map) ? resp.data.result : null
                if (status != null) result = update(status, null)
			}
		}
    return result
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: write shapes that appear only in comments or log strings"() {
        given:
        String src = '''
// parent.sendBypassRequest(device, [method:"setPurifierMode"]) { resp -> checkHttpResponse("x", resp) }
/* parent.sendBypassRequest(device, [method:"setLevel"]) */
def describe() {
    logDebug "writes never call parent.sendBypassRequest(device, [method:'setLevel']) directly"
    logDebug "a failed handleMode(manual) logs; resp.status == 200 is not success; see https://example.invalid/x"
}
def handleSpeed(speed) {
    def resp = hubBypass("setLevel", [level: 1], "handleSpeed: hubBypass(x) then resp.status")
    if (httpOk(resp)) return true
    return false
}
'''
        expect: "comments and string contents are blanked before every check"
        violations("fixture", src) == []
    }

    def "must-not-catch: write helpers whose result is used, and their own definitions"() {
        given:
        String src = '''
def handleMode(mode) {
    def resp = hubBypass("setPurifierMode", [mode: mode], "handleMode")
    return httpOk(resp)
}
def setMode(m) {
    if (handleMode(m)) { state.mode = m }
    boolean ok = handleSpeed("low")
    prefOk = handleAutoMode(m)
    if (!handlePower(true)) return false
    return writeAutoPreference([type: m], m)
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: state.status / device.status / settings.status in a hubBypass write are not reply status reads"() {
        given:
        String src = '''
def handleMode(mode) {
    if (state.status == "busy") return false
    def resp = hubBypass("setPurifierMode", [mode: mode], "handleMode")
    if (httpOk(resp)) {
        device.status
        state?.status = "ok"
        settings.status
        return true
    }
    return false
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: helper results used after else / ) / -> are still uses, not discards"() {
        given:
        String src = '''
def f(x, c, list) {
    if (x) { a = 1 } else if (handleMode(x)) { b = 2 }
    if (c) ok = handleSpeed("low")
    boolean all = list.every { y -> return handlePower(true) }
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: a method with no hubBypass is out of V2/V3/V5 scope"() {
        given:
        String src = '''
def checkHttpResponse(action, resp) {
	if (resp.status == 200) return true
	return false
}
'''
        expect:
        violations("fixture", src) == []
    }

    // ---------------------------------------------------------------------------------------
    // Fleet-wide shapes (the scope widened past the Core line)
    // ---------------------------------------------------------------------------------------

    def "must-catch V2/V5: the v2.11 humidifier sendModeRequest that decided from resp.status (LV600S, Dual 200S, 450S)"() {
        given: "verbatim from LevoitLV600S.groovy at 7e5644a (the Core-only scope never scanned it)"
        String src = '''
private boolean sendModeRequest(String payloadValue, String userMode, boolean isRetry){
    def resp = hubBypass("setHumidityMode", [mode: payloadValue], "setHumidityMode(${payloadValue})")
    boolean bodyIsMap = resp?.data instanceof Map
    def innerCode = bodyIsMap ? resp.data.result?.code : null
    boolean ok = bodyIsMap && (resp?.status in [200,201,204]) && (innerCode == null || innerCode == 0)
    if (ok) {
        state.mode = userMode
        device.sendEvent(name:"mode", value: userMode)
        logInfo "Mode: ${userMode}"
        return true
    } else if (!isRetry) {
        String alternate = (payloadValue == "auto") ? "humidity" : "auto"
        return sendModeRequest(alternate, userMode, true)
    } else {
        reportWriteError("Mode rejected by both payload variants", [method:"setHumidityMode"])
        return false
    }
}
'''
        when:
        List<String> v = violations("fixture", src)

        then:
        v.any { it.contains("V2") && it.contains("sendModeRequest") }
        v.any { it.contains("V5") && it.contains("sendModeRequest") }
    }

    def "must-catch V10 (S4): a failure branch that reports but does not return, then the commit"() {
        given:
        String src = '''
def setDisplay(onOff) {
    def resp = hubBypass("setDisplay", [screenSwitch: 1], "setDisplay")
    if (!httpOk(resp)) { reportWriteFailure("Display write failed", resp, [method:"setDisplay"]) }
    state.display = "on"
    device.sendEvent(name:"displayOn", value:"on")
}
'''
        expect:
        violations("fixture", src).count { it.contains("V10") && it.contains("setDisplay") } == 2
    }

    def "must-catch V9 (S2): httpOk ORed with an inner-code test"() {
        given:
        String src = '''
def setChildLock(onOff) {
    def resp = hubBypass("setChildLock", [childLockSwitch: 1], "setChildLock")
    if (httpOk(resp) || resp?.data?.code == 0) {
        device.sendEvent(name:"childLock", value:"on")
    }
}
'''
        expect:
        violations("fixture", src).any { it.contains("V9") && it.contains("setChildLock") }
    }

    def "must-catch V9: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V9") }

        where:
        shape                         | src
        "return httpOk(r) || x"       | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    return httpOk(r) || x\n}\n'
        "ok = httpOk(r) || x"         | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    boolean ok = httpOk(r) || x\n    if (ok) device.sendEvent(name:"level", value: 1)\n}\n'
    }

    def "must-not-catch V9: #shape (a negated httpOk in an OR only adds failure conditions)"() {
        expect: "no V9 (V6 still judges the return true separately: a condition with || never gates)"
        violations("fixture", src).every { !it.contains("V9") }

        where:
        shape                                  | src
        "if (!httpOk(r) || x) return"          | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(r) || x) { reportWriteError("x", [method:"f"]); return false }\n    return true\n}\n'
        "boolean bad = ! httpOk(r) || x"       | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    boolean bad = ! httpOk(r) || x\n    if (!httpOk(r)) return false\n    return true\n}\n'
    }

    def "must-catch V10 (S1): ok = httpOk(resp), then a commit gated on resp instead of ok"() {
        given:
        String src = '''
def setMistLevel(level) {
    def resp = hubBypass("setVirtualLevel", [levelIdx: 0, virtualLevel: 3, levelType: "mist"], "setMistLevel")
    boolean ok = httpOk(resp)
    if (resp) device.sendEvent(name:"mistLevel", value: 3)
    return ok
}
'''
        expect:
        violations("fixture", src).any { it.contains("V10") && it.contains("setMistLevel") }
    }

    def "must-catch V10: #shape"() {
        expect:
        violations("fixture", src).any { it.contains("V10") }

        where:
        shape                                           | src
        "state assignment after the write, ungated"     | 'def f() {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    state.speed = "low"\n    if (httpOk(r)) logDebug "ok"\n}\n'
        "state[key] commit gated on the reply, not httpOk" | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(r)) logDebug "ok"\n    if (r?.data) state["speed"] = "low"\n}\n'
        "commit after a nested (non-top-level) early exit" | 'def f(x) {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (x) { if (!httpOk(r)) return }\n    device.sendEvent(name:"level", value: 1)\n}\n'
    }

    def "must-not-catch V10: #shape"() {
        expect:
        violations("fixture", src) == []

        where:
        shape                                              | src
        "commit inside if (httpOk)"                        | 'def f() {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (httpOk(r)) { state.speed = "low"; device.sendEvent(name:"speed", value:"low") }\n}\n'
        "commit after a top-level early exit"              | 'def f() {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(r)) { reportWriteFailure("x", r, [method:"f"]); return }\n    state.speed = "low"\n    device.sendEvent(name:"speed", value:"low")\n}\n'
        "commit gated on an ok variable"                   | 'def f() {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    boolean ok = httpOk(r)\n    if (ok) device.sendEvent(name:"speed", value:"low")\n    return ok\n}\n'
        "failure-branch bookkeeping"                       | 'def f() {\n    def r = hubBypass("setSwitch", [powerSwitch: 1], "t")\n    if (httpOk(r)) { device.sendEvent(name:"switch", value:"on") } else { state.remove("x"); state.powerOnPending = false }\n}\n'
        "commits before the write are not write results"   | 'def f() {\n    state.lastSwitchSet = "on"\n    device.sendEvent(name:"info", value:"x")\n    def r = hubBypass("setSwitch", [powerSwitch: 1], "t")\n    return httpOk(r)\n}\n'
        "state.x == comparison is not a commit"            | 'def f() {\n    def r = hubBypass("setLevel", [level: 1], "t")\n    if (!httpOk(r)) return false\n    return state.speed == "low"\n}\n'
    }

    def "must-not-catch V6: a pre-write short-circuit (C3 gate, dedup) returning true is not a write decision"() {
        given:
        String src = '''
def doSetDisplayScreenSwitch(onOff) {
    String canon = canonOnOff(onOff)
    if (device.currentValue("displayOn") == canon) return true
    if (stormDuplicate("display", canon, "setDisplay")) return true
    def resp = hubBypass("setDisplay", [screenSwitch: 1], "setDisplay")
    if (httpOk(resp)) { device.sendEvent(name:"displayOn", value: canon); return true }
    reportWriteFailure("Display write failed", resp, [method:"setDisplay"])
    return false
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch: a diagnostic probe decided by bypassVerdict, reading its status field"() {
        given:
        String src = '''
private Map runProbeMethod(String method){
    def result = [httpStatus: -1]
    def resp = hubBypass(method, [:], "captureDiagnostics/${method}")
    Map v = bypassVerdict(resp)
    result.httpStatus = v.status
    return result
}
'''
        expect:
        violations("fixture", src) == []
    }

    def "must-not-catch V1: a parent's own sendBypassRequest definition is not a call"() {
        given:
        String src = '''
def Boolean sendBypassRequest(equipment, payload, Closure closure) {
    return true
}
'''
        expect:
        violations("fixture", src) == []
    }
}
