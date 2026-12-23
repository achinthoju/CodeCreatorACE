/*
 * SAVE THIS FILE AS:  BarCompare.java   (exact name, .java extension)
 *
 * BarCompare 3.0 - release / folder compare. No window: writes an HTML report.
 *   Compares two folders (or two files), previous vs current: any file type.
 *   IBM App Connect Enterprise (ACE) BAR files are opened completely
 *   (applications, libraries, jars), override .properties files are compared
 *   key by key, and the final deployed values (BAR + properties) are shown.
 *   Every change gets a risk level (High / Medium / Low).
 *
 * Single file, no external libraries. Needs Java 11 or newer (the Java that
 * ships with ACE works).
 *
 * Normal use: run BarCompare.bat. It runs
 *   java BarCompare.java BarCompare.properties
 * and the config file says what to compare:
 *   previousPath=...   currentPath=...   outputPath=...   ignore=...
 * The report opens in your browser when it is ready.
 *
 * Paths can also be given directly (they override the config file):
 *   java BarCompare.java <previousFolder> <currentFolder> [options]
 *   java BarCompare.java <previous.bar> <current.bar> [previous.properties current.properties] [options]
 *   java BarCompare.java <previous.properties> <current.properties> [options]
 *
 * Folder mode compares every file in both folders (sub-folders included).
 * Files are matched by name; a version number in the name may differ
 * (MyService_1.0.3.bar <-> MyService_1.0.4.bar, App_V1.000-PREPROD <-> App_V1.001-PREPROD).
 * In META-INF folders only broker.xml is compared (set metaInfOnlyBrokerXml=false to compare all).
 * BAR / zip / jar files are opened recursively (applications, libraries,
 * shared libraries, jars) and each application is reported separately.
 *
 * Options:
 *   --out <folder>         Where to create the run folder (default: .\BarCompare_Reports)
 *   --no-html              Do not write the HTML report
 *
 * Every run creates its own folder,  <out>\BarCompare_<yyyyMMdd_HHmmss>\, holding
 *   BarCompare_Report.html  (interactive report),  BarCompare_Report.txt  (text
 *   report with unified diffs) and  BarCompare_Summary.csv  (one row per change).
 * Folders created this way are skipped when release folders are scanned.
 *   -w, --ignore-whitespace  Treat lines that differ only in whitespace as equal
 *   --ignore <glob>        Ignore entries matching glob (repeatable), e.g. --ignore "**\/MANIFEST.MF"
 *   --context <n>          Context lines around each change (default 3)
 *   --show-secrets         Do not mask password/secret/token values in output
 *   --strict               Also report build-only changes (timestamps, build metadata)
 *   --expect <file>        Expected-changes list (one pattern per line); others are flagged "Unexpected"
 *   --fail-on-unexpected   Exit code 3 when there are unexpected changes (for pipelines)
 *   --settings <file>      Settings file (default: BarCompare.properties in the current
 *                          folder or in your user folder, if present)
 *
 * Settings file (optional, plain key=value lines):
 *   outputFolder=D:/Reports            ignore=*.log, **\/MANIFEST.MF
 *   ignoreWhitespace=false             noiseFilter=true
 *   secretKeywords=pin, otp            highRiskKeywords=gateway, broker
 *   mediumRiskKeywords=cache           expectedChanges=D:/Release/expected.txt
 *   failOnUnexpected=false             context=3
 *   --quiet                Only print the final result line
 *   --no-open              Do not open the report in the browser
 *   --help
 *
 * Exit codes (command line): 0 = identical, 1 = differences found, 2 = error,
 *                            3 = unexpected changes (only with --fail-on-unexpected).
 *
 * The tool only READS the input files. Nothing is extracted to disk (except a
 * temporary copy of an unusual nested archive, deleted straight away) and
 * nothing is sent over the network.
 */

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.prefs.Preferences;
import java.util.regex.*;
import java.util.stream.*;
import java.util.zip.*;

public class BarCompare {

    static final String VERSION = "3.1";

    // ---------------------------------------------------------------- limits
    static final int MAX_DEPTH = 8;                 // nested archive depth
    static final long MAX_TEXT = 64L << 20;         // keep text entries up to 64 MB for diffing
    static final int MAX_D = 6000;                  // Myers edit-distance cap before approximate diff
    static final int MAX_REPORT_LINES = 6000;       // diff lines per file in HTML report
    static final int MAX_NEW_FILE_LINES = 800;      // lines shown for added / removed text files
    static final int CONSOLE_LIST = 60;             // items listed per section on console
    static final int MAX_SCAN_DEPTH = 12;           // folder depth scanned in folder mode

    static final Pattern ARCH = Pattern.compile("(?i).+\\.(bar|zip|appzip|libzip|shlibzip|policyxzip|jar|war|ear|rar)$");
    static final Pattern BIN_EXT = Pattern.compile("(?i).+\\.(class|png|jpe?g|gif|ico|bmp|dll|so|exe|lib|a|o|pdf|gz|tgz|7z|kdb|jks|p12|pfx|der|cer|crt)$");
    static Pattern SECRET_KEY = Pattern.compile("(?i).*(password|passwd|passphrase|pwd|secret|token|api[_-]?key|credential|private[_-]?key).*");
    static Pattern SECRET_INLINE = Pattern.compile(
            "(?i)((?:password|passwd|passphrase|pwd|secret|token|api[_-]?key|credential|private[_-]?key)[\\w.\\-]{0,40}\\s*[=:]\\s*[\"']?)([^\"'\\s<>,;]+)");
    static final Pattern CFG_PROP = Pattern.compile("\u003cConfigurableProperty\\b([^>]*?)/?>", Pattern.CASE_INSENSITIVE);
    static final Pattern XML_ATTR = Pattern.compile("([\\w:.\\-]+)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')");
    // name  =  stem  [separator][v|ver|version] number(.number)*  [separator suffix]
    // The version must follow a separator or 'v', so "Service1" keeps its digit.
    static final Pattern NAME_VER = Pattern.compile(
            "(?i)^(.+?)(?:(?:[-_. ]+(?:v|ver|version|build|rel|release)?[-_. ]?|[-_. ]?(?:v|ver|version))(\\d+(?:[._-]\\d+)*))?"
            + "(?:[-_. ]+(?:snapshot|release|final|rc\\d*|old|new|prev|previous|curr|current|latest|backup|bkp|copy))?$");

    // risk keywords (settings can add more)
    static final String SECRET_WORDS = "password|passwd|passphrase|pwd|secret|token|api[_-]?key|credential|private[_-]?key";
    static final String HIGH_WORDS = "url|endpoint|host|port|queue|qmgr|queuemanager|topic|channel|security|ssl|tls|cert|keystore|truststore"
            + "|auth|policy|datasource|dsn|jdbc|connection|identity|keyalias|cipher|" + SECRET_WORDS;
    static final String MED_WORDS = "instance|timeout|retry|retries|thread|pool|max|min|limit|size|interval|delay|batch|rate|workload"
            + "|transaction|commit|validat|parser|encoding|ccsid|trace|log|debug";
    static Pattern HIGH_KEY, MED_KEY, HIGH_LINE;
    static final Pattern HIGH_FILE = Pattern.compile("(?i).*(\\.policyxml|broker\\.xml|\\.jks|\\.p12|\\.pfx|\\.kdb|\\.sth|\\.crt|\\.cer|\\.pem)$|.*(security|keystore|truststore|policy).*");
    static final Pattern CODE_FILE = Pattern.compile("(?i).+\\.(esql|msgflow|subflow|cmf|map|xsl|xslt|java|class|js|py|groovy|sql|sh|bat|cmd|ps1|xsd|wsdl|json|yaml|yml|xml|properties|mset|dictionary|descriptor)$");
    static final Pattern LOW_FILE = Pattern.compile("(?i).*(readme[^/]*|\\.txt|\\.md|\\.log|manifest\\.mf|\\.project|\\.classpath|\\.prefs|\\.html?|\\.css|\\.png|\\.jpe?g|\\.gif|\\.ico)$");
    // build noise: values that change on every build
    static final Pattern NOISE_TS = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(Z|[+-]\\d{2}:?\\d{2})?"
            + "|\\b(Mon|Tue|Wed|Thu|Fri|Sat|Sun) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) +\\d{1,2} \\d{2}:\\d{2}:\\d{2} [A-Z+\\-0-9:]+ \\d{4}"
            + "|\\b1[5-9]\\d{11}\\b|\\b\\d{8}[-_.]?\\d{6}\\b");
    static final Pattern NOISE_KEY = Pattern.compile("(?i)^\\s*(Bnd-LastModified|Build-Date|Build-Time|Build-Timestamp|Build-Jdk(-Spec)?|Built-By|Built-Date|Created-By"
            + "|Implementation-Build|Tool|Generated-By|BuildDate|buildTimestamp)\\s*[:=].*$");

    enum St { CHANGED, ADDED, REMOVED, SAME }
    enum Kind { ARCHIVE, PROPS, FILE }

    // ---------------------------------------------------------------- options
    static class Opts {
        List<String> pos = new ArrayList<>();
        String out, txt;
        boolean noHtml, ignoreWs, showSecrets, quiet, gui, strict, failUnexpected, metaOnlyBroker = true, openReport = true, ignoreBlank, ask;
        String cfgPrev, cfgCurr;
        int context = 3;
        String expect, settings, settingsUsed;
        List<String> secretWords = new ArrayList<>(), highWords = new ArrayList<>(), mediumWords = new ArrayList<>();
        List<Pattern> expects = new ArrayList<>();
        List<Pattern> ignores = new ArrayList<>();
        List<String> ignoreGlobs = new ArrayList<>();
        void addIgnore(String g) { g = g.trim(); if (!g.isEmpty()) { ignoreGlobs.add(g); ignores.add(glob(g)); } }
    }
    static Opts O;
    static volatile Consumer<String> OUT = System.out::println;

    // ---------------------------------------------------------------- model
    static class Entry {
        long size, time = -1; byte[] sha; byte[] data; boolean binary, large;
    }
    static class Arch {
        Path path; long size; FileTime mtime; String sha;
        Map<String, Entry> entries = new TreeMap<>();
        Map<String, Long> conts = new TreeMap<>();     // nested archive (application, library...) -> date it was added to the BAR
        List<String> notes = new ArrayList<>();
    }
    static class FileDiff {
        String path; St st; Entry a, b;
        String[] la, lb; Diff diff; boolean wsOnly, noiseOnly, unexp; String note, moved;
        int add, del; char risk = 'L';
    }
    static class KV {
        String key, a, b, srcA, srcB, loc; St st; boolean secret, inA, inB, unexp, conflict; char risk = 'L';
    }
    static class Eff {
        String name; List<KV> kv = new ArrayList<>();
    }
    static class Props {
        Path path; long size; FileTime mtime; String sha;
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        Map<String, Integer> line = new HashMap<>();
        List<String> warnings = new ArrayList<>();
    }
    static class PropPair {
        String name, dispName = "", dispVer = ""; Props a, b; List<KV> diff = new ArrayList<>();
    }
    static class AppSum {
        String name, type, da = "", db = ""; int chg, add, del, same; St st;
    }
    static class Service {
        String name; Kind kind = Kind.ARCHIVE;
        String dir = "", dispName = "", dispVer = "";
        Path prevBar, currBar;
        Arch A, B;
        List<FileDiff> files = new ArrayList<>();
        List<KV> overrides = new ArrayList<>();
        List<PropPair> props = new ArrayList<>();
        List<AppSum> apps = new ArrayList<>();
        List<Eff> effs = new ArrayList<>();
        Map<String, String> ovA = new LinkedHashMap<>(), ovB = new LinkedHashMap<>();
        Map<String, String> ovLoc = new HashMap<>(); Set<String> ovConflict = new HashSet<>();
        char risk = 'L'; int high, unexpected;
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        long millis;
        int count(St s) { int c = 0; for (FileDiff f : files) if (f.st == s) c++; return c; }
        int propChanges() { int c = 0; for (PropPair p : props) for (KV k : p.diff) if (k.st != St.SAME) c++; return c; }
        int ovChanges() { int c = 0; for (KV k : overrides) if (k.st != St.SAME) c++; return c; }
        boolean differs() { return count(St.CHANGED) + count(St.ADDED) + count(St.REMOVED) + propChanges() + ovChanges() > 0 || barOnlyOneSide(); }
        boolean barOnlyOneSide() { return (prevBar == null) != (currBar == null); }
        String type() {
            if (kind == Kind.PROPS) return "Properties";
            if (kind == Kind.FILE) return "File";
            Path p = currBar != null ? currBar : prevBar;
            return p != null && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".bar") ? "BAR" : "Archive";
        }
    }
    static class Result {
        List<Service> services = new ArrayList<>(); Path dir, html, txt, csv, xlsx; int code, high, unexpected; String line;
    }

    // ======================================================================
    public static void main(String[] args) {
        try {
            Opts o = parseArgs(args);
            if (o == null) { usage(); System.exit(2); }
            Result r = execute(o);
            System.exit(r.code);
        } catch (IllegalArgumentException e) {
            System.err.println("ERROR: " + e.getMessage());
            System.err.println("Run with --help for usage.");
            System.exit(2);
        } catch (Throwable e) {
            System.err.println("ERROR: " + e);
            e.printStackTrace();
            System.exit(2);
        }
    }

    /** Runs a full comparison with the given options; used by the command line and the config file. */
    static synchronized Result execute(Opts o) throws Exception {
        O = o;
        long t0 = System.currentTimeMillis();
        loadSettings(o);
        buildPatterns(o);
        loadExpected(o);
        if (o.settingsUsed != null) say("Settings: " + o.settingsUsed);
        if (o.ask && o.pos.isEmpty()) askPaths(o);
        if (o.pos.isEmpty()) {
            if (o.cfgPrev == null || o.cfgCurr == null)
                throw new IllegalArgumentException(o.settingsUsed == null
                        ? "No config file found. Put BarCompare.properties next to BarCompare.java (set previousPath, currentPath, outputPath) or pass the two paths."
                        : "Set previousPath and currentPath in " + o.settingsUsed);
            o.pos.add(o.cfgPrev); o.pos.add(o.cfgCurr);
        }
        say("Previous : " + o.pos.get(0));
        say("Current  : " + o.pos.get(1));
        Result r = new Result();
        r.services = plan(o.pos);
        if (r.services.isEmpty()) throw new IllegalArgumentException("Nothing to compare: no files found.");
        int i = 0;
        for (Service s : r.services) {
            i++;
            if (r.services.size() > 1 && !o.quiet) OUT.accept("Comparing " + i + "/" + r.services.size() + ": " + s.name);
            run(s);
        }
        for (Service s : r.services) { classify(s); r.high += s.high; r.unexpected += s.unexpected; }
        boolean anyDiff = false, anyErr = false;
        for (Service s : r.services) {
            printService(s);
            anyDiff |= s.differs();
            anyErr |= !s.errors.isEmpty();
        }
        // everything this run generates goes into one new folder
        r.dir = runDir(o.out);
        r.txt = r.dir.resolve("BarCompare_Report.txt");
        writeFile(r.txt, text(r.services));
        r.csv = r.dir.resolve("BarCompare_Summary.csv");
        writeFile(r.csv, csv(r.services));
        r.xlsx = r.dir.resolve("BarCompare_Report.xlsx");
        try { writeXlsx(r.xlsx, r.services); } catch (Exception e) { r.xlsx = null; say("Excel report could not be written: " + e); }
        if (!o.noHtml) {
            r.html = r.dir.resolve("BarCompare_Report.html");
            writeFile(r.html, html(r.services));
        }
        say("\nOutput folder: " + r.dir.toAbsolutePath());
        if (r.html != null) say("  " + r.html.getFileName() + "   (open in a browser)");
        say("  " + r.txt.getFileName());
        say("  " + r.csv.getFileName());
        if (r.xlsx != null) say("  " + r.xlsx.getFileName());
        if (o.openReport && r.html != null) openInBrowser(r.html);
        long ms = System.currentTimeMillis() - t0;
        int nd = 0; for (Service s : r.services) if (s.differs()) nd++;
        r.line = "RESULT: " + (anyErr ? "ERROR" : anyDiff ? "DIFFERENCES FOUND" : "IDENTICAL")
                + "  (" + r.services.size() + " item" + (r.services.size() == 1 ? "" : "s") + " compared, "
                + nd + " with differences, " + r.high + " high-risk change" + (r.high == 1 ? "" : "s")
                + (o.expects.isEmpty() ? "" : ", " + r.unexpected + " unexpected") + ", " + ms + " ms)";
        OUT.accept("\n" + r.line);
        r.code = anyErr ? 2 : (o.failUnexpected && r.unexpected > 0) ? 3 : anyDiff ? 1 : 0;
        return r;
    }

    // ---------------------------------------------------------------- settings file
    static void loadSettings(Opts o) throws IOException {
        Path p = null;
        if (o.settings != null) {
            p = Paths.get(o.settings);
            if (!Files.isRegularFile(p)) throw new IllegalArgumentException("Settings file not found: " + o.settings);
        } else {
            for (Path c : new Path[]{Paths.get("BarCompare.properties"), Paths.get(System.getProperty("user.home"), "BarCompare.properties")})
                if (Files.isRegularFile(c)) { p = c; break; }
        }
        if (p == null) return;
        Properties pr = new Properties();
        try (Reader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) { pr.load(r); }
        catch (MalformedInputException e) { try (Reader r = Files.newBufferedReader(p, StandardCharsets.ISO_8859_1)) { pr.load(r); } }
        o.settingsUsed = p.toAbsolutePath().normalize().toString();
        String v;
        if (o.out == null && (v = first(pr, "outputPath", "outputFolder")) != null) o.out = v;
        if ((v = first(pr, "previousPath")) != null) o.cfgPrev = v;
        if ((v = first(pr, "currentPath")) != null) o.cfgCurr = v;
        if ("false".equalsIgnoreCase(String.valueOf(pr.getProperty("metaInfOnlyBrokerXml")).trim())) o.metaOnlyBroker = false;
        if ("false".equalsIgnoreCase(String.valueOf(pr.getProperty("openReport")).trim())) o.openReport = false;
        for (String g : list(pr.getProperty("ignore"))) o.addIgnore(g);
        if (isTrue(pr.getProperty("ignoreWhitespace"))) o.ignoreWs = true;
        if (isTrue(pr.getProperty("ignoreBlankLines"))) o.ignoreBlank = true;
        if ("false".equalsIgnoreCase(String.valueOf(pr.getProperty("noiseFilter")).trim())) o.strict = true;
        if (isTrue(pr.getProperty("failOnUnexpected"))) o.failUnexpected = true;
        if ((v = pr.getProperty("context")) != null) try { o.context = Math.max(0, Integer.parseInt(v.trim())); } catch (NumberFormatException ignore) { }
        if (o.expect == null && (v = pr.getProperty("expectedChanges")) != null && !v.trim().isEmpty()) o.expect = v.trim();
        o.secretWords.addAll(list(pr.getProperty("secretKeywords")));
        o.highWords.addAll(list(pr.getProperty("highRiskKeywords")));
        o.mediumWords.addAll(list(pr.getProperty("mediumRiskKeywords")));
    }
    static String first(Properties pr, String... keys) {
        for (String k : keys) { String v = pr.getProperty(k); if (v != null && !v.trim().isEmpty()) return v.trim().replaceAll("^\"|\"$", ""); }
        return null;
    }
    static List<String> list(String v) {
        List<String> out = new ArrayList<>();
        if (v != null) for (String x : v.split("[,;]")) if (!x.trim().isEmpty()) out.add(x.trim());
        return out;
    }
    static boolean isTrue(String v) { return v != null && (v.trim().equalsIgnoreCase("true") || v.trim().equalsIgnoreCase("yes")); }
    static String words(String base, List<String> extra) {
        StringBuilder b = new StringBuilder(base);
        for (String w : extra) b.append(b.length() == 0 ? "" : "|").append(Pattern.quote(w));
        return b.toString();
    }
    static void buildPatterns(Opts o) {
        String sec = words(SECRET_WORDS, o.secretWords);
        SECRET_KEY = Pattern.compile("(?i).*(" + sec + ").*");
        SECRET_INLINE = Pattern.compile("(?i)((?:" + sec + ")[\\w.\\-]{0,40}\\s*[=:]\\s*[\"']?)([^\"'\\s<>,;]+)");
        HIGH_KEY = Pattern.compile("(?i).*(" + words(words(HIGH_WORDS, o.highWords), o.secretWords) + ").*");
        MED_KEY = Pattern.compile("(?i).*(" + words(MED_WORDS, o.mediumWords) + ").*");
        String extra = words("", o.highWords);
        HIGH_LINE = Pattern.compile("(?i).*(https?://|jdbc:|\\b(url|endpoint|queue|qmgr|queuemanager|host|port|password|passwd|secret|token|credential|keystore|truststore|ssl|tls|security)\\b"
                + (extra.isEmpty() ? "" : "|" + extra) + ").*");
    }

    // ---------------------------------------------------------------- expected changes
    static void loadExpected(Opts o) throws IOException {
        if (o.expect == null) return;
        Path p = Paths.get(o.expect);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("Expected-changes file not found: " + o.expect);
        for (String l : lines(decode(Files.readAllBytes(p)))) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            o.expects.add(glob(t));
        }
    }
    static boolean expected(String item, String what) {
        String w = what == null ? "" : what.replace("!/", "/"), it = item.replace('\\', '/');
        String base = w.contains("/") ? w.substring(w.lastIndexOf('/') + 1) : w;
        for (Pattern g : O.expects)
            if ((!w.isEmpty() && (g.matcher(w).matches() || g.matcher(base).matches() || g.matcher(it + "/" + w).matches())) || (w.isEmpty() && g.matcher(it).matches())) return true;
        return false;
    }

    // ---------------------------------------------------------------- risk + expected classification
    static char maxRisk(char a, char b) { return "LMH".indexOf(a) >= "LMH".indexOf(b) ? a : b; }
    static char fileRisk(FileDiff f) {
        if (f.st == St.SAME) return 'L';
        if (f.moved != null) return 'L';
        String p = f.path.replace("!/", "/"), n = p.substring(p.lastIndexOf('/') + 1);
        if (HIGH_FILE.matcher(n).matches()) return 'H';
        if (f.la != null && f.lb != null && f.diff != null) {
            for (int i = 0; i < f.diff.n; i++) {
                int t = f.diff.t[i];
                String line = t == 1 ? f.la[f.diff.ai[i]] : t == 2 ? f.lb[f.diff.bi[i]] : null;
                if (line != null && HIGH_LINE.matcher(line).matches()) return 'H';
            }
        }
        if (CODE_FILE.matcher(n).matches()) return f.st == St.REMOVED ? 'H' : 'M';
        if (LOW_FILE.matcher(n).matches()) return 'L';
        return 'M';
    }
    static char kvRisk(KV k) {
        if (k.st == St.SAME) return 'L';
        if (k.secret || HIGH_KEY.matcher(k.key).matches() || (k.a != null && HIGH_LINE.matcher(k.a).matches()) || (k.b != null && HIGH_LINE.matcher(k.b).matches())) return 'H';
        if (k.st == St.REMOVED) return 'H';
        return 'M';
    }
    static void classify(Service s) {
        String item = (s.dir.isEmpty() ? "" : s.dir + "/") + (s.dispName.isEmpty() ? s.name : s.dispName);
        List<String> ux = new ArrayList<>();
        char risk = 'L'; int high = 0;
        boolean useExp = !O.expects.isEmpty();
        boolean itemExpected = useExp && expected(item, "");
        List<List<KV>> all = new ArrayList<>();
        all.add(s.overrides); for (PropPair p : s.props) all.add(p.diff); for (Eff e : s.effs) all.add(e.kv);
        boolean ovAllExpected = true;
        for (int i = 0; i < all.size(); i++) for (KV k : all.get(i)) {
            k.risk = kvRisk(k);
            if (k.st == St.SAME) continue;
            risk = maxRisk(risk, k.risk);
            boolean effList = i > s.props.size();   // final values repeat the key changes: count them once
            if (k.risk == 'H' && !effList) high++;
            if (useExp && !itemExpected && !expected(item, k.key)) { k.unexp = true; if (!effList) ux.add(k.key); if (i == 0) ovAllExpected = false; }
        }
        for (FileDiff f : s.files) {
            f.risk = fileRisk(f);
            if (f.st == St.SAME) continue;
            risk = maxRisk(risk, f.risk); if (f.risk == 'H') high++;
            boolean brokerExplained = f.st == St.CHANGED && f.path.toLowerCase(Locale.ROOT).endsWith("broker.xml") && ovAllExpected && s.ovChanges() > 0;
            if (useExp && !itemExpected && !brokerExplained && !expected(item, f.path)) { f.unexp = true; ux.add(f.path.replace("!/", " > ")); }
        }
        if (s.barOnlyOneSide()) { risk = 'H'; high++; if (useExp && !itemExpected) ux.add(0, s.prevBar == null ? "new item" : "removed item"); }
        s.risk = risk; s.high = high; s.unexpected = ux.size();
        if (!ux.isEmpty())
            s.warnings.add(0, ux.size() + " unexpected change(s), not in the expected-changes list: "
                    + String.join(", ", ux.subList(0, Math.min(20, ux.size()))) + (ux.size() > 20 ? ", ..." : ""));
    }

    // ---------------------------------------------------------------- paths pasted from Explorer
    static void askPaths(Opts o) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        System.out.println();
        System.out.println("Paste a folder path (for example from Explorer: right-click > Copy as path),");
        System.out.println("or just press Enter to use the path from the config file.");
        o.cfgPrev = askOne(in, "Previous (left) ", o.cfgPrev);
        o.cfgCurr = askOne(in, "Current (right) ", o.cfgCurr);
        System.out.println();
    }
    static String askOne(BufferedReader in, String label, String def) throws IOException {
        System.out.print("  " + label + (def == null ? "" : "[" + def + "]") + ": ");
        System.out.flush();
        String l = in.readLine();
        if (l == null) return def;
        l = l.trim().replaceAll("^\"|\"$", "").trim();
        return l.isEmpty() ? def : l;
    }

    // ---------------------------------------------------------------- Excel workbook (.xlsx, written without libraries)
    static void writeXlsx(Path p, List<Service> services) throws IOException {
        List<String> names = new ArrayList<>(); List<List<Object[]>> sheets = new ArrayList<>(); List<int[]> widths = new ArrayList<>();
        // Summary
        int aSame = 0, aChg = 0, aNew = 0, aRem = 0, high = 0, rev = 0;
        Map<String, int[]> types = new TreeMap<>((x, y) -> x.equals("BAR files") ? (y.equals(x) ? 0 : -1) : y.equals("BAR files") ? 1 : x.compareTo(y));
        for (Service s : services) {
            String st = itemStatus(s);
            int[] t = types.computeIfAbsent(typeLabel(s), k -> new int[5]);
            t[0]++; if (st.equals("Changed")) t[1]++; else if (st.equals("New")) t[2]++; else if (st.equals("Removed")) t[3]++; else if (st.equals("Same")) t[4]++;
            for (AppSum a : s.apps) { if (a.name.startsWith("(")) continue; if (a.st == St.SAME) aSame++; else if (a.st == St.CHANGED) aChg++; else if (a.st == St.ADDED) aNew++; else aRem++; }
            high += s.high; rev += s.warnings.size() + s.errors.size();
        }
        List<Object[]> sum = new ArrayList<>();
        sum.add(new Object[]{"Release compare", "BarCompare " + VERSION});
        sum.add(new Object[]{"Generated", LocalDateTime.now().format(TS)});
        sum.add(new Object[]{"Previous (left)", PREV_PATH});
        sum.add(new Object[]{"Current (right)", CURR_PATH});
        sum.add(new Object[]{"", ""});
        for (Map.Entry<String, int[]> e : types.entrySet()) {
            int[] t = e.getValue();
            sum.add(new Object[]{e.getKey() + " compared", t[0]}); sum.add(new Object[]{"  changed", t[1]}); sum.add(new Object[]{"  new", t[2]});
            sum.add(new Object[]{"  removed", t[3]}); sum.add(new Object[]{"  identical", t[4]});
        }
        sum.add(new Object[]{"Applications / libraries identical", aSame}); sum.add(new Object[]{"Applications / libraries changed", aChg});
        sum.add(new Object[]{"Applications / libraries new", aNew}); sum.add(new Object[]{"Applications / libraries removed", aRem});
        sum.add(new Object[]{"High-risk settings and files (each counted)", high}); sum.add(new Object[]{"Points to review", rev});
        sum.add(0, new Object[]{"Item", "Value"});
        names.add("Summary"); sheets.add(sum); widths.add(new int[]{38, 90});
        // Items
        List<Object[]> items = new ArrayList<>();
        items.add(new Object[]{"Item", "Type", "Status", "Risk", "Version", "Previous file", "Current file", "Files changed", "Files new", "Files removed", "Settings changed"});
        for (Service s : services)
            items.add(new Object[]{itemName(s), s.type(), itemStatus(s), s.differs() ? riskName(s.risk) : "", s.dispVer.replace("\u2192", "->"),
                    s.prevBar == null ? (s.props.isEmpty() || s.props.get(0).a == null ? "" : relOf(s.props.get(0).a.path, true)) : relOf(s.prevBar, true),
                    s.currBar == null ? (s.props.isEmpty() || s.props.get(0).b == null ? "" : relOf(s.props.get(0).b.path, false)) : relOf(s.currBar, false),
                    s.count(St.CHANGED), s.count(St.ADDED), s.count(St.REMOVED), s.ovChanges() + s.propChanges()});
        names.add("Items"); sheets.add(items); widths.add(new int[]{50, 12, 10, 8, 18, 50, 50, 12, 10, 12, 15});
        // Applications
        List<Object[]> apps = new ArrayList<>();
        apps.add(new Object[]{"Item", "Application / library", "Type", "Status", "Previous build date", "Current build date", "Files changed", "Files new", "Files removed", "Files same"});
        for (Service s : services) for (AppSum a : s.apps) {
            if (a.name.startsWith("(")) continue;
            apps.add(new Object[]{itemName(s), a.name, a.type, cap(a.st), a.da, a.db, a.chg, a.add, a.del, a.same});
        }
        names.add("Applications"); sheets.add(apps); widths.add(new int[]{45, 50, 16, 10, 20, 20, 13, 10, 13, 11});
        // Files changed
        List<Object[]> files = new ArrayList<>();
        files.add(new Object[]{"Item", "Application / library", "File", "Status", "Risk", "Lines added", "Lines removed", "Unexpected", "Note"});
        for (Service s : services) for (FileDiff f : s.files) {
            if (f.st == St.SAME) continue;
            int i = f.path.indexOf("!/");
            files.add(new Object[]{itemName(s), i >= 0 ? f.path.substring(0, i) : "", i >= 0 ? f.path.substring(i + 2).replace("!/", " > ") : f.path,
                    cap(f.st), riskName(f.risk), f.diff != null ? (Object) f.add : "", f.diff != null ? (Object) f.del : "", f.unexp ? "Yes" : "", f.note == null ? "" : f.note});
        }
        names.add("Files changed"); sheets.add(files); widths.add(new int[]{40, 40, 60, 10, 8, 11, 13, 11, 60});
        // Settings changed
        List<Object[]> set = new ArrayList<>();
        set.add(new Object[]{"Item", "Kind", "Setting", "Status", "Risk", "Previous value", "Current value", "Previous source", "Current source", "Set in (broker.xml)", "Unexpected"});
        for (Service s : services) {
            for (Eff e : s.effs) for (KV k : e.kv) if (k.st != St.SAME) set.add(kvRow(s, "Final deployed value (BAR + " + e.name + ")", k));
            for (KV k : s.overrides) if (k.st != St.SAME) set.add(kvRow(s, "broker.xml", k));
            for (PropPair pp : s.props) for (KV k : pp.diff) if (k.st != St.SAME) set.add(kvRow(s, "Properties file " + pp.dispName, k));
        }
        names.add("Settings changed"); sheets.add(set); widths.add(new int[]{40, 34, 70, 10, 8, 30, 30, 22, 22, 50, 11});
        // Review
        List<Object[]> rv = new ArrayList<>();
        rv.add(new Object[]{"Item", "Point to review"});
        for (Service s : services) { for (String e : s.errors) rv.add(new Object[]{itemName(s), "ERROR: " + e}); for (String w : s.warnings) rv.add(new Object[]{itemName(s), mask(w)}); }
        names.add("Review"); sheets.add(rv); widths.add(new int[]{45, 140});

        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(p))) {
            StringBuilder ct = new StringBuilder("\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cTypes xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "\u003cDefault Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\u003cDefault Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "\u003cOverride PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                    + "\u003cOverride PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
            StringBuilder wb = new StringBuilder("\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cworkbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">\u003csheets>");
            StringBuilder rels = new StringBuilder("\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cRelationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
            for (int i = 0; i < sheets.size(); i++) {
                int n = i + 1;
                ct.append("\u003cOverride PartName=\"/xl/worksheets/sheet").append(n).append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
                wb.append("\u003csheet name=\"").append(xmlEsc(names.get(i))).append("\" sheetId=\"").append(n).append("\" r:id=\"rId").append(n).append("\"/>");
                rels.append("\u003cRelationship Id=\"rId").append(n).append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet").append(n).append(".xml\"/>");
                zput(z, "xl/worksheets/sheet" + n + ".xml", sheetXml(sheets.get(i), widths.get(i)));
            }
            ct.append("\u003c/Types>"); wb.append("\u003c/sheets>\u003c/workbook>");
            rels.append("\u003cRelationship Id=\"rId").append(sheets.size() + 1).append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>\u003c/Relationships>");
            zput(z, "[Content_Types].xml", ct.toString());
            zput(z, "_rels/.rels", "\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cRelationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\u003cRelationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>\u003c/Relationships>");
            zput(z, "xl/workbook.xml", wb.toString());
            zput(z, "xl/_rels/workbook.xml.rels", rels.toString());
            zput(z, "xl/styles.xml", "\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cstyleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                    + "\u003cfonts count=\"2\">\u003cfont>\u003csz val=\"11\"/>\u003cname val=\"Calibri\"/>\u003c/font>\u003cfont>\u003cb/>\u003csz val=\"11\"/>\u003cname val=\"Calibri\"/>\u003c/font>\u003c/fonts>"
                    + "\u003cfills count=\"3\">\u003cfill>\u003cpatternFill patternType=\"none\"/>\u003c/fill>\u003cfill>\u003cpatternFill patternType=\"gray125\"/>\u003c/fill>\u003cfill>\u003cpatternFill patternType=\"solid\">\u003cfgColor rgb=\"FFD9F2E6\"/>\u003cbgColor indexed=\"64\"/>\u003c/patternFill>\u003c/fill>\u003c/fills>"
                    + "\u003cborders count=\"1\">\u003cborder>\u003cleft/>\u003cright/>\u003ctop/>\u003cbottom/>\u003cdiagonal/>\u003c/border>\u003c/borders>"
                    + "\u003ccellStyleXfs count=\"1\">\u003cxf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/>\u003c/cellStyleXfs>"
                    + "\u003ccellXfs count=\"2\">\u003cxf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>\u003cxf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\"/>\u003c/cellXfs>"
                    + "\u003ccellStyles count=\"1\">\u003ccellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/>\u003c/cellStyles>\u003c/styleSheet>");
        }
    }
    static Object[] kvRow(Service s, String kind, KV k) {
        return new Object[]{itemName(s), kind, k.key, cap(k.st), riskName(k.risk), val(k, k.a, k.inA), val(k, k.b, k.inB),
                k.srcA == null ? "" : k.srcA, k.srcB == null ? "" : k.srcB, (k.loc == null ? "" : k.loc) + (k.conflict ? "  (different values in different broker.xml files)" : ""), k.unexp ? "Yes" : ""};
    }
    static String typeLabel(Service s) {
        Path p = s.currBar != null ? s.currBar : s.prevBar;
        if (p == null && !s.props.isEmpty()) p = s.props.get(0).b != null ? s.props.get(0).b.path : s.props.get(0).a != null ? s.props.get(0).a.path : null;
        String e = p == null ? "" : ext(p);
        return e.isEmpty() ? "Files without extension" : e.substring(1).toUpperCase(Locale.ROOT) + " files";
    }
    static String itemName(Service s) { return (s.dir.isEmpty() ? "" : s.dir + "/") + (s.dispName.isEmpty() ? s.name : s.dispName); }
    static String itemStatus(Service s) {
        return !s.errors.isEmpty() ? "Error" : s.prevBar == null && s.currBar != null && s.kind != Kind.PROPS ? "New" : s.currBar == null && s.prevBar != null ? "Removed" : s.differs() ? "Changed" : "Same";
    }
    static void zput(ZipOutputStream z, String name, String content) throws IOException {
        z.putNextEntry(new ZipEntry(name)); z.write(content.getBytes(StandardCharsets.UTF_8)); z.closeEntry();
    }
    static String col(int i) { StringBuilder b = new StringBuilder(); for (i++; i > 0; i = (i - 1) / 26) b.insert(0, (char) ('A' + (i - 1) % 26)); return b.toString(); }
    static String xmlEsc(String v) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < v.length() && b.length() < 32000; i++) {
            char c = v.charAt(i);
            if (c == '&') b.append("&amp;"); else if (c == '\u003c') b.append("&lt;"); else if (c == '>') b.append("&gt;"); else if (c == '"') b.append("&quot;");
            else if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') b.append(' ');
            else if (Character.isSurrogate(c) && !(Character.isHighSurrogate(c) && i + 1 < v.length() && Character.isLowSurrogate(v.charAt(i + 1))) && !(Character.isLowSurrogate(c) && i > 0 && Character.isHighSurrogate(v.charAt(i - 1)))) b.append('?');
            else b.append(c);
        }
        return b.toString();
    }
    static String sheetXml(List<Object[]> rows, int[] w) {
        StringBuilder b = new StringBuilder("\u003c?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\u003cworksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "\u003csheetViews>\u003csheetView workbookViewId=\"0\">\u003cpane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>\u003c/sheetView>\u003c/sheetViews>\u003ccols>");
        for (int i = 0; i < w.length; i++) b.append("\u003ccol min=\"").append(i + 1).append("\" max=\"").append(i + 1).append("\" width=\"").append(w[i]).append("\" customWidth=\"1\"/>");
        b.append("\u003c/cols>\u003csheetData>");
        int ncol = rows.isEmpty() ? 1 : rows.get(0).length;
        for (int r = 0; r < rows.size(); r++) {
            b.append("\u003crow r=\"").append(r + 1).append("\">");
            Object[] row = rows.get(r);
            for (int c = 0; c < row.length; c++) {
                Object v = row[c]; String ref = col(c) + (r + 1);
                if (v instanceof Number) b.append("\u003cc r=\"").append(ref).append("\"").append(r == 0 ? " s=\"1\"" : "").append(">\u003cv>").append(v).append("\u003c/v>\u003c/c>");
                else {
                    String t = v == null ? "" : String.valueOf(v);
                    if (t.isEmpty() && r > 0) continue;
                    b.append("\u003cc r=\"").append(ref).append("\" t=\"inlineStr\"").append(r == 0 ? " s=\"1\"" : "").append(">\u003cis>\u003ct xml:space=\"preserve\">").append(xmlEsc(t)).append("\u003c/t>\u003c/is>\u003c/c>");
                }
            }
            b.append("\u003c/row>");
        }
        b.append("\u003c/sheetData>");
        if (rows.size() > 1) b.append("\u003cautoFilter ref=\"A1:").append(col(ncol - 1)).append(rows.size()).append("\"/>");
        b.append("\u003c/worksheet>");
        return b.toString();
    }

    /** Opens the report in the default browser (no window of our own). */
    static void openInBrowser(Path html) {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless()) return;
            if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
                java.awt.Desktop.getDesktop().browse(html.toAbsolutePath().toUri());
                return;
            }
        } catch (Throwable ignore) { }
        try {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
                new ProcessBuilder("cmd", "/c", "start", "", html.toAbsolutePath().toString()).start();
        } catch (Throwable ignore) { }
    }

    static final Pattern RUN_DIR = Pattern.compile("(?i)BarCompare_\\d{8}_\\d{6}(_\\d+)?|BarCompare_Reports");

    /** Creates  <base>/BarCompare_<timestamp>/  (base defaults to ./BarCompare_Reports). */
    static Path runDir(String out) throws IOException {
        Path base;
        if (out == null || out.trim().isEmpty()) base = Paths.get("BarCompare_Reports");
        else {
            base = Paths.get(out.trim());
            String last = base.getFileName() == null ? "" : base.getFileName().toString();
            if (!Files.isDirectory(base) && last.toLowerCase(Locale.ROOT).endsWith(".html")) base = base.toAbsolutePath().getParent();
        }
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path d = base.resolve("BarCompare_" + ts);
        for (int i = 2; Files.exists(d); i++) d = base.resolve("BarCompare_" + ts + "_" + i);
        Files.createDirectories(d);
        return d;
    }

    /** One row per difference, for Excel. */
    static String csv(List<Service> services) {
        StringBuilder b = new StringBuilder("\ufeff");
        b.append(String.join(",", cq("Item"), cq("Version"), cq("Type"), cq("Item status"), cq("Path or key"), cq("Change"), cq("Lines added"), cq("Lines removed"), cq("Previous"), cq("Current"), cq("Risk"), cq("Unexpected"), cq("Note"))).append("\r\n");
        for (Service s : services) {
            String item = (s.dir.isEmpty() ? "" : s.dir + "/") + (s.dispName.isEmpty() ? s.name : s.dispName);
            String ver = s.dispVer.replace("\u2192", "->"), type = s.type();
            String ist = !s.errors.isEmpty() ? "Error" : !s.differs() ? "Same" : s.prevBar == null && s.currBar != null ? "New" : s.currBar == null && s.prevBar != null ? "Removed" : "Changed";
            int rows = 0;
            for (FileDiff f : s.files) {
                if (f.st == St.SAME) continue;
                rows++;
                b.append(String.join(",", cq(item), cq(ver), cq(type), cq(ist), cq(s.kind == Kind.FILE ? "" : f.path), cq(cap(f.st)),
                        cq(f.diff != null ? String.valueOf(f.add) : ""), cq(f.diff != null ? String.valueOf(f.del) : ""), cq(""), cq(""), cq(riskName(f.risk)), cq(f.unexp ? "Yes" : ""), cq(f.note))).append("\r\n");
            }
            for (KV k : s.overrides) if (k.st != St.SAME) { rows++; b.append(String.join(",", cq(item), cq(ver), cq("broker.xml property"), cq(ist), cq(k.key), cq(cap(k.st)), cq(""), cq(""), cq(val(k, k.a, k.inA)), cq(val(k, k.b, k.inB)), cq(riskName(k.risk)), cq(k.unexp ? "Yes" : ""), cq(""))).append("\r\n"); }
            for (PropPair p : s.props) for (KV k : p.diff) if (k.st != St.SAME) { rows++; b.append(String.join(",", cq(item), cq(ver), cq("Properties: " + p.dispName), cq(ist), cq(k.key), cq(cap(k.st)), cq(""), cq(""), cq(val(k, k.a, k.inA)), cq(val(k, k.b, k.inB)), cq(riskName(k.risk)), cq(k.unexp ? "Yes" : ""), cq(""))).append("\r\n"); }
            for (Eff e : s.effs) for (KV k : e.kv) if (k.st != St.SAME) { rows++; b.append(String.join(",", cq(item), cq(ver), cq("Final deployed value (" + e.name + ")"), cq(ist), cq(k.key), cq(cap(k.st)), cq(""), cq(""), cq(val(k, k.a, k.inA) + " [" + k.srcA + "]"), cq(val(k, k.b, k.inB) + " [" + k.srcB + "]"), cq(riskName(k.risk)), cq(k.unexp ? "Yes" : ""), cq(""))).append("\r\n"); }
            if (rows == 0) b.append(String.join(",", cq(item), cq(ver), cq(type), cq(ist), cq(""), cq(""), cq(""), cq(""), cq(""), cq(""), cq(s.barOnlyOneSide() ? "High" : ""), cq(""), cq(String.join(" | ", s.errors)))).append("\r\n");
        }
        return b.toString();
    }
    static String cq(String v) { return "\"" + mask(v == null ? "" : v).replace("\"", "\"\"") + "\""; }
    static String riskName(char r) { return r == 'H' ? "High" : r == 'M' ? "Medium" : "Low"; }
    static String cap(St st) { return st == St.ADDED ? "New" : st == St.REMOVED ? "Removed" : st == St.CHANGED ? "Changed" : "Same"; }

    static void usage() {
        System.out.println(String.join("\n",
                "BarCompare " + VERSION + " - release / folder compare (previous vs current); ACE BAR aware. Writes an HTML report.",
                "",
                "  java BarCompare.java                         uses BarCompare.properties in the current folder",
                "  java BarCompare.java <config.properties>     uses that config file",
                "  java BarCompare.java <previous> <current> [options]   folders or files; overrides the config paths",
                "",
                "Config file keys: previousPath, currentPath, outputPath, ignore, metaInfOnlyBrokerXml, openReport,",
                "  ignoreWhitespace, ignoreBlankLines, noiseFilter, secretKeywords, highRiskKeywords, mediumRiskKeywords,",
                "  expectedChanges, failOnUnexpected, context",
                "",
                "Options:",
                "  --out <folder>           Where to create the run folder",
                "  --ignore <glob>          Ignore entries matching glob (repeatable), e.g. --ignore \"*.log\"",
                "  -w, --ignore-whitespace  Ignore whitespace-only differences",
                "  -B, --ignore-blank-lines Ignore added / removed empty lines",
                "  --strict                 Also report build-only changes (timestamps, build metadata)",
                "  --expect <file>          Expected-changes list; anything else is flagged Unexpected",
                "  --fail-on-unexpected     Exit code 3 when there are unexpected changes",
                "  --settings <file>        Config file to use",
                "  --context <n>            Context lines in the text report (default 3)",
                "  --show-secrets           Show password/secret/token values instead of *****",
                "  --no-open                Do not open the report in the browser",
                "  --ask                    Ask for the two folders at start (Enter = use the config file)",
                "  --no-html                Skip the HTML report",
                "  --quiet                  Print only the final result line",
                "",
                "Exit codes: 0 identical, 1 differences found, 2 error, 3 unexpected changes (with --fail-on-unexpected)"));
    }

    static Opts parseArgs(String[] args) {
        Opts o = new Opts();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--help": case "-h": case "/?": return null;
                case "--out": o.out = need(args, ++i, a); break;
                case "--txt": if (i + 1 < args.length && !args[i + 1].startsWith("-") && args[i + 1].toLowerCase(Locale.ROOT).endsWith(".txt")) i++; break; // text report is always written now
                case "--no-html": o.noHtml = true; break;
                case "-w": case "--ignore-whitespace": o.ignoreWs = true; break;
                case "-B": case "--ignore-blank-lines": o.ignoreBlank = true; break;
                case "--show-secrets": o.showSecrets = true; break;
                case "--quiet": case "-q": o.quiet = true; break;
                case "--no-open": o.openReport = false; break;
                case "--ask": o.ask = true; break;
                case "--context": o.context = Math.max(0, Integer.parseInt(need(args, ++i, a))); break;
                case "--strict": o.strict = true; break;
                case "--expect": o.expect = need(args, ++i, a); break;
                case "--fail-on-unexpected": o.failUnexpected = true; break;
                case "--settings": o.settings = need(args, ++i, a); break;
                case "--ignore": o.addIgnore(need(args, ++i, a)); break;
                default:
                    if (a.startsWith("--")) throw new IllegalArgumentException("Unknown option " + a);
                    o.pos.add(a);
            }
        }
        if (o.pos.size() == 1 && o.pos.get(0).toLowerCase(Locale.ROOT).endsWith(".properties") && !Files.isDirectory(Paths.get(o.pos.get(0)))) {
            o.settings = o.pos.get(0); o.pos.clear();
        }
        if (o.pos.size() != 0 && o.pos.size() != 2 && o.pos.size() != 4) return null;
        return o;
    }
    static String need(String[] a, int i, String opt) {
        if (i >= a.length) throw new IllegalArgumentException(opt + " needs a value");
        return a[i];
    }
    static Pattern glob(String g) {
        StringBuilder r = new StringBuilder();
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') { r.append(".*"); i++; if (i + 1 < g.length() && g.charAt(i + 1) == '/') i++; }
                else r.append("[^/]*");
            } else if (c == '?') r.append("[^/]");
            else if (c == '\\') r.append('/');
            else r.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(r.toString(), Pattern.CASE_INSENSITIVE);
    }
    static final Pattern META_INF = Pattern.compile("(?i)(^|.*/)META-INF/.*");
    static boolean ignored(String path) {
        String p = path.replace("!/", "/").replace('\\', '/');
        String base = p.substring(p.lastIndexOf('/') + 1);
        // in META-INF folders only broker.xml matters (bar-refresh.links, MANIFEST.MF, service.log, user.log... are skipped)
        if (O.metaOnlyBroker && META_INF.matcher(p).matches() && !base.equalsIgnoreCase("broker.xml")) return true;
        if (O.ignores.isEmpty()) return false;
        for (Pattern g : O.ignores) if (g.matcher(p).matches() || g.matcher(base).matches()) return true;
        return false;
    }

    // ======================================================================
    // Planning: which files are compared with which
    // roots of the two releases (folder mode) and labels for the report
    static Path RA, RB;
    static String PREV_LABEL = "", CURR_LABEL = "", PREV_PATH = "", CURR_PATH = "", PREV_DIR = "", CURR_DIR = "";

    static List<Service> plan(List<String> pos) throws IOException {
        for (String s : pos) if (!Files.exists(Paths.get(s))) throw new IllegalArgumentException("Not found: " + s);
        Path p0 = Paths.get(pos.get(0)), p1 = Paths.get(pos.get(1));
        boolean folders = Files.isDirectory(p0) && Files.isDirectory(p1);
        RA = folders ? p0.toAbsolutePath().normalize() : null;
        RB = folders ? p1.toAbsolutePath().normalize() : null;
        PREV_LABEL = fname(p0.toAbsolutePath().normalize()); CURR_LABEL = fname(p1.toAbsolutePath().normalize());
        PREV_PATH = p0.toAbsolutePath().normalize().toString(); CURR_PATH = p1.toAbsolutePath().normalize().toString();
        PREV_DIR = Files.isDirectory(p0) ? PREV_PATH : String.valueOf(p0.toAbsolutePath().normalize().getParent());
        CURR_DIR = Files.isDirectory(p1) ? CURR_PATH : String.valueOf(p1.toAbsolutePath().normalize().getParent());
        if (!folders && pos.size() == 4) {
            PREV_PATH += "  +  " + fname(Paths.get(pos.get(2))); CURR_PATH += "  +  " + fname(Paths.get(pos.get(3)));
        }

        if (Files.isDirectory(p0) || Files.isDirectory(p1)) {
            if (!(Files.isDirectory(p0) && Files.isDirectory(p1)) || pos.size() != 2)
                throw new IllegalArgumentException("Folder mode needs two folders: <previousFolder> <currentFolder>");
            if (p0.toAbsolutePath().normalize().equals(p1.toAbsolutePath().normalize()))
                throw new IllegalArgumentException("Previous and current folder are the same folder.");
            return planFolders(p0, p1);
        }
        List<Service> list = new ArrayList<>();
        Service s = new Service();
        s.prevBar = p0; s.currBar = p1;
        setNames(s, p0, p1, "");
        if (isProps(p0) && isProps(p1) && pos.size() == 2) {
            s.kind = Kind.PROPS; s.prevBar = null; s.currBar = null;
            addPropPair(s, new Path[]{p0, p1});
        } else if (isArchive(p0) && isArchive(p1)) {
            if (pos.size() == 4) addPropPair(s, new Path[]{Paths.get(pos.get(2)), Paths.get(pos.get(3))});
            else autoProps(s, p0, p1);
        } else {
            s.kind = Kind.FILE;
        }
        list.add(s);
        return list;
    }

    static String fname(Path p) { return p.getFileName().toString(); }
    static boolean isProps(Path p) { return fname(p).toLowerCase(Locale.ROOT).endsWith(".properties"); }
    static boolean isArchive(Path p) { return ARCH.matcher(fname(p)).matches(); }
    static String baseName(Path p) { String n = fname(p); int i = n.lastIndexOf('.'); return i > 0 ? n.substring(0, i) : n; }
    static String ext(Path p) { String n = fname(p); int i = n.lastIndexOf('.'); return i > 0 ? n.substring(i).toLowerCase(Locale.ROOT) : ""; }
    // a dotted version (1.0.3, V1.000) or v<number> anywhere in the name, between separators
    static final Pattern MID_VER = Pattern.compile("(?i)(^|[-_. ])(v?\\d+(?:[._]\\d+)+|v\\d+)(?=$|[-_. ])");
    static String[] stemVer(Path p) {
        String b = baseName(p);
        Matcher m = MID_VER.matcher(b);
        int s0 = -1, e0 = -1; String v = null;
        while (m.find()) { s0 = m.start(); e0 = m.end(); v = m.group(2); }
        if (v != null) {
            String st = (b.substring(0, s0) + b.substring(e0)).replaceAll("^[-_. ]+|[-_. ]+$", "");
            if (!st.isEmpty()) return new String[]{st, v.replaceFirst("^[vV]", "")};
        }
        Matcher n = NAME_VER.matcher(b);
        if (n.matches()) return new String[]{n.group(1), n.group(2) != null ? n.group(2) : ""};
        return new String[]{b, ""};
    }
    static String stem(Path p) { return stemVer(p)[0]; }
    static String version(Path p) { return stemVer(p)[1]; }
    /** Matching key: name without the trailing version, plus the extension. */
    static String key(Path p) { return stem(p).toLowerCase(Locale.ROOT) + ext(p); }
    /** name without version, and "old -> new" version text, for the report */
    static String[] nameVer(Path a, Path b) {
        if (a == null || b == null) return new String[]{fname(b != null ? b : a), ""};
        if (fname(a).equalsIgnoreCase(fname(b))) return new String[]{fname(b), ""};
        String va = version(a), vb = version(b);
        return new String[]{stem(b) + ext(b), va.isEmpty() && vb.isEmpty() ? "" : (va.isEmpty() ? "-" : va) + " \u2192 " + (vb.isEmpty() ? "-" : vb)};
    }
    static void setNames(Service s, Path a, Path b, String dir) {
        String[] nv = nameVer(a, b);
        s.dispName = nv[0]; s.dispVer = nv[1]; s.dir = dir == null ? "" : dir;
        s.name = (s.dir.isEmpty() ? "" : s.dir + "/") + displayName(a, b);
    }
    /** path relative to the release folder it belongs to (or just the file name) */
    static String relOf(Path p, boolean prev) {
        if (p == null) return null;
        Path root = prev ? RA : RB, a = p.toAbsolutePath().normalize();
        if (root != null && a.startsWith(root)) return root.relativize(a).toString().replace('\\', '/');
        return fname(p);
    }
    static String displayName(Path a, Path b) {
        if (a == null || b == null) return fname(b != null ? b : a);
        if (fname(a).equalsIgnoreCase(fname(b))) return fname(b);
        String va = version(a), vb = version(b);
        return stem(b) + ext(b) + (va.isEmpty() && vb.isEmpty() ? "" : "  (" + (va.isEmpty() ? "-" : va) + " -> " + (vb.isEmpty() ? "-" : vb) + ")");
    }
    /** true when k equals prefix, or starts with prefix followed by a non-alphanumeric character. */
    static boolean prefixOf(String prefix, String k) {
        return k.equals(prefix) || (k.startsWith(prefix) && !Character.isLetterOrDigit(k.charAt(prefix.length())));
    }
    /** Compares version strings numerically, e.g. 1.0.10 > 1.0.9. */
    static int cmpVersion(String a, String b) {
        String[] x = a.split("[._-]"), y = b.split("[._-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? parse(x[i]) : -1, q = i < y.length && !y[i].isEmpty() ? parse(y[i]) : -1;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }
    static long parse(String s) { try { return Long.parseLong(s.length() > 18 ? s.substring(0, 18) : s); } catch (NumberFormatException e) { return -1; } }

    static void addPropPair(Service owner, Path[] pp) throws IOException {
        PropPair p = new PropPair();
        p.name = displayName(pp[0], pp[1]);
        String[] nv = nameVer(pp[0], pp[1]); p.dispName = nv[0]; p.dispVer = nv[1];
        p.a = pp[0] == null ? null : readProps(pp[0]);
        p.b = pp[1] == null ? null : readProps(pp[1]);
        if (pp[0] == null) owner.warnings.add("Properties file " + fname(pp[1]) + " is new (only in current).");
        if (pp[1] == null) owner.warnings.add("Properties file " + fname(pp[0]) + " was removed (only in previous).");
        owner.props.add(p);
    }

    /** Two BAR files given: pick up matching .properties files that sit next to them. */
    static void autoProps(Service s, Path b0, Path b1) throws IOException {
        List<Path> c0 = siblings(b0), c1 = siblings(b1);
        String k0 = stem(b0).toLowerCase(Locale.ROOT), k1 = stem(b1).toLowerCase(Locale.ROOT);
        c0.removeIf(p -> !prefixOf(k0, stem(p).toLowerCase(Locale.ROOT)));
        c1.removeIf(p -> !prefixOf(k1, stem(p).toLowerCase(Locale.ROOT)));
        if (c0.isEmpty() && c1.isEmpty()) return;
        Path r0 = b0.toAbsolutePath().getParent(), r1 = b1.toAbsolutePath().getParent();
        for (Pair pp : pair(c0, r0, c1, r1, true)) {
            addPropPair(s, new Path[]{pp.a, pp.b});
            for (Path x : pp.skipped) s.warnings.add("Older properties version not compared: " + x.getFileName());
        }
        s.warnings.add("Properties found automatically next to the BAR files: "
                + Stream.concat(c0.stream(), c1.stream()).map(BarCompare::fname).distinct().collect(Collectors.joining(", ")));
    }
    static List<Path> siblings(Path f) throws IOException {
        Path dir = f.toAbsolutePath().getParent();
        if (dir == null) return new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).filter(BarCompare::isProps).sorted().collect(Collectors.toList());
        }
    }

    static List<Service> planFolders(Path d0, Path d1) throws IOException {
        List<Path> f0 = scanAll(d0), f1 = scanAll(d1);
        f0.removeIf(p -> ignored(relOf(p, true)));
        f1.removeIf(p -> ignored(relOf(p, false)));
        List<Path> ar0 = new ArrayList<>(), ar1 = new ArrayList<>(), pr0 = new ArrayList<>(), pr1 = new ArrayList<>(), ot0 = new ArrayList<>(), ot1 = new ArrayList<>();
        for (Path p : f0) (isArchive(p) ? ar0 : isProps(p) ? pr0 : ot0).add(p);
        for (Path p : f1) (isArchive(p) ? ar1 : isProps(p) ? pr1 : ot1).add(p);

        List<Service> out = new ArrayList<>();
        List<Service> archives = new ArrayList<>();
        for (Pair bp : pair(ar0, d0, ar1, d1, true)) {
            Service s = new Service();
            s.prevBar = bp.a; s.currBar = bp.b;
            setNames(s, bp.a, bp.b, relDir(bp.b != null ? bp.b : bp.a, bp.b != null ? d1 : d0));
            if (bp.a == null) s.warnings.add("New: exists only in the current folder.");
            if (bp.b == null) s.warnings.add("Removed: exists only in the previous folder.");
            for (Path x : bp.skipped) s.warnings.add("Another version was found and not compared (the latest versions were used): " + rel(x, d0, d1));
            archives.add(s); out.add(s);
        }
        for (Pair pp : pair(pr0, d0, pr1, d1, false)) {
            Path ref = pp.b != null ? pp.b : pp.a;
            String k = stem(ref).toLowerCase(Locale.ROOT);
            Service owner = null; int best = -1;
            for (Service s : archives) {
                Path r = s.currBar != null ? s.currBar : s.prevBar;
                String sk = stem(r).toLowerCase(Locale.ROOT);
                if (prefixOf(sk, k) && sk.length() > best) { owner = s; best = sk.length(); }
            }
            if (owner == null && archives.size() == 1 && pr0.size() <= 1 && pr1.size() <= 1) owner = archives.get(0);
            if (owner == null) {
                owner = new Service(); owner.kind = Kind.PROPS;
                setNames(owner, pp.a, pp.b, relDir(ref, pp.b != null ? d1 : d0));
                out.add(owner);
            }
            addPropPair(owner, new Path[]{pp.a, pp.b});
            for (Path x : pp.skipped) owner.warnings.add("Another properties version was found and not compared: " + rel(x, d0, d1));
        }
        for (Pair fp : pair(ot0, d0, ot1, d1, false)) {
            Service s = new Service(); s.kind = Kind.FILE;
            s.prevBar = fp.a; s.currBar = fp.b;
            Path ref = fp.b != null ? fp.b : fp.a;
            String rd = relDir(ref, fp.b != null ? d1 : d0);
            setNames(s, fp.a, fp.b, rd);
            if (fp.a == null) s.warnings.add("New: exists only in the current folder.");
            if (fp.b == null) s.warnings.add("Removed: exists only in the previous folder.");
            out.add(s);
        }
        // archives first, then properties-only, then other files; each group by name
        out.sort(Comparator.comparing((Service s) -> s.kind).thenComparing(s -> s.name.toLowerCase(Locale.ROOT)));
        return out;
    }

    static String rel(Path p, Path d0, Path d1) {
        Path a = p.toAbsolutePath().normalize();
        for (Path d : new Path[]{d0, d1}) { Path r = d.toAbsolutePath().normalize(); if (a.startsWith(r)) return r.relativize(a).toString(); }
        return p.toString();
    }
    static String relDir(Path p, Path root) {
        Path parent = p.toAbsolutePath().normalize().getParent();
        Path r = root.toAbsolutePath().normalize();
        if (parent == null || !parent.startsWith(r)) return "";
        return r.relativize(parent).toString().replace('\\', '/');
    }

    static List<Path> scanAll(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir, MAX_SCAN_DEPTH)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> !fname(p).startsWith("~$") && !fname(p).equalsIgnoreCase("Thumbs.db") && !fname(p).equalsIgnoreCase(".DS_Store"))
                    .filter(p -> !fname(p).startsWith("BarCompare_Report") && !fname(p).startsWith("BarCompare_Summary"))
                    .filter(p -> { for (Path x = p.getParent(); x != null && !x.equals(dir); x = x.getParent())
                                       if (x.getFileName() != null && RUN_DIR.matcher(x.getFileName().toString()).matches()) return false;
                                   return true; })
                    .sorted().collect(Collectors.toList());
        }
    }

    static class Pair { Path a, b; List<Path> skipped = new ArrayList<>(); Pair(Path a, Path b) { this.a = a; this.b = b; } }

    /**
     * Pairs previous and current files:
     *  1) same relative path and name,
     *  2) same folder and same name apart from the trailing version (latest version on each side wins),
     *  3) same name apart from the version in any folder,
     *  4) optionally, the single remaining file on each side.
     */
    static List<Pair> pair(List<Path> a, Path ra, List<Path> b, Path rb, boolean singleFallback) {
        List<Pair> out = new ArrayList<>();
        List<Path> la = new ArrayList<>(a), lb = new ArrayList<>(b);
        Map<String, Path> exact = new HashMap<>();
        for (Path y : lb) exact.put(relDir(y, rb).toLowerCase(Locale.ROOT) + "/" + fname(y).toLowerCase(Locale.ROOT), y);
        for (Iterator<Path> it = la.iterator(); it.hasNext(); ) {
            Path x = it.next();
            Path y = exact.get(relDir(x, ra).toLowerCase(Locale.ROOT) + "/" + fname(x).toLowerCase(Locale.ROOT));
            if (y != null && lb.remove(y)) { out.add(new Pair(x, y)); it.remove(); }
        }
        for (boolean withDir : new boolean[]{true, false}) {
            Map<String, List<Path>> ga = new LinkedHashMap<>(), gb = new LinkedHashMap<>();
            for (Path x : la) ga.computeIfAbsent((withDir ? relDir(x, ra).toLowerCase(Locale.ROOT) + "/" : "") + key(x), k -> new ArrayList<>()).add(x);
            for (Path y : lb) gb.computeIfAbsent((withDir ? relDir(y, rb).toLowerCase(Locale.ROOT) + "/" : "") + key(y), k -> new ArrayList<>()).add(y);
            for (Map.Entry<String, List<Path>> e : ga.entrySet()) {
                List<Path> xs = e.getValue(), ys = gb.get(e.getKey());
                if (ys == null || ys.isEmpty()) continue;
                Comparator<Path> byVer = (p, q) -> { int c = cmpVersion(version(p), version(q)); return c != 0 ? c : fname(p).compareToIgnoreCase(fname(q)); };
                xs.sort(byVer); ys.sort(byVer);
                Pair pr = new Pair(xs.get(xs.size() - 1), ys.get(ys.size() - 1));
                pr.skipped.addAll(xs.subList(0, xs.size() - 1));
                pr.skipped.addAll(ys.subList(0, ys.size() - 1));
                out.add(pr);
                la.removeAll(xs); lb.removeAll(ys);
                ys.clear();
            }
        }
        // only when each side had exactly one candidate to begin with (e.g. two BARs with different names)
        if (singleFallback && a.size() == 1 && b.size() == 1 && la.size() == 1 && lb.size() == 1) { out.add(new Pair(la.get(0), lb.get(0))); la.clear(); lb.clear(); }
        for (Path x : la) out.add(new Pair(x, null));
        for (Path y : lb) out.add(new Pair(null, y));
        return out;
    }

    // ======================================================================
    // Running one service
    static void run(Service s) {
        long t = System.currentTimeMillis();
        try {
            if (s.kind == Kind.FILE) runFile(s);
            else if (s.kind == Kind.ARCHIVE) runArchive(s);
            for (PropPair p : s.props)
                p.diff = compareMaps(p.a == null ? new LinkedHashMap<>() : p.a.map, p.b == null ? new LinkedHashMap<>() : p.b.map);
            if (s.kind == Kind.ARCHIVE && (!s.ovA.isEmpty() || !s.ovB.isEmpty()))
                for (PropPair p : s.props) { Eff e = effective(s, p); tagKV(s, e.kv); s.effs.add(e); }
            if (s.kind == Kind.ARCHIVE) for (PropPair p : s.props) tagKV(s, p.diff);
            s.apps = apps(s);
            crossCheck(s);
        } catch (Throwable e) {
            s.errors.add("Comparison failed: " + e);
        }
        s.millis = System.currentTimeMillis() - t;
    }

    static void runArchive(Service s) {
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            Future<Arch> fa = s.prevBar == null ? null : ex.submit(() -> readBar(s.prevBar));
            Future<Arch> fb = s.currBar == null ? null : ex.submit(() -> readBar(s.currBar));
            try { if (fa != null) s.A = fa.get(); } catch (ExecutionException e) { s.errors.add("Cannot read previous " + fname(s.prevBar) + ": " + e.getCause().getMessage()); }
            try { if (fb != null) s.B = fb.get(); } catch (ExecutionException e) { s.errors.add("Cannot read current " + fname(s.currBar) + ": " + e.getCause().getMessage()); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally { ex.shutdownNow(); }

        if (s.A == null && s.B == null) return;
        Map<String, Entry> ea = s.A == null ? Collections.emptyMap() : s.A.entries;
        Map<String, Entry> eb = s.B == null ? Collections.emptyMap() : s.B.entries;
        if (s.A != null && s.B != null) compareFiles(s, ea, eb);
        else if (s.errors.isEmpty()) {
            // only one side exists: list its files as added / removed
            Map<String, Entry> only = s.A != null ? ea : eb;
            for (Map.Entry<String, Entry> e : only.entrySet()) {
                if (ignored(e.getKey())) continue;
                FileDiff f = new FileDiff(); f.path = e.getKey();
                f.st = s.A != null ? St.REMOVED : St.ADDED;
                if (s.A != null) f.a = e.getValue(); else f.b = e.getValue();
                s.files.add(f);
            }
        }
        if (s.errors.isEmpty()) {
            Ov oa = overridesFull(ea), ob = overridesFull(eb);
            s.ovA = oa.vals; s.ovB = ob.vals;
            for (Map.Entry<String, List<String>> e : oa.locs.entrySet()) s.ovLoc.put(e.getKey(), String.join(", ", new LinkedHashSet<>(e.getValue())));
            for (Map.Entry<String, List<String>> e : ob.locs.entrySet()) s.ovLoc.put(e.getKey(), String.join(", ", new LinkedHashSet<>(e.getValue())));
            s.ovConflict.addAll(oa.conflicts.keySet()); s.ovConflict.addAll(ob.conflicts.keySet());
            s.overrides = compareMaps(s.ovA, s.ovB);
            tagKV(s, s.overrides);
            strayNote(s, "Previous BAR", oa); strayNote(s, "Current BAR", ob);
            conflictNote(s, "Previous BAR", oa); conflictNote(s, "Current BAR", ob);
        }
    }

    static void runFile(Service s) throws Exception {
        FileDiff f = new FileDiff();
        f.path = fname(s.currBar != null ? s.currBar : s.prevBar);
        if (s.prevBar != null) { s.A = fileMeta(s.prevBar); f.a = readEntry(s.prevBar); }
        if (s.currBar != null) { s.B = fileMeta(s.currBar); f.b = readEntry(s.currBar); }
        f.st = f.a == null ? St.ADDED : f.b == null ? St.REMOVED : Arrays.equals(f.a.sha, f.b.sha) ? St.SAME : St.CHANGED;
        if (f.st == St.CHANGED) diffFile(f);
        if (f.st == St.SAME && f.noiseOnly) s.warnings.add("Only build timestamps or build metadata differ; treated as unchanged.");
        s.files.add(f);
    }
    static Arch fileMeta(Path p) throws Exception {
        Arch a = new Arch(); a.path = p; a.size = Files.size(p); a.mtime = Files.getLastModifiedTime(p); a.sha = shaFile(p);
        return a;
    }
    static Entry readEntry(Path p) throws Exception {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(p), 1 << 16)) { return entry(in, fname(p)); }
    }

    /** Groups the files of a BAR by the application / library they belong to. */
    static List<AppSum> apps(Service s) {
        if (s.kind != Kind.ARCHIVE) return new ArrayList<>();
        Map<String, AppSum> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        boolean nested = false;
        for (FileDiff f : s.files) {
            int i = f.path.indexOf("!/");
            if (i >= 0) nested = true;
            String c = i >= 0 ? f.path.substring(0, i) : "";
            AppSum a = m.computeIfAbsent(c, k -> { AppSum x = new AppSum(); x.name = k.isEmpty() ? "(BAR level files, e.g. META-INF)" : k; x.type = appType(k); return x; });
            switch (f.st) { case CHANGED: a.chg++; break; case ADDED: a.add++; break; case REMOVED: a.del++; break; default: a.same++; }
        }
        if (!nested) return new ArrayList<>();
        List<AppSum> out = new ArrayList<>(m.values());
        for (AppSum a : out) {
            int tot = a.chg + a.add + a.del + a.same;
            for (Map.Entry<String, AppSum> e : m.entrySet()) if (e.getValue() == a && !e.getKey().isEmpty()) {
                if (s.A != null) a.da = fmt(s.A.conts.get(e.getKey()));
                if (s.B != null) a.db = fmt(s.B.conts.get(e.getKey()));
            }
            a.st = a.add == tot ? St.ADDED : a.del == tot ? St.REMOVED : a.chg + a.add + a.del > 0 ? St.CHANGED : St.SAME;
        }
        out.sort(Comparator.comparing((AppSum a) -> a.name.startsWith("(") ? 1 : 0).thenComparing(a -> a.name.toLowerCase(Locale.ROOT)));
        return out;
    }
    static String fmt(Long ms) {
        if (ms == null || ms < 0) return "";
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
    static String appType(String c) {
        String l = c.toLowerCase(Locale.ROOT);
        if (l.isEmpty()) return "BAR metadata";
        if (l.endsWith(".appzip")) return "Application";
        if (l.endsWith(".shlibzip")) return "Shared library";
        if (l.endsWith(".libzip")) return "Library";
        if (l.endsWith(".policyxzip")) return "Policy project";
        if (l.endsWith(".jar")) return "Java library";
        if (l.endsWith(".war") || l.endsWith(".ear")) return "Java EE archive";
        return "Archive";
    }

    static void compareFiles(Service s, Map<String, Entry> ea, Map<String, Entry> eb) {
        TreeSet<String> all = new TreeSet<>(ea.keySet()); all.addAll(eb.keySet());
        for (String p : all) {
            if (ignored(p)) continue;
            FileDiff f = new FileDiff(); f.path = p; f.a = ea.get(p); f.b = eb.get(p);
            f.st = f.a == null ? St.ADDED : f.b == null ? St.REMOVED : Arrays.equals(f.a.sha, f.b.sha) ? St.SAME : St.CHANGED;
            s.files.add(f);
        }
        // diff the changed text files in parallel
        s.files.parallelStream().filter(f -> f.st == St.CHANGED).forEach(BarCompare::diffFile);
        // moved / renamed: removed and added entries with identical content
        Map<String, Deque<FileDiff>> gone = new HashMap<>();
        for (FileDiff f : s.files) if (f.st == St.REMOVED && f.a.size > 0) gone.computeIfAbsent(hex(f.a.sha), k -> new ArrayDeque<>()).add(f);
        int moves = 0;
        for (FileDiff f : s.files) {
            if (f.st != St.ADDED || f.b.size == 0) continue;
            Deque<FileDiff> q = gone.get(hex(f.b.sha));
            if (q == null || q.isEmpty()) continue;
            FileDiff from = q.poll();
            f.moved = from.path; from.moved = f.path;
            f.note = "Moved or renamed, identical content. Previously: " + from.path.replace("!/", " > ");
            from.note = "Moved or renamed, identical content. Now: " + f.path.replace("!/", " > ");
            if (moves++ < 20) s.warnings.add("Moved/renamed (identical content): " + from.path.replace("!/", " > ") + "  ->  " + f.path.replace("!/", " > "));
        }
        if (moves > 20) s.warnings.add("... and " + (moves - 20) + " more moved/renamed files.");
    }
    static String hex(byte[] b) { StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02x", x)); return sb.toString(); }
    static String[] noise(String[] ls) {
        String[] out = new String[ls.length];
        for (int i = 0; i < ls.length; i++) {
            String l = ls[i];
            Matcher k = NOISE_KEY.matcher(l);
            if (k.matches()) l = k.group(1) + ":#";
            out[i] = NOISE_TS.matcher(l).replaceAll("#");
        }
        return out;
    }

    static void diffFile(FileDiff f) {
        try {
            if (f.a.binary || f.b.binary) { f.note = "Binary file changed (" + human(f.a.size) + " -> " + human(f.b.size) + ")."; return; }
            if (f.a.large || f.b.large) { f.note = "Text file larger than " + human(MAX_TEXT) + " changed (" + human(f.a.size) + " -> " + human(f.b.size) + "); line diff skipped."; return; }
            f.la = lines(decode(f.a.data));
            f.lb = lines(decode(f.b.data));
            f.diff = diff(f.la, f.lb, O.ignoreWs);
            f.add = f.diff.add; f.del = f.diff.del;
            if (O.ignoreBlank && f.add + f.del > 0) {
                // empty lines do not count: compare and count on the non-empty lines only
                Diff nb = diff(nonBlank(f.la), nonBlank(f.lb), O.ignoreWs);
                f.add = nb.add; f.del = nb.del;
                if (f.add == 0 && f.del == 0) { f.wsOnly = true; f.st = St.SAME; f.note = O.ignoreWs ? "Only spaces or empty lines differ." : "Only empty lines differ."; return; }
            }
            if (f.add == 0 && f.del == 0) {
                if (O.ignoreWs) { f.wsOnly = true; f.st = St.SAME; f.note = "Only whitespace differs."; }
                else f.note = "Only line endings or encoding differ (content lines are identical).";
            }
            if (f.diff.approx) f.note = "Very large change: shown as a block replace, not a minimal diff.";
            if (!O.strict && f.st == St.CHANGED && f.add + f.del > 0) {
                Diff d2 = diff(noise(f.la), noise(f.lb), O.ignoreWs);
                if (d2.add == 0 && d2.del == 0) {
                    f.st = St.SAME; f.noiseOnly = true;
                    f.note = "Only build timestamps or build metadata differ (ignored; use --strict to report them).";
                }
            }
        } catch (Throwable e) {
            f.note = "Could not diff: " + e;
        }
    }

    // ======================================================================
    // Reading BAR archives (recursively, in memory)
    static Arch readBar(Path p) throws Exception {
        Arch a = new Arch();
        a.path = p; a.size = Files.size(p); a.mtime = Files.getLastModifiedTime(p); a.sha = shaFile(p);
        ZipFile zf = openZip(p.toFile());
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    handle(in, e.getName(), "", a, 0, time(e));
                } catch (Exception ex) {
                    a.notes.add("Could not read entry " + e.getName() + ": " + ex.getMessage());
                }
            }
        } finally { zf.close(); }
        return a;
    }

    static ZipFile openZip(File f) throws IOException {
        try { return new ZipFile(f, StandardCharsets.UTF_8); }
        catch (ZipException e) {
            try { return new ZipFile(f, Charset.forName("IBM437")); }
            catch (Exception e2) { throw new IOException("Not a valid BAR/zip file (" + e.getMessage() + ")"); }
        }
    }

    static long time(ZipEntry e) {
        FileTime ft = e.getLastModifiedTime();
        return ft != null ? ft.toMillis() : e.getTime();
    }
    static void handle(InputStream in, String name, String prefix, Arch a, int depth, long t) throws Exception {
        name = name.replace('\\', '/');
        String full = prefix + name;
        if (ARCH.matcher(name).matches() && depth < MAX_DEPTH) {
            byte[] data = in.readAllBytes();
            if (data.length >= 4 && data[0] == 'P' && data[1] == 'K') {
                Arch sub = new Arch();
                try {
                    readNested(data, full + "!/", sub, depth + 1);
                    if (!sub.entries.isEmpty()) { a.entries.putAll(sub.entries); a.notes.addAll(sub.notes); a.conts.putAll(sub.conts); a.conts.put(full, t); return; }
                } catch (Exception ex) {
                    a.notes.add("Nested archive " + full + " could not be opened, compared as a whole file: " + ex.getMessage());
                }
            }
            Entry en = entry(new ByteArrayInputStream(data), name); en.time = t;
            a.entries.put(full, en);
            return;
        }
        Entry en = entry(in, name); en.time = t;
        a.entries.put(full, en);
    }

    static void readNested(byte[] data, String prefix, Arch a, int depth) throws Exception {
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(data), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                handle(z, e.getName(), prefix, a, depth, time(e));
            }
        } catch (ZipException | IllegalArgumentException streamProblem) {
            // Streaming reader cannot handle some layouts (e.g. STORED + data descriptor): use a temp file.
            a.entries.clear();
            Path tmp = Files.createTempFile("barcmp", ".zip");
            try {
                Files.write(tmp, data);
                try (ZipFile zf = openZip(tmp.toFile())) {
                    Enumeration<? extends ZipEntry> en = zf.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory()) continue;
                        try (InputStream in = zf.getInputStream(e)) { handle(in, e.getName(), prefix, a, depth, time(e)); }
                    }
                }
            } finally { Files.deleteIfExists(tmp); }
        }
    }

    static Entry entry(InputStream in, String name) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        Entry e = new Entry();
        boolean keep = true;
        e.binary = BIN_EXT.matcher(name).matches();
        if (e.binary) keep = false;
        ByteArrayOutputStream buf = keep ? new ByteArrayOutputStream(8192) : null;
        byte[] b = new byte[1 << 16];
        long total = 0; int n;
        boolean first = true, utf16 = false;
        while ((n = in.read(b)) > 0) {
            md.update(b, 0, n);
            if (keep) {
                if (first && n >= 2 && ((b[0] == (byte) 0xFF && b[1] == (byte) 0xFE) || (b[0] == (byte) 0xFE && b[1] == (byte) 0xFF))) utf16 = true;
                if (!utf16 && total < 8000) {
                    int lim = (int) Math.min(n, 8000 - total);
                    for (int i = 0; i < lim; i++) if (b[i] == 0) { e.binary = true; break; }
                }
                if (e.binary) { keep = false; buf = null; }
                else if (total + n > MAX_TEXT) { keep = false; buf = null; e.large = true; }
                else buf.write(b, 0, n);
            }
            first = false;
            total += n;
        }
        e.size = total;
        e.sha = md.digest();
        e.data = buf == null ? null : buf.toByteArray();
        if (e.data == null && !e.binary && !e.large) e.data = new byte[0];
        return e;
    }

    static String shaFile(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(Files.newInputStream(p), 1 << 16)) {
            byte[] b = new byte[1 << 16]; int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ======================================================================
    // Text helpers
    static String decode(byte[] d) {
        if (d == null) return "";
        if (d.length >= 2 && d[0] == (byte) 0xFF && d[1] == (byte) 0xFE) return new String(d, 2, d.length - 2, StandardCharsets.UTF_16LE);
        if (d.length >= 2 && d[0] == (byte) 0xFE && d[1] == (byte) 0xFF) return new String(d, 2, d.length - 2, StandardCharsets.UTF_16BE);
        int off = (d.length >= 3 && d[0] == (byte) 0xEF && d[1] == (byte) 0xBB && d[2] == (byte) 0xBF) ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(d, off, d.length - off)).toString();
        } catch (CharacterCodingException e) {
            return new String(d, off, d.length - off, StandardCharsets.ISO_8859_1);
        }
    }
    static String[] lines(String s) {
        if (s.isEmpty()) return new String[0];
        String[] l = s.split("\r\n|\n|\r", -1);
        if (l.length > 0 && l[l.length - 1].isEmpty()) l = Arrays.copyOf(l, l.length - 1);
        return l;
    }
    static String[] nonBlank(String[] ls) {
        List<String> out = new ArrayList<>(ls.length);
        for (String l : ls) if (!l.trim().isEmpty()) out.add(l);
        return out.toArray(new String[0]);
    }
    static String norm(String s) { return s.replaceAll("\\s+", " ").trim(); }
    static String mask(String s) {
        if (O.showSecrets || s == null) return s;
        return SECRET_INLINE.matcher(s).replaceAll("$1*****");
    }
    static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1 << 20) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        if (n < 1L << 30) return String.format(Locale.ROOT, "%.2f MB", n / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", n / 1073741824.0);
    }

    // ======================================================================
    // Line diff (Myers O(ND), common prefix/suffix trimmed first)
    static class Diff {
        int[] t = new int[64], ai = new int[64], bi = new int[64];  // t: 0 equal, 1 delete, 2 insert
        int n, add, del; boolean approx;
        void push(int type, int x, int y) {
            if (n == t.length) { int c = n * 2; t = Arrays.copyOf(t, c); ai = Arrays.copyOf(ai, c); bi = Arrays.copyOf(bi, c); }
            t[n] = type; ai[n] = x; bi[n] = y; n++;
            if (type == 1) del++; else if (type == 2) add++;
        }
    }

    static Diff diff(String[] a, String[] b, boolean ws) {
        HashMap<String, Integer> ids = new HashMap<>(Math.max(16, (a.length + b.length) * 2));
        int[] A = new int[a.length], B = new int[b.length];
        for (int i = 0; i < a.length; i++) A[i] = ids.computeIfAbsent(ws ? norm(a[i]) : a[i], k -> ids.size());
        for (int i = 0; i < b.length; i++) B[i] = ids.computeIfAbsent(ws ? norm(b[i]) : b[i], k -> ids.size());
        int n = A.length, m = B.length, p = 0, s = 0;
        while (p < n && p < m && A[p] == B[p]) p++;
        while (s < n - p && s < m - p && A[n - 1 - s] == B[m - 1 - s]) s++;
        Diff d = new Diff();
        for (int i = 0; i < p; i++) d.push(0, i, i);
        if (!myers(A, p, n - s, B, p, m - s, d)) {
            d.approx = true;
            for (int i = p; i < n - s; i++) d.push(1, i, -1);
            for (int j = p; j < m - s; j++) d.push(2, -1, j);
        }
        for (int i = 0; i < s; i++) d.push(0, n - s + i, m - s + i);
        return d;
    }

    static boolean myers(int[] A, int a0, int a1, int[] B, int b0, int b1, Diff out) {
        int N = a1 - a0, M = b1 - b0;
        if (N == 0) { for (int j = 0; j < M; j++) out.push(2, -1, b0 + j); return true; }
        if (M == 0) { for (int i = 0; i < N; i++) out.push(1, a0 + i, -1); return true; }
        int max = N + M, off = max + 1;
        int[] v = new int[2 * max + 3];
        List<int[]> trace = new ArrayList<>();
        for (int d = 0; d <= max; d++) {
            if (d > MAX_D) return false;
            int[] w = new int[2 * d + 1];
            System.arraycopy(v, off - d, w, 0, 2 * d + 1);
            trace.add(w);
            for (int k = -d; k <= d; k += 2) {
                int x = (k == -d || (k != d && v[off + k - 1] < v[off + k + 1])) ? v[off + k + 1] : v[off + k - 1] + 1;
                int y = x - k;
                while (x < N && y < M && A[a0 + x] == B[b0 + y]) { x++; y++; }
                v[off + k] = x;
                if (x >= N && y >= M) { backtrack(trace, N, M, a0, b0, out); return true; }
            }
        }
        return false;
    }

    static void backtrack(List<int[]> trace, int N, int M, int a0, int b0, Diff out) {
        int x = N, y = M;
        Diff rev = new Diff();
        for (int d = trace.size() - 1; d >= 0; d--) {
            if (d == 0) { while (x > 0 && y > 0) { rev.push(0, x - 1, y - 1); x--; y--; } break; }
            int[] w = trace.get(d);
            int k = x - y;
            boolean down = k == -d || (k != d && w[k - 1 + d] < w[k + 1 + d]);
            int pk = down ? k + 1 : k - 1;
            int px = w[pk + d], py = px - pk;
            while (x > px && y > py) { rev.push(0, x - 1, y - 1); x--; y--; }
            if (down) rev.push(2, -1, y - 1); else rev.push(1, x - 1, -1);
            x = px; y = py;
        }
        for (int i = rev.n - 1; i >= 0; i--) {
            int t = rev.t[i];
            out.push(t, t == 2 ? -1 : a0 + rev.ai[i], t == 1 ? -1 : b0 + rev.bi[i]);
        }
    }

    // A line of a unified diff: type ' ', '-', '+', or '@' (hunk header)
    static class DL { char t; int an, bn; String s; DL(char t, int an, int bn, String s) { this.t = t; this.an = an; this.bn = bn; this.s = s; } }

    static List<DL> hunks(FileDiff f, int maxLines) {
        Diff d = f.diff; List<DL> out = new ArrayList<>();
        if (d == null) return out;
        int C = O.context;
        List<Integer> ch = new ArrayList<>();
        for (int i = 0; i < d.n; i++) if (d.t[i] != 0) ch.add(i);
        int i = 0, shown = 0;
        while (i < ch.size()) {
            int s = Math.max(0, ch.get(i) - C), e = Math.min(d.n - 1, ch.get(i) + C);
            while (i + 1 < ch.size() && ch.get(i + 1) - C <= e + 1) { i++; e = Math.min(d.n - 1, ch.get(i) + C); }
            i++;
            int oa = -1, ob = -1, na = 0, nb = 0;
            for (int j = s; j <= e; j++) {
                if (d.t[j] != 2) { if (oa < 0) oa = d.ai[j]; na++; }
                if (d.t[j] != 1) { if (ob < 0) ob = d.bi[j]; nb++; }
            }
            if (oa < 0) oa = nextIdx(d, s, true); if (ob < 0) ob = nextIdx(d, s, false);
            out.add(new DL('@', 0, 0, "@@ -" + (na == 0 ? oa : oa + 1) + "," + na + " +" + (nb == 0 ? ob : ob + 1) + "," + nb + " @@"));
            for (int j = s; j <= e; j++) {
                int t = d.t[j];
                if (t == 0) out.add(new DL(' ', d.ai[j] + 1, d.bi[j] + 1, f.lb[d.bi[j]]));
                else if (t == 1) out.add(new DL('-', d.ai[j] + 1, 0, f.la[d.ai[j]]));
                else out.add(new DL('+', 0, d.bi[j] + 1, f.lb[d.bi[j]]));
                if (++shown >= maxLines) { out.add(new DL('@', 0, 0, "... diff truncated after " + maxLines + " lines ...")); return out; }
            }
        }
        return out;
    }
    static int nextIdx(Diff d, int from, boolean a) {
        int last = 0;
        for (int j = from; j < d.n; j++) { int v = a ? d.ai[j] : d.bi[j]; if (v >= 0) return v; }
        for (int j = from; j >= 0; j--) { int v = a ? d.ai[j] : d.bi[j]; if (v >= 0) { last = v + 1; break; } }
        return last;
    }

    // ======================================================================
    // Properties files and broker.xml overrides
    static Props readProps(Path p) throws IOException {
        Props pr = new Props();
        pr.path = p; pr.size = Files.size(p); pr.mtime = Files.getLastModifiedTime(p);
        try { pr.sha = shaFile(p); } catch (Exception e) { pr.sha = "?"; }
        String[] ls = lines(decode(Files.readAllBytes(p)));
        String fname = p.getFileName().toString();
        for (int i = 0; i < ls.length; i++) {
            int lineNo = i + 1;
            String line = stripLeading(ls[i]);
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue;
            // continuation lines: odd number of trailing backslashes
            while (endsWithOddBackslash(line) && i + 1 < ls.length) {
                line = line.substring(0, line.length() - 1) + stripLeading(ls[++i]);
            }
            int sep = sepIndex(line);
            String k, v;
            if (sep < 0) { k = line.trim(); v = ""; }
            else { k = line.substring(0, sep).trim(); v = line.substring(sep + 1).trim(); }
            k = unescape(k);
            if (k.isEmpty()) continue;
            if (pr.map.containsKey(k))
                pr.warnings.add(fname + ": duplicate key '" + k + "' on lines " + pr.line.get(k) + " and " + lineNo + " (the last one wins).");
            pr.map.put(k, v);
            pr.line.put(k, lineNo);
        }
        return pr;
    }
    static String stripLeading(String s) { int i = 0; while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; return s.substring(i); }
    static boolean endsWithOddBackslash(String s) { int c = 0; for (int i = s.length() - 1; i >= 0 && s.charAt(i) == '\\'; i--) c++; return c % 2 == 1; }
    static int sepIndex(String s) {
        // ACE override keys can contain spaces (node names), so split on the first unescaped '=' (or ':' if no '=')
        int colon = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') { i++; continue; }
            if (c == '=') return i;
            if (c == ':' && colon < 0) colon = i;
        }
        return colon;
    }
    static String unescape(String k) { return k.replace("\\=", "=").replace("\\:", ":").replace("\\ ", " ").replace("\\#", "#").replace("\\!", "!"); }

    /** All configurable properties of one BAR, keyed by flow setting (not by which broker.xml holds it). */
    static class Ov {
        LinkedHashMap<String, String> vals = new LinkedHashMap<>();   // setting -> override value (null = not overridden)
        Map<String, List<String>> locs = new HashMap<>();             // setting -> broker.xml files that set it
        Map<String, String> conflicts = new LinkedHashMap<>();        // setting -> "location=value; location=value"
        Map<String, Integer> strays = new LinkedHashMap<>();          // location -> settings for flows that are not in it
    }
    static final Pattern FLOW_FILE = Pattern.compile("(?i).+\\.(cmf|msgflow|subflow)$");
    static Ov overridesFull(Map<String, Entry> entries) {
        Ov o = new Ov();
        Map<String, Map<String, String>> byLoc = new LinkedHashMap<>();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            String p = e.getKey();
            if (!p.toLowerCase(Locale.ROOT).endsWith("broker.xml") || e.getValue().data == null) continue;
            int cut = p.toLowerCase(Locale.ROOT).endsWith("meta-inf/broker.xml") ? p.length() - "META-INF/broker.xml".length() : p.length() - "broker.xml".length();
            String dir = p.substring(0, cut);
            String loc = dir.isEmpty() ? "BAR" : dir.replaceAll("!/$", "").replace("!/", " > ");
            // flows that really are in this application / library (direct contents only)
            Set<String> here = new HashSet<>();
            for (String k : entries.keySet()) {
                if (!k.startsWith(dir) || k.substring(dir.length()).contains("!/") || !FLOW_FILE.matcher(k).matches()) continue;
                String rel = k.substring(dir.length()), base = rel.substring(rel.lastIndexOf('/') + 1);
                here.add(base.substring(0, base.lastIndexOf('.')).toLowerCase(Locale.ROOT));
                here.add(rel.substring(0, rel.lastIndexOf('.')).replace('/', '.').toLowerCase(Locale.ROOT));
            }
            Matcher cm = CFG_PROP.matcher(decode(e.getValue().data));
            int stray = 0;
            while (cm.find()) {
                String uri = null, ov = null;
                Matcher am = XML_ATTR.matcher(cm.group(1));
                while (am.find()) {
                    String name = am.group(1), val = am.group(3) != null ? am.group(3) : am.group(4);
                    if (name.equalsIgnoreCase("uri")) uri = xmlUnescape(val);
                    else if (name.equalsIgnoreCase("override")) ov = xmlUnescape(val);
                }
                if (uri == null) continue;
                String flow = uri.contains("#") ? uri.substring(0, uri.indexOf('#')) : uri, simple = flow.substring(flow.lastIndexOf('.') + 1);
                boolean owned = dir.isEmpty() || here.isEmpty() || here.contains(simple.toLowerCase(Locale.ROOT)) || here.contains(flow.toLowerCase(Locale.ROOT));
                if (!owned) { stray++; continue; }
                o.locs.computeIfAbsent(uri, k -> new ArrayList<>()).add(loc);
                byLoc.computeIfAbsent(uri, k -> new LinkedHashMap<>()).put(loc, ov);
                if (!o.vals.containsKey(uri) || (o.vals.get(uri) == null && ov != null)) o.vals.put(uri, ov);
            }
            if (stray > 0) o.strays.put(loc, stray);
        }
        for (Map.Entry<String, Map<String, String>> e : byLoc.entrySet()) {
            Set<String> distinct = new HashSet<>();
            for (String v : e.getValue().values()) distinct.add(v == null ? "\u0000" : v);
            if (distinct.size() > 1) {
                StringBuilder b = new StringBuilder();
                for (Map.Entry<String, String> lv : e.getValue().entrySet())
                    b.append(b.length() == 0 ? "" : "; ").append(lv.getKey()).append(" = ").append(lv.getValue() == null ? "(not overridden)" : lv.getValue());
                o.conflicts.put(e.getKey(), b.toString());
            }
        }
        return o;
    }
    static LinkedHashMap<String, String> overrides(Map<String, Entry> entries) { return overridesFull(entries).vals; }
    static LinkedHashMap<String, String> overridesScoped_unused(Map<String, Entry> entries) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            String p = e.getKey();
            if (!p.toLowerCase(Locale.ROOT).endsWith("broker.xml") || e.getValue().data == null) continue;
            String scope = p.equalsIgnoreCase("META-INF/broker.xml") ? "" : p.substring(0, p.length() - "broker.xml".length()) + " :: ";
            Matcher cm = CFG_PROP.matcher(decode(e.getValue().data));
            while (cm.find()) {
                String uri = null, ov = null;
                Matcher am = XML_ATTR.matcher(cm.group(1));
                while (am.find()) {
                    String name = am.group(1), val = am.group(3) != null ? am.group(3) : am.group(4);
                    if (name.equalsIgnoreCase("uri")) uri = xmlUnescape(val);
                    else if (name.equalsIgnoreCase("override")) ov = xmlUnescape(val);
                }
                if (uri != null) m.put(scope + uri, ov);
            }
        }
        return m;
    }
    static String xmlUnescape(String s) {
        return s.replace("&lt;", "\u003c").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#10;", "\n").replace("&#13;", "\r").replace("&amp;", "&");
    }

    /**
     * Final deployed values: each configurable property of the BAR (broker.xml), with the
     * properties-file value applied on top when the file overrides it.
     */
    static Eff effective(Service s, PropPair p) {
        Eff e = new Eff(); e.name = p.dispName;
        Map<String, String[]> A = effMap(s.ovA, p.a == null ? null : p.a.map, s.A != null || s.prevBar == null ? s.A != null : false);
        Map<String, String[]> B = effMap(s.ovB, p.b == null ? null : p.b.map, s.B != null);
        Set<String> all = new TreeSet<>((x, y) -> { int c = x.compareToIgnoreCase(y); return c != 0 ? c : x.compareTo(y); });
        all.addAll(A.keySet()); all.addAll(B.keySet());
        for (String k : all) {
            KV kv = new KV(); kv.key = k;
            String[] a = A.get(k), b = B.get(k);
            kv.inA = a != null; kv.inB = b != null;
            kv.a = a == null ? null : a[0]; kv.b = b == null ? null : b[0];
            kv.srcA = a == null ? "" : a[1]; kv.srcB = b == null ? "" : b[1];
            kv.st = !kv.inA ? St.ADDED : !kv.inB ? St.REMOVED : Objects.equals(kv.a, kv.b) ? St.SAME : St.CHANGED;
            kv.secret = SECRET_KEY.matcher(k).matches();
            e.kv.add(kv);
        }
        return e;
    }
    static Map<String, String[]> effMap(Map<String, String> ov, Map<String, String> props, boolean present) {
        Map<String, String[]> m = new LinkedHashMap<>();
        if (!present) return m;
        Set<String> used = new HashSet<>();
        for (Map.Entry<String, String> e : ov.entrySet()) {
            String scoped = e.getKey(), uri = scoped.contains(" :: ") ? scoped.substring(scoped.indexOf(" :: ") + 4) : scoped;
            String hit = null;
            if (props != null) {
                if (props.containsKey(uri)) hit = uri;
                else for (String k : props.keySet()) if (uri.endsWith(k) || k.endsWith(uri) || uri.equalsIgnoreCase(k)) { hit = k; break; }
            }
            if (hit != null) { used.add(hit); m.put(scoped, new String[]{props.get(hit), "properties file"}); }
            else if (e.getValue() != null) m.put(scoped, new String[]{e.getValue(), "BAR"});
            else m.put(scoped, new String[]{null, "flow default"});
        }
        if (props != null) for (Map.Entry<String, String> e : props.entrySet())
            if (!used.contains(e.getKey())) m.put(e.getKey(), new String[]{e.getValue(), "properties file (no match in BAR)"});
        return m;
    }

    /** One review line per BAR for broker.xml files that hold settings of flows they do not contain. */
    static void strayNote(Service s, String side, Ov o) {
        if (o.strays.isEmpty()) return;
        int total = 0; for (int v : o.strays.values()) total += v;
        List<String> where = new ArrayList<>(o.strays.keySet());
        s.warnings.add(side + ": " + where.size() + " broker.xml file(s) contain " + total + " setting(s) for flows that are not in that application/library"
                + " (most likely copied there by an earlier override step); these are not compared. Where: "
                + String.join("; ", where.subList(0, Math.min(6, where.size()))) + (where.size() > 6 ? "; ..." : ""));
    }
    /** One review line per BAR for settings that have different values in different broker.xml files. */
    static void conflictNote(Service s, String side, Ov o) {
        if (o.conflicts.isEmpty()) return;
        List<String> ex = new ArrayList<>();
        for (Map.Entry<String, String> e : o.conflicts.entrySet()) { if (ex.size() == 3) break; ex.add(e.getKey() + " (" + mask(e.getValue()) + ")"); }
        s.warnings.add(side + ": " + o.conflicts.size() + " setting(s) have different values in different broker.xml files (marked Conflict in the tables), e.g. "
                + String.join("; ", ex) + (o.conflicts.size() > 3 ? "; ..." : ""));
    }

    static void tagKV(Service s, List<KV> list) {
        for (KV k : list) { k.loc = s.ovLoc.get(k.key); k.conflict = s.ovConflict.contains(k.key); }
    }

    static List<KV> compareMaps(Map<String, String> a, Map<String, String> b) {
        List<KV> out = new ArrayList<>();
        // sorted case-insensitively, but keys differing only by case stay separate
        Set<String> all = new TreeSet<>((x, y) -> { int c = x.compareToIgnoreCase(y); return c != 0 ? c : x.compareTo(y); });
        all.addAll(a.keySet()); all.addAll(b.keySet());
        for (String k : all) {
            KV kv = new KV(); kv.key = k;
            kv.inA = a.containsKey(k); kv.inB = b.containsKey(k);
            kv.a = a.get(k); kv.b = b.get(k);
            kv.st = !kv.inA ? St.ADDED : !kv.inB ? St.REMOVED : Objects.equals(kv.a, kv.b) ? St.SAME : St.CHANGED;
            kv.secret = SECRET_KEY.matcher(k).matches();
            out.add(kv);
        }
        return out;
    }

    static void crossCheck(Service s) {
        for (PropPair p : s.props) {
            if (p.a != null) for (String w : p.a.warnings) s.warnings.add("Previous " + w);
            if (p.b != null) for (String w : p.b.warnings) s.warnings.add("Current " + w);
        }
        // current properties keys that do not exist in the current BAR's broker.xml
        if (s.B != null) {
            Map<String, String> cur = s.ovB;
            if (!cur.isEmpty()) {
                List<String> uris = new ArrayList<>(cur.keySet());
                Set<String> uriSet = new HashSet<>(uris);
                for (PropPair p : s.props) {
                    if (p.b == null) continue;
                    List<String> missing = new ArrayList<>();
                    for (String k : p.b.map.keySet()) {
                        if (uriSet.contains(k)) continue;
                        boolean ok = false;
                        for (String u : uris) if (u.endsWith(k) || k.endsWith(u) || u.equalsIgnoreCase(k)) { ok = true; break; }
                        if (!ok) missing.add(k);
                    }
                    if (!missing.isEmpty())
                        s.warnings.add(p.name + ": " + missing.size() + " key(s) not found as a configurable property in the current BAR (check spelling / flow or node renamed): "
                                + String.join(", ", missing.subList(0, Math.min(15, missing.size()))) + (missing.size() > 15 ? ", ..." : ""));
                }
            }
        }
        for (PropPair p : s.props) {
            if (p.b == null) continue;
            for (Map.Entry<String, String> e : p.b.map.entrySet())
                if (e.getValue().isEmpty())
                    s.warnings.add(p.name + ": key '" + e.getKey() + "' has an empty value.");
        }
        boolean barSame = s.A != null && s.B != null && s.count(St.CHANGED) + s.count(St.ADDED) + s.count(St.REMOVED) == 0 && s.ovChanges() == 0;
        if (barSame && s.propChanges() > 0) s.warnings.add("BAR contents are identical; only the properties file changed.");
        if (s.A != null) for (String n : s.A.notes) s.warnings.add("Previous BAR: " + n);
        if (s.B != null) for (String n : s.B.notes) s.warnings.add("Current BAR: " + n);
    }

    // ======================================================================
    // Console output
    static void say(String s) { if (!O.quiet) OUT.accept(s); }

    static void printService(Service s) {
        if (O.quiet) return;
        say("\n==================================================================");
        say(" " + s.type().toUpperCase(Locale.ROOT) + ": " + s.name + "   [" + (s.errors.isEmpty() ? s.differs() ? "DIFFERENCES" : "IDENTICAL" : "ERROR") + "]");
        say("==================================================================");
        if (s.prevBar != null || s.currBar != null) {
            say("  Previous     : " + (s.A != null ? s.A.path + "  (" + human(s.A.size) + ", sha256 " + s.A.sha.substring(0, 12) + "...)" : s.prevBar == null ? "-" : s.prevBar));
            say("  Current      : " + (s.B != null ? s.B.path + "  (" + human(s.B.size) + ", sha256 " + s.B.sha.substring(0, 12) + "...)" : s.currBar == null ? "-" : s.currBar));
        }
        for (String e : s.errors) say("  ERROR: " + e);
        if (!s.apps.isEmpty()) {
            say("  Applications / libraries in the BAR:");
            for (AppSum a : s.apps)
                say("     " + pad("[" + a.st + "]", 10) + pad(a.name, 40) + " " + pad(a.type, 15)
                        + String.format(" %d changed, %d added, %d removed, %d unchanged", a.chg, a.add, a.del, a.same)
                        + (a.da.isEmpty() && a.db.isEmpty() ? "" : "   built " + (a.da.isEmpty() ? "-" : a.da) + " -> " + (a.db.isEmpty() ? "-" : a.db)));
        }
        if (s.kind == Kind.FILE && !s.files.isEmpty()) {
            FileDiff f = s.files.get(0);
            say("  File         : " + f.st + (f.diff != null ? "  (+" + f.add + " -" + f.del + ")" : f.note != null ? "  (" + f.note + ")" : ""));
        } else if (!s.files.isEmpty()) {
            say(String.format("  Files        : %d changed, %d added, %d removed, %d unchanged",
                    s.count(St.CHANGED), s.count(St.ADDED), s.count(St.REMOVED), s.count(St.SAME)));
            int shown = 0, total = 0;
            for (St st : new St[]{St.CHANGED, St.ADDED, St.REMOVED})
                for (FileDiff f : s.files) if (f.st == st) {
                    total++;
                    if (shown++ < CONSOLE_LIST)
                        say("     " + pad("[" + st + "]", 10) + pad(riskName(f.risk), 7) + (f.unexp ? "UNEXPECTED " : "") + f.path
                                + (st == St.CHANGED ? (f.diff != null ? "  (+" + f.add + " -" + f.del + ")" : "  (" + f.note + ")") : f.moved != null ? "  (moved)" : ""));
                }
            if (total > CONSOLE_LIST) say("     ... and " + (total - CONSOLE_LIST) + " more (see report)");
        }
        if (!s.overrides.isEmpty() && s.ovChanges() > 0) {
            say("  broker.xml deployment properties: " + s.ovChanges() + " difference(s)");
            printKV(s.overrides);
        }
        for (Eff e : s.effs) {
            int c = 0; for (KV k : e.kv) if (k.st != St.SAME) c++;
            if (c == 0) continue;
            say("  Final deployed values (BAR + " + e.name + "): " + c + " difference(s)");
            printKV(e.kv);
        }
        for (PropPair p : s.props) {
            int c = 0; for (KV k : p.diff) if (k.st != St.SAME) c++;
            say("  Properties   : " + p.name + "  -> " + (c == 0 ? "identical" : c + " difference(s)")
                    + "  (" + (p.a == null ? 0 : p.a.map.size()) + " -> " + (p.b == null ? 0 : p.b.map.size()) + " keys)");
            printKV(p.diff);
        }
        if (!s.warnings.isEmpty()) {
            say("  Review:");
            for (String w : s.warnings) say("     ! " + mask(w));
        }
        say("  Time: " + s.millis + " ms");
    }
    static void printKV(List<KV> list) {
        int shown = 0, total = 0;
        for (KV k : list) {
            if (k.st == St.SAME) continue;
            total++;
            if (shown++ >= CONSOLE_LIST) continue;
            String a = val(k, k.a, k.inA), b = val(k, k.b, k.inB);
            String r = pad(riskName(k.risk), 7) + (k.unexp ? "UNEXPECTED " : "");
            if (k.st == St.CHANGED) say("     [CHANGED] " + r + k.key + " : " + a + "  ->  " + b);
            else if (k.st == St.ADDED) say("     [ADDED]   " + r + k.key + " = " + b);
            else say("     [REMOVED] " + r + k.key + " (was " + a + ")");
        }
        if (total > CONSOLE_LIST) say("     ... and " + (total - CONSOLE_LIST) + " more (see report)");
    }
    static String val(KV k, String v, boolean present) {
        if (!present) return "-";
        if (v == null) return k.srcA != null ? "(default set in the flow)" : "(not overridden)";
        if (k.secret && !O.showSecrets) return v.isEmpty() ? "(empty)" : "*****";
        return v.isEmpty() ? "(empty)" : mask(v);
    }
    static String pad(String s, int n) { StringBuilder b = new StringBuilder(s); while (b.length() < n) b.append(' '); return b.toString(); }

    // ======================================================================
    // Text report
    static String text(List<Service> services) {
        StringBuilder sb = new StringBuilder();
        sb.append("RELEASE COMPARE REPORT (BarCompare ").append(VERSION).append(")  ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append('\n');
        if (O.ignoreWs) sb.append("Whitespace-only differences ignored\n");
        for (Service s : services) {
            sb.append("\n======== ").append(s.name).append(" ========\n");
            if (s.A != null) sb.append("Previous: ").append(s.A.path).append("  sha256 ").append(s.A.sha).append('\n');
            if (s.B != null) sb.append("Current : ").append(s.B.path).append("  sha256 ").append(s.B.sha).append('\n');
            for (String e : s.errors) sb.append("ERROR: ").append(e).append('\n');
            for (String w : s.warnings) sb.append("REVIEW: ").append(mask(w)).append('\n');
            if (!s.apps.isEmpty()) {
                sb.append("\n--- Applications / libraries\n");
                for (AppSum a : s.apps)
                    sb.append(String.format("[%s] %s (%s): %d changed, %d added, %d removed, %d unchanged; built %s -> %s%n", a.st, a.name, a.type, a.chg, a.add, a.del, a.same,
                            a.da.isEmpty() ? "-" : a.da, a.db.isEmpty() ? "-" : a.db));
            }
            for (PropPair p : s.props) {
                sb.append("\n--- Properties ").append(p.name).append('\n');
                for (KV k : p.diff) if (k.st != St.SAME) sb.append(kvText(k)).append('\n');
            }
            for (Eff e : s.effs) {
                boolean any = false; for (KV k : e.kv) if (k.st != St.SAME) any = true;
                if (!any) continue;
                sb.append("\n--- Final deployed values (BAR + ").append(e.name).append(")\n");
                for (KV k : e.kv) if (k.st != St.SAME) sb.append(kvText(k)).append("   [").append(k.srcA).append(" -> ").append(k.srcB).append("]\n");
            }
            if (s.ovChanges() > 0) {
                sb.append("\n--- broker.xml deployment properties\n");
                for (KV k : s.overrides) if (k.st != St.SAME) sb.append(kvText(k)).append('\n');
            }
            for (FileDiff f : s.files) {
                if (f.st == St.SAME) continue;
                sb.append("\n[").append(f.st).append(", ").append(riskName(f.risk)).append(f.unexp ? ", UNEXPECTED" : "").append("] ").append(f.path).append('\n');
                if (f.note != null) sb.append("    ").append(f.note).append('\n');
                if (f.diff != null) {
                    sb.append("--- previous/").append(f.path).append("\n+++ current/").append(f.path).append('\n');
                    for (DL l : hunks(f, Integer.MAX_VALUE)) sb.append(l.t == '@' ? "" : String.valueOf(l.t)).append(mask(l.s)).append('\n');
                }
            }
        }
        return sb.toString();
    }
    static String kvText(KV k) {
        return "[" + riskName(k.risk) + (k.unexp ? ", UNEXPECTED" : "") + "] " + kvText0(k);
    }
    static String kvText0(KV k) {
        String a = val(k, k.a, k.inA), b = val(k, k.b, k.inB);
        switch (k.st) {
            case CHANGED: return "[CHANGED] " + k.key + " : " + a + "  ->  " + b;
            case ADDED: return "[ADDED]   " + k.key + " = " + b;
            default: return "[REMOVED] " + k.key + " (was " + a + ")";
        }
    }

    // ======================================================================
    // HTML report: an interactive viewer (summary, collapsible folder tree,
    // side-by-side diff) with every result embedded as JSON. Opens offline.
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final int MAX_EMBED_LINES = 400_000;   // per changed file (both sides together)

    static String html(List<Service> services) {
        StringBuilder j = new StringBuilder(1 << 16);
        j.append('{');
        jk(j, "generated"); q(j, LocalDateTime.now().format(TS)); j.append(',');
        jk(j, "prev"); q(j, PREV_LABEL); j.append(',');
        jk(j, "curr"); q(j, CURR_LABEL); j.append(',');
        jk(j, "prevPath"); q(j, PREV_PATH); j.append(',');
        jk(j, "currPath"); q(j, CURR_PATH); j.append(',');
        jk(j, "prevDir"); q(j, PREV_DIR); j.append(',');
        jk(j, "currDir"); q(j, CURR_DIR); j.append(',');
        jk(j, "ws"); j.append(O.ignoreWs).append(',');
        jk(j, "secrets"); j.append(O.showSecrets).append(',');
        jk(j, "ignored"); qs(j, O.ignoreGlobs); j.append(',');
        jk(j, "version"); q(j, VERSION); j.append(',');
        jk(j, "strict"); j.append(O.strict).append(',');
        jk(j, "metaOnly"); j.append(O.metaOnlyBroker).append(',');
        jk(j, "blank"); j.append(O.ignoreBlank).append(',');
        jk(j, "settings"); q(j, O.settingsUsed); j.append(',');
        jk(j, "expect"); q(j, O.expect == null ? null : Paths.get(O.expect).toAbsolutePath().normalize().toString()); j.append(',');
        jk(j, "items"); j.append('[');
        for (int i = 0; i < services.size(); i++) { if (i > 0) j.append(','); item(j, services.get(i)); }
        j.append("]}");
        StringBuilder page = new StringBuilder(j.length() + 200_000);
        for (String line : VIEWER) {
            if (line.equals("\u003c!--DATA-->")) page.append("\u003cscript type=\"application/json\" id=\"bc-data\">").append(j).append("\u003c/script>");
            else page.append(line);
            page.append('\n');
        }
        return page.toString();
    }

    static void item(StringBuilder j, Service s) {
        j.append('{');
        jk(j, "kind"); q(j, s.kind == Kind.ARCHIVE ? "archive" : s.kind == Kind.PROPS ? "props" : "file"); j.append(',');
        jk(j, "name"); q(j, s.dispName.isEmpty() ? s.name : s.dispName); j.append(',');
        jk(j, "ver"); q(j, s.dispVer); j.append(',');
        jk(j, "dir"); q(j, s.dir); j.append(',');
        if (s.kind == Kind.PROPS && !s.props.isEmpty()) {
            PropPair p = s.props.get(0);
            jk(j, "a"); meta(j, p.a, true); j.append(',');
            jk(j, "b"); meta(j, p.b, false); j.append(',');
        } else {
            jk(j, "a"); meta(j, s.A, s.prevBar, true); j.append(',');
            jk(j, "b"); meta(j, s.B, s.currBar, false); j.append(',');
        }
        jk(j, "identical"); j.append(s.A != null && s.B != null && s.A.sha != null && s.A.sha.equals(s.B.sha)).append(',');
        jk(j, "errors"); qs(j, s.errors); j.append(',');
        List<String> rv = new ArrayList<>(); for (String w : s.warnings) rv.add(mask(w));
        jk(j, "review"); qs(j, rv); j.append(',');
        jk(j, "ovr"); kvs(j, s.overrides); j.append(',');
        jk(j, "risk"); q(j, String.valueOf(s.risk)); j.append(',');
        jk(j, "conts"); j.append('[');
        {
            TreeSet<String> cs = new TreeSet<>();
            if (s.A != null) cs.addAll(s.A.conts.keySet());
            if (s.B != null) cs.addAll(s.B.conts.keySet());
            boolean first = true;
            for (String c : cs) {
                if (!first) j.append(','); first = false;
                j.append('{'); jk(j, "p"); q(j, c); j.append(',');
                jk(j, "a"); q(j, s.A == null ? "" : fmt(s.A.conts.get(c))); j.append(',');
                jk(j, "b"); q(j, s.B == null ? "" : fmt(s.B.conts.get(c))); j.append('}');
            }
        }
        j.append("],");
        jk(j, "high"); j.append(s.high).append(',');
        jk(j, "unexpected"); j.append(s.unexpected).append(',');
        jk(j, "eff"); j.append('[');
        for (int i = 0; i < s.effs.size(); i++) {
            if (i > 0) j.append(',');
            j.append('{'); jk(j, "name"); q(j, s.effs.get(i).name); j.append(','); jk(j, "kv"); kvs(j, s.effs.get(i).kv); j.append('}');
        }
        j.append("],");
        jk(j, "props"); j.append('[');
        for (int i = 0; i < s.props.size(); i++) {
            PropPair p = s.props.get(i);
            if (i > 0) j.append(',');
            j.append('{');
            jk(j, "name"); q(j, p.dispName); j.append(',');
            jk(j, "ver"); q(j, p.dispVer); j.append(',');
            jk(j, "a"); meta(j, p.a, true); j.append(',');
            jk(j, "b"); meta(j, p.b, false); j.append(',');
            jk(j, "kv"); kvs(j, p.diff);
            j.append('}');
        }
        j.append("],");
        jk(j, "files"); j.append('[');
        for (int i = 0; i < s.files.size(); i++) { if (i > 0) j.append(','); file(j, s.files.get(i)); }
        j.append("]}");
    }

    static void file(StringBuilder j, FileDiff f) {
        j.append('{');
        jk(j, "path"); q(j, f.path); j.append(',');
        jk(j, "st"); q(j, f.st.name());
        if (f.st != St.SAME) { j.append(','); jk(j, "risk"); q(j, String.valueOf(f.risk)); }
        if (f.unexp) j.append(",\"unexp\":true");
        if (f.moved != null) { j.append(','); jk(j, "moved"); q(j, f.moved); }
        if (f.a != null) { j.append(",\"sa\":").append(f.a.size); if (f.a.binary) j.append(",\"ba\":true"); if (f.a.time >= 0) { j.append(','); jk(j, "ta"); q(j, fmt(f.a.time)); } }
        if (f.b != null) { j.append(",\"sb\":").append(f.b.size); if (f.b.binary) j.append(",\"bb\":true"); if (f.b.time >= 0) { j.append(','); jk(j, "tb"); q(j, fmt(f.b.time)); } }
        String note = f.note;
        if (f.st == St.CHANGED && f.diff != null) {
            j.append(",\"add\":").append(f.add).append(",\"del\":").append(f.del);
            if (f.diff.approx) j.append(",\"approx\":true");
            if (f.la.length + f.lb.length <= MAX_EMBED_LINES) {
                j.append(','); jk(j, "la"); lines(j, f.la, f.la.length);
                j.append(','); jk(j, "lb"); lines(j, f.lb, f.lb.length);
                j.append(','); jk(j, "runs"); j.append('[');
                Diff d = f.diff; int run = 0, cur = -1; boolean first = true;
                for (int i = 0; i <= d.n; i++) {
                    int t = i < d.n ? d.t[i] : -2;
                    if (t == cur) { run++; continue; }
                    if (cur >= 0) { if (!first) j.append(','); first = false; j.append('[').append(cur).append(',').append(run).append(']'); }
                    cur = t; run = 1;
                }
                j.append(']');
            } else note = (note == null ? "" : note + " ") + "File too large to show line by line in the report (" + f.la.length + " -> " + f.lb.length + " lines); use the text report.";
        } else if (f.st == St.ADDED || f.st == St.REMOVED) {
            Entry e = f.st == St.ADDED ? f.b : f.a;
            if (e != null && !e.binary && !e.large && e.data != null) {
                String[] ls = lines(decode(e.data));
                j.append(','); jk(j, "lines"); lines(j, ls, Math.min(ls.length, MAX_NEW_FILE_LINES));
                j.append(",\"total\":").append(ls.length);
            }
        }
        if (note != null) { j.append(','); jk(j, "note"); q(j, note); }
        j.append('}');
    }

    static void lines(StringBuilder j, String[] ls, int n) {
        j.append('[');
        for (int i = 0; i < n; i++) { if (i > 0) j.append(','); q(j, mask(ls[i])); }
        j.append(']');
    }
    static void kvs(StringBuilder j, List<KV> list) {
        j.append('[');
        for (int i = 0; i < list.size(); i++) {
            KV k = list.get(i);
            if (i > 0) j.append(',');
            j.append('{');
            jk(j, "key"); q(j, k.key); j.append(',');
            jk(j, "a"); q(j, val(k, k.a, k.inA)); j.append(',');
            jk(j, "b"); q(j, val(k, k.b, k.inB)); j.append(',');
            jk(j, "st"); q(j, k.st.name()); j.append(',');
            jk(j, "secret"); j.append(k.secret).append(',');
            jk(j, "risk"); q(j, String.valueOf(k.risk));
            if (k.unexp) j.append(",\"unexp\":true");
            if (k.srcA != null) { j.append(','); jk(j, "srcA"); q(j, k.srcA); j.append(','); jk(j, "srcB"); q(j, k.srcB); }
            if (k.loc != null) { j.append(','); jk(j, "loc"); q(j, k.loc); }
            if (k.conflict) j.append(",\"conf\":true");
            j.append('}');
        }
        j.append(']');
    }
    static void meta(StringBuilder j, Arch a, Path p, boolean prev) {
        if (a != null) { meta(j, relOf(a.path, prev), a.size, a.mtime, a.sha); return; }
        if (p == null) { j.append("null"); return; }
        long size = -1; FileTime mt = null;
        try { size = Files.size(p); mt = Files.getLastModifiedTime(p); } catch (IOException ignore) { }
        meta(j, relOf(p, prev), size, mt, null);
    }
    static void meta(StringBuilder j, Props p, boolean prev) {
        if (p == null) { j.append("null"); return; }
        meta(j, relOf(p.path, prev), p.size, p.mtime, p.sha);
    }
    static void meta(StringBuilder j, String rel, long size, FileTime mt, String sha) {
        j.append('{');
        jk(j, "rel"); q(j, rel); j.append(',');
        jk(j, "size"); j.append(Math.max(0, size)).append(',');
        jk(j, "mtime"); q(j, mt == null ? "" : LocalDateTime.ofInstant(mt.toInstant(), ZoneId.systemDefault()).format(TS)); j.append(',');
        jk(j, "sha"); q(j, sha);
        j.append('}');
    }
    static void jk(StringBuilder j, String k) { q(j, k); j.append(':'); }
    static void qs(StringBuilder j, List<String> list) {
        j.append('[');
        for (int i = 0; i < list.size(); i++) { if (i > 0) j.append(','); q(j, list.get(i)); }
        j.append(']');
    }
    /** JSON string, safe inside an HTML script element (no "\u003c", ">", "&" or non-ASCII characters). */
    static void q(StringBuilder j, String s) {
        if (s == null) { j.append("null"); return; }
        j.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': j.append("\\\""); break;
                case '\\': j.append("\\\\"); break;
                case '\n': j.append("\\n"); break;
                case '\r': j.append("\\r"); break;
                case '\t': j.append("\\t"); break;
                default:
                    if (c < 0x20 || c > 0x7e || c == '<' || c == '>' || c == '&') j.append(String.format("\\u%04x", (int) c));
                    else j.append(c);
            }
        }
        j.append('"');
    }

    /** The report page. Generated from the HTML viewer; the line <!--DATA--> is replaced by the results. */
    static final String[] VIEWER = {
        "\u003c!DOCTYPE html>",
        "\u003chtml lang=\"en\">",
        "\u003chead>",
        "\u003cmeta charset=\"utf-8\">",
        "\u003cmeta name=\"viewport\" content=\"width=device-width,initial-scale=1\">",
        "\u003ctitle>Release compare report\u003c/title>",
        "\u003cstyle>",
        ":root{color-scheme:light dark;--bg:#ffffff;--ink:#0b0b10;--mute:#5b6068;--line:#e1e5e3;--card:#f5f7f6;--g:#00a862;--gd:#008a50;--mist:#eafaf2;--sel:#d7f0e4;",
        "--add:#e1f5e9;--addh:#b2e8c8;--addi:#0a7a45;--del:#fde8e8;--delh:#f5c0bc;--deli:#b3261e;--chg:#fff3d1;--chgh:#ffe08a;--chgi:#8a5a00;--warn:#fff3cd;--warni:#7a5300;--hatch:#eef0ef}",
        "@media (prefers-color-scheme:dark){:root{--bg:#0b120e;--ink:#e6efe9;--mute:#93a39a;--line:#223229;--card:#111c16;--mist:#0f2a1c;--sel:#14382a;",
        "--add:#0f2e1e;--addh:#1b5c3c;--addi:#62dba0;--del:#341517;--delh:#6a2226;--deli:#ff8f86;--chg:#30270e;--chgh:#5c4a12;--chgi:#ffd170;--warn:#2e2610;--warni:#ffd98a;--hatch:#16211b}}",
        "*{box-sizing:border-box;min-width:0}",
        "html,body{margin:0}",
        "body{background:var(--bg);color:var(--ink);font:14.5px/1.5 \"Segoe UI\",system-ui,-apple-system,Roboto,sans-serif;overflow-x:clip}",
        "h1,h2,h3,h4{line-height:1.15;margin:0;font-weight:650}",
        "button,input,select{font:inherit;color:inherit}",
        "button{cursor:pointer}",
        ":focus-visible{outline:3px solid var(--g);outline-offset:2px}",
        ".wrap{max-width:1640px;margin:0 auto;padding:0 20px}",
        "@media (prefers-reduced-motion:reduce){*,*::before,*::after{animation:none!important;transition:none!important}}",
        "\u003c/style>",
        "\u003c/head>",
        "\u003cbody>",
        "",
        "\u003cstyle>",
        ".top{background:var(--g);color:#fff;padding:22px 0 24px}",
        ".top h1{font-size:clamp(26px,3.2vw,38px);letter-spacing:-.01em}",
        ".top p{margin:6px 0 0;opacity:.93;overflow-wrap:anywhere;font-size:14px}",
        ".src{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:12px;margin-top:14px}",
        ".src div{background:rgba(255,255,255,.15);border-radius:10px;padding:9px 14px;font-size:14px;overflow-wrap:anywhere}",
        ".src b{display:block;font-size:12.5px;opacity:.85;font-weight:600}",
        ".src a{color:#fff;text-decoration:underline;text-underline-offset:3px}",
        ".cp{margin-left:8px;border:1px solid rgba(255,255,255,.6);background:transparent;color:#fff;border-radius:6px;font-size:12px;padding:1px 8px;vertical-align:1px}",
        ".cp:hover{background:rgba(255,255,255,.18)}",
        "\u003c/style>",
        "\u003cheader class=\"top\">\u003cdiv class=\"wrap\">",
        "  \u003ch1>Release compare report\u003c/h1>",
        "  \u003cp id=\"gen\">\u003c/p>",
        "  \u003cdiv class=\"src\">\u003cdiv>\u003cb>Previous (left) \u003cbutton class=\"cp\" data-copy=\"prevPath\">Copy path\u003c/button>\u003c/b>\u003ca id=\"srcA\" target=\"_blank\" title=\"Open this folder in a new tab\">\u003c/a>\u003c/div>\u003cdiv>\u003cb>Current (right) \u003cbutton class=\"cp\" data-copy=\"currPath\">Copy path\u003c/button>\u003c/b>\u003ca id=\"srcB\" target=\"_blank\" title=\"Open this folder in a new tab\">\u003c/a>\u003c/div>\u003c/div>",
        "\u003c/div>\u003c/header>",
        "",
        "\u003cstyle>",
        "main{padding-top:20px;padding-bottom:60px}",
        ".headline{font-size:clamp(22px,2.4vw,30px);margin-bottom:4px}",
        ".sub{color:var(--mute);margin:0 0 16px}",
        ".cards{display:grid;gap:8px;margin-top:20px}",
        ".line{display:flex;flex-wrap:wrap;align-items:baseline;gap:6px 14px;background:var(--card);border:1px solid var(--line);border-radius:12px;padding:10px 16px;font-size:15px}",
        ".line b{min-width:150px;font-weight:650}",
        ".line span{color:var(--mute)}.line span strong{color:var(--ink);font-size:18px;margin-right:3px}",
        ".line .c strong{color:var(--chgi)}.line .a strong{color:var(--addi)}.line .d strong{color:var(--deli)}.line .w strong{color:var(--warni)}",
        ".line a{color:inherit;cursor:pointer;text-decoration:underline;text-underline-offset:3px}",
        ".card{background:var(--card);border-radius:12px;padding:11px 14px;border:1px solid var(--line)}",
        ".card strong{display:block;font-size:28px;line-height:1.1;font-weight:700}",
        ".card span{font-size:13px;color:var(--mute)}",
        ".k-chg strong{color:var(--chgi)}.k-add strong{color:var(--addi)}.k-del strong{color:var(--deli)}.k-warn strong{color:var(--warni)}",
        ".panel{margin-top:12px;border-radius:12px;padding:10px 16px}",
        ".panel summary{cursor:pointer;font-weight:650}",
        ".panel ul{margin:8px 0 0;padding-left:20px}.panel li{margin:3px 0;overflow-wrap:anywhere}",
        ".panel a{color:inherit;font-weight:600;cursor:pointer;text-decoration:underline;text-underline-offset:2px}",
        ".hi{border:2px solid #b3261e}.hi summary{color:var(--deli)}",
        ".rv{background:var(--warn)}",
        ".pill{display:inline-block;flex:none;font-size:11.5px;font-weight:700;padding:2px 7px;border-radius:6px;white-space:nowrap}",
        ".p-CHANGED{background:var(--chg);color:var(--chgi)}.p-ADDED{background:var(--add);color:var(--addi)}.p-REMOVED{background:var(--del);color:var(--deli)}.p-SAME{background:var(--card);color:var(--mute)}.p-ERROR{background:var(--deli);color:#fff}",
        ".rk{display:inline-block;flex:none;font-size:11px;font-weight:700;padding:1px 6px;border-radius:5px;white-space:nowrap}",
        ".rk-H{background:#b3261e;color:#fff}.rk-M{background:var(--chg);color:var(--chgi)}.rk-L{background:var(--card);color:var(--mute);border:1px solid var(--line)}",
        ".ux{background:#5b3cc4;color:#fff}",
        "\u003c/style>",
        "\u003cmain class=\"wrap\">",
        "  \u003cdiv class=\"cards\" id=\"cards\">\u003c/div>",
        "  \u003cdiv id=\"hiBox\">\u003c/div>",
        "  \u003cdiv id=\"reviewBox\">\u003c/div>",
        "",
        "\u003cstyle>",
        ".toolbar{position:sticky;top:0;z-index:6;background:var(--bg);display:flex;flex-wrap:wrap;gap:8px 10px;align-items:center;padding:12px 0;margin-top:16px;border-bottom:1px solid var(--line)}",
        ".toolbar input[type=search]{flex:1 1 240px;min-height:38px;border:1px solid var(--line);border-radius:9px;padding:0 12px;background:var(--bg)}",
        ".tb{min-height:38px;padding:0 13px;border:1px solid var(--line);border-radius:9px;background:var(--card);font-size:13.5px;font-weight:600;white-space:nowrap}",
        ".tb:hover{border-color:var(--g)}",
        ".tb[aria-pressed=true]{background:var(--mist);border-color:var(--g)}",
        ".tb:disabled{opacity:.45;cursor:default}",
        ".toolbar .sep{width:1px;height:24px;background:var(--line)}",
        ".legend{display:flex;flex-wrap:wrap;gap:12px;font-size:12.5px;color:var(--mute);margin:10px 0 0}",
        ".legend i{display:inline-block;width:12px;height:12px;border-radius:3px;margin-right:5px;vertical-align:-1px}",
        "\u003c/style>",
        "  \u003cdiv class=\"toolbar\" id=\"toolbar\">",
        "    \u003cbutton class=\"tb\" id=\"back\" hidden>\u2190 Back to folder compare\u003c/button>",
        "    \u003cinput type=\"search\" id=\"q\" placeholder=\"Filter by name, e.g. .esql, broker.xml, an application name\" aria-label=\"Filter\">",
        "    \u003cbutton class=\"tb\" id=\"onlyDiff\" aria-pressed=\"true\">Only differences\u003c/button>",
        "    \u003cbutton class=\"tb\" id=\"onlySame\" aria-pressed=\"false\">Only identical\u003c/button>",
        "    \u003cbutton class=\"tb\" id=\"expAll\">Expand all\u003c/button>",
        "    \u003cbutton class=\"tb\" id=\"colAll\">Collapse all\u003c/button>",
        "    \u003cspan class=\"sep\">\u003c/span>",
        "    \u003ca class=\"tb\" id=\"xls\" href=\"BarCompare_Report.xlsx\" download style=\"display:inline-flex;align-items:center;text-decoration:none;color:inherit\">Excel\u003c/a>",
        "    \u003ca class=\"tb\" id=\"csv\" href=\"BarCompare_Summary.csv\" download style=\"display:inline-flex;align-items:center;text-decoration:none;color:inherit\">CSV\u003c/a>",
        "    \u003cbutton class=\"tb\" id=\"prt\">Print / PDF\u003c/button>",
        "  \u003c/div>",
        "",
        "\u003cstyle>",
        ".grid{border:1px solid var(--line);border-radius:12px;margin-top:12px;overflow-x:auto}",
        ".ghead,.gr{display:grid;grid-template-columns:minmax(330px,1fr) 150px minmax(330px,1fr);min-width:880px}",
        ".ghead{position:sticky;top:0;background:var(--card);font-weight:650;font-size:13px;border-bottom:1px solid var(--line);z-index:2}",
        ".ghead div{padding:9px 12px;display:flex;justify-content:space-between;gap:8px}",
        ".ghead div span{color:var(--mute);font-weight:500}",
        ".ghead .m{justify-content:center;border-left:1px solid var(--line);border-right:1px solid var(--line)}",
        ".gr{border-bottom:1px solid var(--line);cursor:pointer}",
        ".gr:last-child{border-bottom:0}",
        ".gr:hover .sd,.gr:hover .m{filter:brightness(.97)}",
        ".gr.sel .sd,.gr.sel .m{box-shadow:inset 0 0 0 9999px rgba(0,168,98,.13)}",
        ".gr.flash .sd{animation:fl 1.2s}",
        "@keyframes fl{0%{box-shadow:inset 0 0 0 9999px rgba(0,168,98,.35)}100%{box-shadow:none}}",
        ".sd{display:flex;align-items:center;gap:6px;padding:4px 10px;min-height:34px}",
        ".sd.none{background:repeating-linear-gradient(135deg,var(--hatch) 0 5px,transparent 5px 10px)}",
        ".gr.CHANGED .sd{background:var(--chg)}",
        ".gr.ADDED .sd.R{background:var(--add)}",
        ".gr.REMOVED .sd.L{background:var(--del)}",
        ".gr.SAME .sd{background:var(--bg)}",
        ".m{display:flex;flex-wrap:wrap;align-items:center;justify-content:center;gap:4px;padding:4px 6px;border-left:1px solid var(--line);border-right:1px solid var(--line);background:var(--bg)}",
        ".car{flex:none;width:20px;height:20px;border:0;background:none;padding:0;display:grid;place-items:center;color:var(--mute);border-radius:5px}",
        ".car:hover{background:var(--line)}",
        ".car svg{transition:transform .12s}",
        ".car[aria-expanded=true] svg{transform:rotate(90deg)}",
        ".car.none{visibility:hidden}",
        ".ico{flex:none;width:17px;height:17px;display:grid;place-items:center}",
        ".nm{flex:1;font-size:13.5px;overflow-wrap:anywhere;line-height:1.3}",
        ".nm .dim{color:var(--mute);font-size:12px}",
        ".mt{flex:none;font-size:12px;color:var(--mute);white-space:nowrap;font-variant-numeric:tabular-nums;text-align:right;line-height:1.3}",
        ".cnt{font-size:11.5px;color:var(--mute);white-space:nowrap}",
        ".cnt .a{color:var(--addi)}.cnt .d{color:var(--deli)}.cnt .c{color:var(--chgi)}",
        ".empty{padding:16px;color:var(--mute)}",
        ".det{border:1px solid var(--line);background:var(--card);border-radius:6px;font-size:11.5px;font-weight:600;padding:1px 7px}",
        ".det:hover{border-color:var(--g)}",
        "@media (max-width:700px){.wrap{padding:0 10px}}",
        "\u003c/style>",
        "  \u003csection id=\"vGrid\">",
        "    \u003cdiv class=\"legend\">\u003cspan>\u003ci style=\"background:var(--chg)\">\u003c/i>Changed\u003c/span>\u003cspan>\u003ci style=\"background:var(--add)\">\u003c/i>Only in current (new)\u003c/span>\u003cspan>\u003ci style=\"background:var(--del)\">\u003c/i>Only in previous (removed)\u003c/span>\u003cspan>\u003ci style=\"background:repeating-linear-gradient(135deg,var(--hatch) 0 3px,transparent 3px 6px);border:1px solid var(--line)\">\u003c/i>Not present\u003c/span>\u003cspan>Dates: \u201cbuilt\u201d = when the application or library was built into the BAR, \u201cupdated\u201d = when that file was last written into the BAR\u003c/span>\u003cspan>Click a row to expand both sides \u00b7 click a file to compare it side by side \u00b7 \u201cDetails\u201d shows build dates and configuration\u003c/span>\u003c/div>",
        "    \u003cdiv class=\"grid\" id=\"grid\" role=\"tree\">\u003c/div>",
        "  \u003c/section>",
        "",
        "\u003cstyle>",
        ".view{margin-top:12px}",
        ".crumb{font-size:13px;color:var(--mute);margin-bottom:6px;overflow-wrap:anywhere}",
        ".crumb a{color:inherit;cursor:pointer;text-decoration:underline;text-underline-offset:2px}",
        ".vhead{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:0;border:1px solid var(--line);border-radius:12px 12px 0 0;overflow:hidden}",
        ".vhead > div{padding:10px 14px;background:var(--card);overflow-wrap:anywhere;font-size:13px}",
        ".vhead > div + div{border-left:1px solid var(--line)}",
        ".vhead b{display:block;font-size:14.5px}",
        ".vhead .none{background:repeating-linear-gradient(135deg,var(--hatch) 0 5px,var(--card) 5px 10px);color:var(--mute)}",
        ".vtools{display:flex;flex-wrap:wrap;gap:8px;align-items:center;padding:8px 10px;border:1px solid var(--line);border-top:0;background:var(--bg)}",
        ".vtools .stat{font-size:13px;color:var(--mute);margin-left:auto}",
        ".vtools .stat .a{color:var(--addi);font-weight:700}.vtools .stat .d{color:var(--deli);font-weight:700}",
        ".seg{display:inline-flex;border:1px solid var(--line);border-radius:9px;overflow:hidden}",
        ".seg button{border:0;background:var(--bg);padding:6px 11px;font-size:13px;font-weight:600}",
        ".seg button[aria-pressed=true]{background:var(--mist);color:var(--gd)}",
        ".note{background:var(--card);border:1px solid var(--line);border-top:0;padding:10px 14px;color:var(--mute);font-size:14px}",
        ".note.last{border-radius:0 0 12px 12px}",
        ".dwrap{position:relative;border:1px solid var(--line);border-top:0;border-radius:0 0 12px 12px;display:grid;grid-template-columns:minmax(0,1fr) 14px}",
        ".diff{overflow:auto;max-height:calc(100vh - 150px);font:12.5px/1.55 Consolas,\"Cascadia Mono\",ui-monospace,monospace}",
        ".diff table{border-collapse:collapse;width:100%;table-layout:fixed}",
        ".diff col.n{width:52px}.diff col.c{width:calc(50% - 52px)}",
        ".diff td{padding:0 8px;white-space:pre-wrap;word-break:break-all;vertical-align:top;border:0}",
        ".diff td.n{color:var(--mute);text-align:right;user-select:none;background:var(--card);padding:0 6px;border-right:1px solid var(--line)}",
        ".diff td.c + td.n{border-left:2px solid var(--line)}",
        ".diff tr.x td.c{background:var(--chg)}",
        ".diff tr.x td.c.d{background:var(--del)}.diff tr.x td.c.a{background:var(--add)}",
        ".diff tr.x td.c.e{background:repeating-linear-gradient(135deg,var(--hatch) 0 4px,transparent 4px 8px)}",
        ".diff tr.cur td.n{background:var(--chgh);color:var(--ink)}",
        ".diff mark.d{background:var(--delh);color:inherit;border-radius:2px}.diff mark.a{background:var(--addh);color:inherit;border-radius:2px}",
        ".diff tr.gap td{background:var(--mist);color:var(--mute);text-align:center;padding:3px;font-family:\"Segoe UI\",system-ui,sans-serif;font-size:12.5px;white-space:normal}",
        ".ov{position:relative;background:var(--card);border-left:1px solid var(--line);cursor:pointer;max-height:calc(100vh - 150px)}",
        ".ov i{position:absolute;left:2px;right:2px;min-height:3px;border-radius:2px;background:var(--chgi)}",
        ".ov i.a{background:var(--addi)}.ov i.d{background:var(--deli)}",
        "table.kv{border-collapse:collapse;width:100%;font-size:13.5px;table-layout:fixed}",
        "table.kv th,table.kv td{text-align:left;padding:7px 10px;border-bottom:1px solid var(--line);vertical-align:top;overflow-wrap:anywhere}",
        "table.kv th{background:var(--card);font-weight:650;font-size:13px}",
        "table.kv td.v{font-family:Consolas,\"Cascadia Mono\",ui-monospace,monospace;font-size:12.5px}",
        "table.kv tr.CHANGED td.v{background:var(--chg)}table.kv tr.ADDED td.v.R{background:var(--add)}table.kv tr.REMOVED td.v.L{background:var(--del)}",
        "table.kv td.none{background:repeating-linear-gradient(135deg,var(--hatch) 0 4px,transparent 4px 8px)}",
        "table.kv tr.grp td{background:var(--mist);cursor:pointer;padding:6px 10px;border-bottom:1px solid var(--line)}",
        "table.kv tr.grp td > *{vertical-align:middle}",
        "table.kv tr.grp .ico{display:inline-grid;margin:0 6px 0 2px}",
        "table.kv tr.grp .cnt{margin-left:10px}",
        "table.kv tr.grp .car{display:inline-grid}",
        "table.kv .src{display:block;font-family:\"Segoe UI\",system-ui,sans-serif;font-size:11.5px;color:var(--mute)}",
        ".kvbox{border:1px solid var(--line);border-top:0;border-radius:0 0 12px 12px;overflow:auto}",
        ".sec{margin-top:22px}",
        ".sec h4{font-size:16px;margin-bottom:8px}",
        ".warnbox{background:var(--warn);border-radius:10px;padding:10px 14px;margin:12px 0;font-size:14px}",
        ".warnbox ul{margin:4px 0 0;padding-left:18px}",
        "table.t{border-collapse:collapse;width:100%;font-size:13.5px}",
        "table.t th,table.t td{text-align:left;padding:7px 10px;border-bottom:1px solid var(--line);vertical-align:top;overflow-wrap:anywhere}",
        "table.t th{background:var(--card);font-weight:650;font-size:13px}",
        "table.t tr.link{cursor:pointer}table.t tr.link:hover td{background:var(--card)}",
        ".scroll{overflow-x:auto}",
        "@media print{.toolbar,.vtools,.ov{display:none}.diff{max-height:none}.grid{overflow:visible}.ghead{position:static}}",
        "\u003c/style>",
        "  \u003csection id=\"vDetail\" class=\"view\" hidden>\u003c/section>",
        "\u003c/main>",
        "",
        "\u003c!--DATA-->",
        "\u003cscript>",
        "{",
        "'use strict';",
        "const $ = id => document.getElementById(id);",
        "const esc = s => String(s ?? '').replace(/[&\u003c>\"']/g, c => ({'&':'&amp;','\u003c':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c]));",
        "const human = n => n == null ? '' : n \u003c 1024 ? n + ' B' : n \u003c 1048576 ? (n/1024).toFixed(1) + ' KB' : n \u003c 1073741824 ? (n/1048576).toFixed(2) + ' MB' : (n/1073741824).toFixed(2) + ' GB';",
        "const plural = (n, w, p) => n + ' ' + (n === 1 ? w : (p || w + 's'));",
        "const lc = s => String(s).toLowerCase();",
        "const fname = rel => String(rel).split('/').pop();",
        "const LAB = { CHANGED: 'Changed', ADDED: 'New', REMOVED: 'Removed', SAME: 'Same', ERROR: 'Error' };",
        "const RV = { L: 1, M: 2, H: 3 }, maxR = (a, b) => (RV[a] || 0) >= (RV[b] || 0) ? a : b;",
        "const pill = st => `\u003cspan class=\"pill p-${st}\">${LAB[st]}\u003c/span>`;",
        "const rkp = r => r ? `\u003cspan class=\"rk rk-${r}\">${{ H: 'High', M: 'Medium', L: 'Low' }[r]}\u003c/span>` : '';",
        "const uxp = u => u ? '\u003cspan class=\"rk ux\">Unexpected\u003c/span>' : '';",
        "",
        "const D = JSON.parse(document.getElementById('bc-data').textContent);",
        "const S = { items: [], root: null, nodes: new Map(), expanded: new Set(), onlyDiff: true, filter: 'diff', kvf: 'diff', sel: null, view: 'grid', mode: 'full', gridScroll: 0, blocks: [], cur: -1 };",
        "",
        "// ------------------------------------------------------------------ data",
        "function diffFile(fd) {",
        "  fd.d = null; fd.add = fd.jadd || 0; fd.del = fd.jdel || 0;",
        "  if (fd.st !== 'CHANGED' || !fd.runs) return;",
        "  const ops = []; let x = 0, y = 0;",
        "  for (const [t, n] of fd.runs) for (let i = 0; i \u003c n; i++) { if (t === 0) ops.push([0, x++, y++]); else if (t === 1) ops.push([1, x++, -1]); else ops.push([2, -1, y++]); }",
        "  fd.d = { ops };",
        "}",
        "function load() {",
        "  S.items = D.items.map(r => {",
        "    const it = { kind: r.kind, name: r.name, ver: r.ver || '', dir: r.dir || '', a: r.a, b: r.b, errors: r.errors || [], review: [...(r.errors || []).map(e => 'Error: ' + e), ...(r.review || [])],",
        "      identical: r.identical, overrides: r.ovr || [], risk: r.risk || 'L', high: r.high || 0, unexpected: r.unexpected || 0,",
        "      effs: (r.eff || []).map(e => ({ name: e.name, kv: e.kv || [] })), conts: new Map((r.conts || []).map(c => [c.p, c])),",
        "      props: (r.props || []).map(p => ({ a: p.a, b: p.b, name: p.name, ver: p.ver || '', kv: p.kv || [] })),",
        "      files: (r.files || []).map(f => ({ path: f.path, st: f.st, sa: f.sa, sb: f.sb, ba: !!f.ba, bb: !!f.bb, ta: f.ta || '', tb: f.tb || '',",
        "        la: f.la, lb: f.lb, runs: f.runs, jadd: f.add || 0, jdel: f.del || 0, note: f.note || null, lines: f.lines, total: f.total,",
        "        risk: f.risk || '', unexp: !!f.unexp, moved: f.moved || null })) };",
        "    for (const fd of it.files) diffFile(fd);",
        "    const fchg = it.files.filter(f => f.st !== 'SAME').length, pchg = it.props.reduce((t, p) => t + p.kv.filter(k => k.st !== 'SAME').length, 0), ochg = it.overrides.filter(k => k.st !== 'SAME').length;",
        "    it.counts = { files: fchg, props: pchg, ovr: ochg, chg: it.files.filter(f => f.st === 'CHANGED').length, add: it.files.filter(f => f.st === 'ADDED').length, del: it.files.filter(f => f.st === 'REMOVED').length, same: it.files.filter(f => f.st === 'SAME').length };",
        "    it.st = it.errors.length ? 'ERROR' : !it.a && it.b ? 'ADDED' : it.a && !it.b ? 'REMOVED' : fchg + pchg + ochg ? 'CHANGED' : 'SAME';",
        "    return it;",
        "  });",
        "}",
        "",
        "// ------------------------------------------------------------------ tree (one tree, shown as left and right halves)",
        "let NID = 0;",
        "function node(type, name, parent, extra) {",
        "  const n = Object.assign({ id: 'n' + (++NID), type, name, parent, children: [], st: 'SAME', c: { chg: 0, add: 0, del: 0, same: 0 }, risk: '', ux: false, L: true, R: true }, extra || {});",
        "  S.nodes.set(n.id, n); if (parent) parent.children.push(n); return n;",
        "}",
        "const child = (p, type, name, extra) => p.children.find(c => c.type === type && c.name === name) || node(type, name, p, extra);",
        "function appType(c) {",
        "  const l = lc(c);",
        "  if (l.endsWith('.appzip')) return 'Application';",
        "  if (l.endsWith('.shlibzip')) return 'Shared library';",
        "  if (l.endsWith('.libzip')) return 'Library';",
        "  if (l.endsWith('.policyxzip')) return 'Policy project';",
        "  if (l.endsWith('.jar')) return 'Java library';",
        "  return 'Archive';",
        "}",
        "function buildTree() {",
        "  NID = 0; S.nodes = new Map();",
        "  const root = S.root = node('root', 'Release', null);",
        "  const order = { archive: 0, props: 1, file: 2 };",
        "  const items = [...S.items].sort((x, y) => x.dir.localeCompare(y.dir) || order[x.kind] - order[y.kind] || x.name.localeCompare(y.name));",
        "  for (const it of items) {",
        "    let at = root;",
        "    if (it.dir) for (const seg of it.dir.split('/')) at = child(at, 'folder', seg);",
        "    const n = it.node = node('item', it.name, at, { item: it, nameL: it.a ? fname(it.a.rel) : '', nameR: it.b ? fname(it.b.rel) : '' });",
        "    if (it.kind === 'file') { n.fd = it.files[0]; continue; }",
        "    if (it.kind === 'props') { n.pp = it.props[0]; continue; }",
        "    for (const e of it.effs) node('eff', 'Final deployed values (BAR + properties)', n, { item: it, eff: e });",
        "    if (it.overrides.length) node('deploy', 'broker.xml deployment properties', n, { item: it });",
        "    for (const pp of it.props) node('props', 'Properties file', n, { item: it, pp, nameL: pp.a ? fname(pp.a.rel) : '', nameR: pp.b ? fname(pp.b.rel) : '' });",
        "    for (const fd of it.files) {",
        "      const pieces = fd.path.split('!/'); let cur = n, acc = '';",
        "      pieces.forEach((piece, pi) => {",
        "        const segs = piece.split('/'), last = pi === pieces.length - 1;",
        "        segs.forEach((seg, si) => {",
        "          if (last && si === segs.length - 1) { node('file', seg, cur, { fd, item: it }); return; }",
        "          const isCont = !last && si === segs.length - 1;",
        "          if (isCont) { const cp = (acc ? acc + '!/' : '') + piece; cur = child(cur, 'container', seg, { ctype: appType(seg), cpath: cp, item: it }); }",
        "          else cur = child(cur, 'folder', seg);",
        "        });",
        "        acc = (acc ? acc + '!/' : '') + piece;",
        "      });",
        "    }",
        "  }",
        "  compact(root); aggregate(root);",
        "}",
        "function compact(n) {",
        "  for (const c of n.children) compact(c);",
        "  if (n.type === 'folder' || n.type === 'container')",
        "    while (n.children.length === 1 && n.children[0].type === 'folder') {",
        "      const only = n.children[0];",
        "      n.name += (n.type === 'container' ? ' \u203a ' : '/') + only.name;",
        "      n.children = only.children; for (const g of n.children) g.parent = n; S.nodes.delete(only.id);",
        "    }",
        "  const rank = t => ({ eff: 0, deploy: 1, props: 2, container: 3, folder: 4, item: 5, file: 6 }[t] ?? 9);",
        "  n.children.sort((x, y) => rank(x.type) - rank(y.type) || x.name.localeCompare(y.name, undefined, { numeric: true, sensitivity: 'base' }));",
        "}",
        "function kvState(kv) { let r = '', u = false, d = 0; for (const k of kv) if (k.st !== 'SAME') { d++; r = maxR(r, k.risk || 'M'); u = u || !!k.unexp; } return [d, r, u]; }",
        "function aggregate(n) {",
        "  if (n.type === 'file') {",
        "    const f = n.fd; n.st = f.st; n.L = f.sa != null; n.R = f.sb != null;",
        "    n.c = { chg: f.st === 'CHANGED' ? 1 : 0, add: f.st === 'ADDED' ? 1 : 0, del: f.st === 'REMOVED' ? 1 : 0, same: f.st === 'SAME' ? 1 : 0 };",
        "    n.risk = f.st === 'SAME' ? '' : f.risk; n.ux = f.unexp; return;",
        "  }",
        "  if (n.type === 'props' || n.type === 'deploy' || n.type === 'eff') {",
        "    const kv = n.type === 'props' ? n.pp.kv : n.type === 'eff' ? n.eff.kv : n.item.overrides;",
        "    const [d, r, u] = kvState(kv); n.keys = d; n.risk = r; n.ux = u;",
        "    n.L = n.type === 'props' ? !!n.pp.a : !!n.item.a; n.R = n.type === 'props' ? !!n.pp.b : !!n.item.b;",
        "    n.st = n.L && !n.R ? 'REMOVED' : !n.L && n.R ? 'ADDED' : d ? 'CHANGED' : 'SAME'; n.c = null; return;",
        "  }",
        "  const c = { chg: 0, add: 0, del: 0, same: 0 };",
        "  let L = false, R = false;",
        "  for (const ch of n.children) {",
        "    aggregate(ch);",
        "    L = L || ch.L; R = R || ch.R;",
        "    if (ch.st !== 'SAME' && ch.risk) n.risk = maxR(n.risk, ch.risk);",
        "    n.ux = n.ux || ch.ux;",
        "    if (ch.c) { c.chg += ch.c.chg; c.add += ch.c.add; c.del += ch.c.del; c.same += ch.c.same; }",
        "  }",
        "  n.c = c;",
        "  if (n.type === 'item') {",
        "    const it = n.item; n.st = it.st; n.L = !!it.a; n.R = !!it.b;",
        "    if (it.st !== 'SAME') n.risk = maxR(n.risk, it.risk);",
        "    if (it.kind === 'file') { const f = n.fd; n.c = { chg: f.st === 'CHANGED' ? 1 : 0, add: f.st === 'ADDED' ? 1 : 0, del: f.st === 'REMOVED' ? 1 : 0, same: f.st === 'SAME' ? 1 : 0 }; n.risk = f.st === 'SAME' ? '' : f.risk; n.ux = f.unexp; }",
        "    if (it.kind === 'props') { const [d, r, u] = kvState(n.pp.kv); n.keys = d; n.risk = r; n.ux = u; n.c = null; }",
        "    return;",
        "  }",
        "  n.L = n.type === 'root' || L; n.R = n.type === 'root' || R;",
        "  const t = c.chg + c.add + c.del + c.same, changed = n.children.some(ch => ch.st !== 'SAME');",
        "  n.st = n.children.some(ch => ch.st === 'ERROR') ? 'ERROR' : !n.L ? 'ADDED' : !n.R ? 'REMOVED' : t && c.add === t ? 'ADDED' : t && c.del === t ? 'REMOVED' : changed ? 'CHANGED' : 'SAME';",
        "}",
        "",
        "// ------------------------------------------------------------------ folder compare grid",
        "const ICON = {",
        "  folder: '\u003csvg width=\"16\" height=\"16\" viewBox=\"0 0 16 16\" aria-hidden=\"true\">\u003cpath d=\"M1.5 3.5h4.2l1.5 1.6h7.3v7.9h-13z\" fill=\"#e8b74a\" stroke=\"#c4952e\"/>\u003c/svg>',",
        "  item: '\u003csvg width=\"16\" height=\"16\" viewBox=\"0 0 16 16\" aria-hidden=\"true\">\u003crect x=\"1.5\" y=\"2.5\" width=\"13\" height=\"11\" rx=\"2\" fill=\"#00a862\"/>\u003cpath d=\"M4 6h8M4 8.5h8M4 11h5\" stroke=\"#fff\" stroke-width=\"1.3\"/>\u003c/svg>',",
        "  container: '\u003csvg width=\"16\" height=\"16\" viewBox=\"0 0 16 16\" aria-hidden=\"true\">\u003cpath d=\"M8 1.5l6 3v7l-6 3-6-3v-7z\" fill=\"#3d7be0\"/>\u003cpath d=\"M2 4.5l6 3 6-3M8 7.5v7\" stroke=\"#fff\" fill=\"none\"/>\u003c/svg>',",
        "  file: '\u003csvg width=\"16\" height=\"16\" viewBox=\"0 0 16 16\" aria-hidden=\"true\">\u003cpath d=\"M3.5 1.5h6l3 3v10h-9z\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.2\"/>\u003cpath d=\"M9.5 1.5v3h3\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.2\"/>\u003c/svg>',",
        "  kv: '\u003csvg width=\"16\" height=\"16\" viewBox=\"0 0 16 16\" aria-hidden=\"true\">\u003cpath d=\"M2 4h12M2 8h12M2 12h12\" stroke=\"#8a5a00\" stroke-width=\"1.5\"/>\u003ccircle cx=\"5\" cy=\"4\" r=\"1.8\" fill=\"#fff\" stroke=\"#8a5a00\"/>\u003ccircle cx=\"10\" cy=\"8\" r=\"1.8\" fill=\"#fff\" stroke=\"#8a5a00\"/>\u003ccircle cx=\"6.5\" cy=\"12\" r=\"1.8\" fill=\"#fff\" stroke=\"#8a5a00\"/>\u003c/svg>'",
        "};",
        "const iconOf = n => n.type === 'props' || n.type === 'deploy' || n.type === 'eff' || (n.type === 'item' && n.item.kind === 'props') ? ICON.kv : n.type === 'item' && n.item.kind === 'file' ? ICON.file : ICON[n.type] || ICON.file;",
        "const CARET = '\u003csvg width=\"11\" height=\"11\" viewBox=\"0 0 12 12\" aria-hidden=\"true\">\u003cpath d=\"M4 2l4 4-4 4\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.8\"/>\u003c/svg>';",
        "const isLeaf = n => n.type === 'file' || n.type === 'props' || n.type === 'deploy' || n.type === 'eff' || (n.type === 'item' && n.item.kind !== 'archive');",
        "",
        "function matchQ(n, q) {",
        "  if (!q) return true;",
        "  if (lc(n.name).includes(q) || (n.nameL && lc(n.nameL).includes(q)) || (n.nameR && lc(n.nameR).includes(q)) || (n.fd && lc(n.fd.path).includes(q))) return true;",
        "  return n.children.some(c => matchQ(c, q));",
        "}",
        "const hasSame = n => n.st === 'SAME' || (!isLeaf(n) && n.children.some(hasSame));",
        "const visible = (n, q) => (S.filter === 'diff' ? n.st !== 'SAME' : S.filter === 'same' ? hasSame(n) : true) && matchQ(n, q);",
        "",
        "function sideMeta(n, side) {",
        "  const L = side === 'L';",
        "  if (n.type === 'file') { const t = L ? n.fd.ta : n.fd.tb; return [human(L ? n.fd.sa : n.fd.sb), t && !/broker\\.xml$/i.test(n.name) ? 'updated ' + t : '']; }",
        "  if (n.type === 'item') { const m = L ? n.item.a : n.item.b; return m ? [human(m.size), m.mtime] : ['', '']; }",
        "  if (n.type === 'props') { const m = L ? n.pp.a : n.pp.b; return m ? [human(m.size), m.mtime] : ['', '']; }",
        "  if (n.type === 'container') { const c = n.item.conts.get(n.cpath); return ['built', c ? (L ? c.a : c.b) : '']; }",
        "  return ['', ''];",
        "}",
        "function sideName(n, side) {",
        "  const nm = side === 'L' ? n.nameL : n.nameR;",
        "  if (n.type === 'container') return `${esc(n.name)} \u003cspan class=\"dim\">\u00b7 ${esc(n.ctype)}\u003c/span>`;",
        "  if (n.type === 'props') return `${esc(nm || n.name)} \u003cspan class=\"dim\">\u00b7 properties\u003c/span>`;",
        "  return esc(nm || n.name);",
        "}",
        "function counts(n) {",
        "  if (n.type === 'file' || (n.type === 'item' && n.item.kind === 'file')) { const f = n.fd; return f.d && f.st === 'CHANGED' ? `\u003cspan class=\"cnt\">\u003cspan class=\"a\">+${f.add}\u003c/span> \u003cspan class=\"d\">\u2212${f.del}\u003c/span>\u003c/span>` : ''; }",
        "  if (n.keys != null) return n.keys ? `\u003cspan class=\"cnt c\">${plural(n.keys, 'key')}\u003c/span>` : '';",
        "  if (!n.c) return '';",
        "  const p = []; if (n.c.chg) p.push(`\u003cspan class=\"c\">${n.c.chg}\u003c/span>`); if (n.c.add) p.push(`\u003cspan class=\"a\">+${n.c.add}\u003c/span>`); if (n.c.del) p.push(`\u003cspan class=\"d\">\u2212${n.c.del}\u003c/span>`);",
        "  return p.length ? `\u003cspan class=\"cnt\" title=\"changed / new / removed files\">${p.join(' ')}\u003c/span>` : '';",
        "}",
        "function renderGrid() {",
        "  const q = lc($('q').value.trim()), html = [];",
        "  html.push(`\u003cdiv class=\"ghead\">\u003cdiv>Previous \u003cspan>${esc(D.prev)}\u003c/span>\u003c/div>\u003cdiv class=\"m\">Result\u003c/div>\u003cdiv>Current \u003cspan>${esc(D.curr)}\u003c/span>\u003c/div>\u003c/div>`);",
        "  const walk = (n, depth) => {",
        "    for (const c of n.children.filter(x => visible(x, q))) {",
        "      const kids = isLeaf(c) ? [] : c.children.filter(x => visible(x, q)), open = S.expanded.has(c.id) || (q && kids.length > 0);",
        "      const side = s => {",
        "        const present = s === 'L' ? c.L : c.R;",
        "        if (!present) return `\u003cdiv class=\"sd ${s} none\" style=\"padding-left:${10 + depth * 18}px\">\u003c/div>`;",
        "        const [sz, dt] = sideMeta(c, s);",
        "        return `\u003cdiv class=\"sd ${s}\" style=\"padding-left:${10 + depth * 18}px\">\u003cbutton class=\"car${kids.length ? '' : ' none'}\" data-t=\"${c.id}\" aria-expanded=\"${open}\" aria-label=\"${open ? 'Collapse' : 'Expand'}\" tabindex=\"${kids.length ? 0 : -1}\">${CARET}\u003c/button>\u003cspan class=\"ico\">${iconOf(c)}\u003c/span>\u003cspan class=\"nm\">${sideName(c, s)}\u003c/span>\u003cspan class=\"mt\">${esc(sz)}${dt ? '\u003cbr>' + esc(dt) : ''}\u003c/span>\u003c/div>`;",
        "      };",
        "      html.push(`\u003cdiv class=\"gr ${c.st}${S.sel === c.id ? ' sel' : ''}\" data-id=\"${c.id}\" role=\"treeitem\" aria-expanded=\"${kids.length ? open : ''}\">${side('L')}\u003cdiv class=\"m\">${pill(c.st)}${c.st !== 'SAME' && c.risk === 'H' ? rkp('H') : ''}${uxp(c.st !== 'SAME' && c.ux)}${counts(c)}${(c.type === 'item' && c.item.kind === 'archive') || c.type === 'container' ? `\u003cbutton class=\"det\" data-det=\"1\" title=\"Summary, build dates and configuration\">Details\u003c/button>` : ''}\u003c/div>${side('R')}\u003c/div>`);",
        "      if (kids.length && open) walk(c, depth + 1);",
        "    }",
        "  };",
        "  walk(S.root, 0);",
        "  if (html.length === 1) html.push(`\u003cp class=\"empty\">${q ? 'Nothing matches this filter.' : S.filter === 'diff' ? 'No differences. Click \u201cOnly differences\u201d again to see every file.' : S.filter === 'same' ? 'No identical files.' : 'Nothing to show.'}\u003c/p>`);",
        "  $('grid').innerHTML = html.join('');",
        "}",
        "$('grid').addEventListener('click', e => {",
        "  const t = e.target.closest('[data-t]'), r = e.target.closest('.gr'); if (!r) return;",
        "  const n = S.nodes.get(r.dataset.id);",
        "  if (e.target.closest('[data-det]')) { open(n); return; }",
        "  if (t || !isLeaf(n)) {",
        "    S.expanded.has(n.id) ? S.expanded.delete(n.id) : S.expanded.add(n.id); S.sel = n.id; renderGrid(); return;",
        "  }",
        "  open(n);",
        "});",
        "$('q').addEventListener('input', renderGrid);",
        "function setFilter(f) { S.filter = S.filter === f ? 'all' : f; $('onlyDiff').setAttribute('aria-pressed', S.filter === 'diff'); $('onlySame').setAttribute('aria-pressed', S.filter === 'same');",
        "  if (S.filter !== 'diff') for (const n of S.nodes.values()) if (n.children.length && !isLeaf(n) && (S.filter === 'all' || hasSame(n)) && (n.type === 'root' || n.type === 'item' || n.parent.type === 'root' || n.parent.type === 'folder' && n.parent.parent.type === 'root')) S.expanded.add(n.id);",
        "  renderGrid(); }",
        "$('onlyDiff').addEventListener('click', () => setFilter('diff'));",
        "$('onlySame').addEventListener('click', () => setFilter('same'));",
        "$('expAll').addEventListener('click', () => { for (const n of S.nodes.values()) if (n.children.length && !isLeaf(n)) S.expanded.add(n.id); renderGrid(); });",
        "$('colAll').addEventListener('click', () => { S.expanded = new Set(); renderGrid(); });",
        "$('prt').addEventListener('click', () => { try { window.print(); } catch (e) { } });",
        "$('back').addEventListener('click', showGrid);",
        "",
        "function showGrid() {",
        "  S.view = 'grid'; $('vDetail').hidden = true; $('vGrid').hidden = false; $('back').hidden = true;",
        "  for (const id of ['q', 'onlyDiff', 'onlySame', 'expAll', 'colAll']) $(id).hidden = false;",
        "  renderGrid();",
        "  window.scrollTo(0, S.gridScroll);",
        "  const row = document.querySelector(`.gr[data-id=\"${S.sel}\"]`); if (row) { row.classList.add('flash'); }",
        "}",
        "function open(n) {",
        "  if (S.view === 'grid') S.gridScroll = window.scrollY;",
        "  S.sel = n.id;",
        "  for (let p = n.parent; p; p = p.parent) S.expanded.add(p.id);",
        "  S.view = 'detail'; $('vGrid').hidden = true; $('vDetail').hidden = false; $('back').hidden = false;",
        "  for (const id of ['q', 'onlyDiff', 'onlySame', 'expAll', 'colAll']) $(id).hidden = true;",
        "  renderDetail();",
        "  $('vDetail').scrollIntoView({ block: 'start' });",
        "  window.scrollBy(0, -70);",
        "}",
        "function crumb(n) {",
        "  const p = []; for (let x = n.parent; x && x.type !== 'root'; x = x.parent) p.unshift(x);",
        "  return `\u003cdiv class=\"crumb\">\u003ca data-back=\"1\">Folder compare\u003c/a>${p.map(x => ` \u203a ${esc(x.name)}`).join('')}\u003c/div>`;",
        "}",
        "$('vDetail').addEventListener('click', e => {",
        "  if (e.target.closest('[data-back]')) { showGrid(); return; }",
        "  const g = e.target.closest('[data-go]'); if (g) { open(S.nodes.get(g.dataset.go)); return; }",
        "  const m = e.target.closest('[data-mode]'); if (m) { S.mode = m.dataset.mode; renderDetail(); return; }",
        "  const kf = e.target.closest('[data-kvf]'); if (kf) { S.kvf = kf.dataset.kvf; renderDetail(); return; }",
        "  const kx = e.target.closest('[data-kvx]'); if (kx) { for (const g of S.kvNames || []) S.kvOpen.set(g, kx.dataset.kvx === '1'); renderDetail(); return; }",
        "  const kg = e.target.closest('[data-kvg]'); if (kg) { const g = kg.dataset.kvg, open = kg.querySelector('.car').getAttribute('aria-expanded') === 'true'; S.kvOpen.set(g, !open); renderDetail(); return; }",
        "  const nv = e.target.closest('[data-nav]'); if (nv) { nav(+nv.dataset.nav); return; }",
        "  const ov = e.target.closest('.ov'); if (ov) { const r = ov.getBoundingClientRect(), f = (e.clientY - r.top) / r.height, box = document.querySelector('.diff'); box.scrollTop = f * (box.scrollHeight - box.clientHeight); }",
        "});",
        "document.addEventListener('keydown', e => {",
        "  if (S.view !== 'detail' || e.target.closest('input')) return;",
        "  if (e.key === 'n' || (e.altKey && e.key === 'ArrowDown')) { nav(1); e.preventDefault(); }",
        "  if (e.key === 'p' || (e.altKey && e.key === 'ArrowUp')) { nav(-1); e.preventDefault(); }",
        "  if (e.key === 'Escape') showGrid();",
        "});",
        "",
        "// ------------------------------------------------------------------ detail views",
        "function headPair(n, la, lb) {",
        "  const box = (m, label) => m ? `\u003cdiv>\u003cb>${esc(label)}\u003c/b>${esc(m.name || '')}${m.info ? '\u003cbr>' + m.info : ''}\u003c/div>` : `\u003cdiv class=\"none\">\u003cb>${esc(label)}\u003c/b>Not present\u003c/div>`;",
        "  return `\u003cdiv class=\"vhead\">${box(la, 'Previous')}${box(lb, 'Current')}\u003c/div>`;",
        "}",
        "const metaInfo = (m, extra) => m ? { name: m.rel, info: esc([human(m.size), m.mtime ? 'modified ' + m.mtime : ''].filter(Boolean).join(' \u00b7 ')) + (m.sha ? `\u003cbr>\u003cspan style=\"color:var(--mute)\">SHA-256 ${esc(m.sha)}\u003c/span>` : '') + (extra || '') } : null;",
        "function renderDetail() {",
        "  const n = S.nodes.get(S.sel), box = $('vDetail');",
        "  let h = crumb(n);",
        "  if (n.type === 'file' || (n.type === 'item' && n.item.kind === 'file')) h += fileView(n);",
        "  else if (n.type === 'props' || (n.type === 'item' && n.item.kind === 'props')) h += kvView(n, n.pp.kv, 'Properties file', metaInfo(n.pp.a), metaInfo(n.pp.b), 'Previous value', 'Current value');",
        "  else if (n.type === 'deploy') h += kvView(n, n.item.overrides, 'broker.xml deployment properties', { name: 'broker.xml in ' + (n.item.a ? fname(n.item.a.rel) : '-') }, { name: 'broker.xml in ' + (n.item.b ? fname(n.item.b.rel) : '-') }, 'Previous override', 'Current override', 'Values built into the BAR, before any properties-file override.');",
        "  else if (n.type === 'eff') h += kvView(n, n.eff.kv, 'Final deployed values', { name: 'BAR + ' + (n.eff.name || 'properties') }, { name: 'BAR + ' + (n.eff.name || 'properties') }, 'Previous final value', 'Current final value', 'What will actually run: each configurable property from broker.xml, with the properties-file value applied on top where it overrides it.');",
        "  else h += itemView(n);",
        "  box.innerHTML = h;",
        "  if (n.type === 'file' || (n.type === 'item' && n.item.kind === 'file')) setupNav();",
        "}",
        "function titleRow(n, title) {",
        "  return `\u003cdiv style=\"display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin-bottom:10px\">\u003ch3 style=\"font-size:21px;overflow-wrap:anywhere\">${esc(title)}\u003c/h3>${pill(n.st)}${n.st !== 'SAME' ? rkp(n.risk) : ''}${uxp(n.st !== 'SAME' && n.ux)}\u003c/div>`;",
        "}",
        "",
        "// side-by-side file compare (WinMerge style)",
        "function inline(x, y) {",
        "  let p = 0; while (p \u003c x.length && p \u003c y.length && x[p] === y[p]) p++;",
        "  let s = 0; while (s \u003c x.length - p && s \u003c y.length - p && x[x.length - 1 - s] === y[y.length - 1 - s]) s++;",
        "  const mk = (t, c) => esc(t.slice(0, p)) + (t.length - s > p ? `\u003cmark class=\"${c}\">${esc(t.slice(p, t.length - s))}\u003c/mark>` : '') + esc(t.slice(t.length - s));",
        "  return [mk(x, 'd'), mk(y, 'a')];",
        "}",
        "function fileView(n) {",
        "  const f = n.fd, it = n.item, single = n.type === 'item';",
        "  const L = f.sa != null ? { name: single ? it.a.rel : f.path.split('!/').join(' \u203a '), info: esc([human(f.sa), f.ta ? (single ? 'modified ' : 'updated in BAR ') + f.ta : '', f.ba ? 'binary' : f.la ? plural(f.la.length, 'line') : ''].filter(Boolean).join(' \u00b7 ')) } : null;",
        "  const R = f.sb != null ? { name: single ? it.b.rel : f.path.split('!/').join(' \u203a '), info: esc([human(f.sb), f.tb ? (single ? 'modified ' : 'updated in BAR ') + f.tb : '', f.bb ? 'binary' : f.lb ? plural(f.lb.length, 'line') : ''].filter(Boolean).join(' \u00b7 ')) } : null;",
        "  let h = titleRow(n, single ? it.name : n.name) + headPair(n, L, R);",
        "  const note = t => `\u003cdiv class=\"note last\">${esc(t)}\u003c/div>`;",
        "  if (f.st === 'SAME') return h + note(f.note || 'Identical in both releases.');",
        "  if (f.st === 'ADDED' || f.st === 'REMOVED') {",
        "    const bin = f.st === 'ADDED' ? f.bb : f.ba;",
        "    if (bin || !f.lines) return h + note((f.note ? f.note + ' ' : '') + (bin ? 'Binary file, ' : 'File ') + 'only in the ' + (f.st === 'ADDED' ? 'current' : 'previous') + ' release.');",
        "    const rows = f.lines.map((t, i) => f.st === 'ADDED'",
        "      ? `\u003ctr class=\"x\">\u003ctd class=\"n\">\u003c/td>\u003ctd class=\"c e\">\u003c/td>\u003ctd class=\"n\">${i + 1}\u003c/td>\u003ctd class=\"c a\">${esc(t)}\u003c/td>\u003c/tr>`",
        "      : `\u003ctr class=\"x\">\u003ctd class=\"n\">${i + 1}\u003c/td>\u003ctd class=\"c d\">${esc(t)}\u003c/td>\u003ctd class=\"n\">\u003c/td>\u003ctd class=\"c e\">\u003c/td>\u003c/tr>`).join('');",
        "    return h + (f.note ? `\u003cdiv class=\"note\">${esc(f.note)}\u003c/div>` : '') + `\u003cdiv class=\"dwrap\">\u003cdiv class=\"diff\">\u003ctable>\u003ccolgroup>\u003ccol class=\"n\">\u003ccol class=\"c\">\u003ccol class=\"n\">\u003ccol class=\"c\">\u003c/colgroup>${rows}\u003c/table>\u003c/div>\u003cdiv class=\"ov\">\u003c/div>\u003c/div>` + ((f.total || 0) > f.lines.length ? note(`Showing the first ${f.lines.length} of ${f.total} lines.`) : '');",
        "  }",
        "  if (!f.d) return h + note(f.note || 'Changed.');",
        "  const ops = f.d.ops, big = ops.length > 6000;",
        "  if (S.mode === 'full' && big && !S.forceFull) S.mode = 'ctx';",
        "  const ctx = S.mode === 'full' ? Infinity : 5;",
        "  // rows: aligned pairs; change blocks pair deletions with insertions line by line",
        "  const rows = []; S.blocks = [];",
        "  let i = 0;",
        "  const keep = new Uint8Array(ops.length);",
        "  ops.forEach((o, k) => { if (o[0]) for (let j = Math.max(0, k - ctx); j \u003c= Math.min(ops.length - 1, k + ctx); j++) keep[j] = 1; });",
        "  let skipped = 0;",
        "  const flushGap = () => { if (skipped) { rows.push(`\u003ctr class=\"gap\">\u003ctd colspan=\"4\">\u22ef ${plural(skipped, 'identical line')} hidden \u22ef\u003c/td>\u003c/tr>`); skipped = 0; } };",
        "  while (i \u003c ops.length) {",
        "    if (ops[i][0] === 0) {",
        "      if (ctx !== Infinity && !keep[i]) { skipped++; i++; continue; }",
        "      flushGap();",
        "      const [, x, y] = ops[i];",
        "      rows.push(`\u003ctr>\u003ctd class=\"n\">${x + 1}\u003c/td>\u003ctd class=\"c\">${esc(f.la[x])}\u003c/td>\u003ctd class=\"n\">${y + 1}\u003c/td>\u003ctd class=\"c\">${esc(f.lb[y])}\u003c/td>\u003c/tr>`); i++; continue;",
        "    }",
        "    flushGap();",
        "    const dels = [], adds = [];",
        "    while (i \u003c ops.length && ops[i][0] !== 0) { (ops[i][0] === 1 ? dels : adds).push(ops[i]); i++; }",
        "    if (D.blank && dels.every(o => !f.la[o[1]].trim()) && adds.every(o => !f.lb[o[2]].trim())) {",
        "      for (let k = 0; k \u003c Math.max(dels.length, adds.length); k++) { const d = dels[k], a = adds[k]; rows.push(`\u003ctr>\u003ctd class=\"n\">${d ? d[1] + 1 : ''}\u003c/td>\u003ctd class=\"c\">\u003c/td>\u003ctd class=\"n\">${a ? a[2] + 1 : ''}\u003c/td>\u003ctd class=\"c\">\u003c/td>\u003c/tr>`); }",
        "      continue;",
        "    }",
        "    const b = S.blocks.length; S.blocks.push({ kind: dels.length && adds.length ? 'c' : dels.length ? 'd' : 'a', row: rows.length, size: Math.max(dels.length, adds.length) });",
        "    for (let k = 0; k \u003c Math.max(dels.length, adds.length); k++) {",
        "      const d = dels[k], a = adds[k];",
        "      let Ls = d ? esc(f.la[d[1]]) : '', Rs = a ? esc(f.lb[a[2]]) : '';",
        "      if (d && a) [Ls, Rs] = inline(f.la[d[1]], f.lb[a[2]]);",
        "      rows.push(`\u003ctr class=\"x\" ${k === 0 ? `data-blk=\"${b}\"` : ''}>\u003ctd class=\"n\">${d ? d[1] + 1 : ''}\u003c/td>\u003ctd class=\"c ${d ? (a ? '' : 'd') : 'e'}\">${Ls}\u003c/td>\u003ctd class=\"n\">${a ? a[2] + 1 : ''}\u003c/td>\u003ctd class=\"c ${a ? (d ? '' : 'a') : 'e'}\">${Rs}\u003c/td>\u003c/tr>`);",
        "    }",
        "  }",
        "  flushGap();",
        "  S.rowCount = rows.length;",
        "  const marks = S.blocks.map((b, k) => `\u003ci class=\"${b.kind === 'a' ? 'a' : b.kind === 'd' ? 'd' : ''}\" data-ovb=\"${k}\" style=\"top:${(b.row / rows.length * 100).toFixed(3)}%;height:${Math.max(0.4, b.size / rows.length * 100).toFixed(3)}%\">\u003c/i>`).join('');",
        "  return h + (f.note ? `\u003cdiv class=\"note\">${esc(f.note)}\u003c/div>` : '')",
        "    + `\u003cdiv class=\"vtools\">\u003cbutton class=\"tb\" data-nav=\"-1\">\u25b2 Previous difference\u003c/button>\u003cbutton class=\"tb\" data-nav=\"1\">\u25bc Next difference\u003c/button>`",
        "    + `\u003cspan class=\"seg\">\u003cbutton data-mode=\"full\" aria-pressed=\"${S.mode === 'full'}\">Whole file\u003c/button>\u003cbutton data-mode=\"ctx\" aria-pressed=\"${S.mode === 'ctx'}\">Only differences\u003c/button>\u003c/span>`",
        "    + `\u003cspan class=\"stat\">\u003cspan id=\"blkPos\">${plural(S.blocks.length, 'difference')}\u003c/span> \u00b7 \u003cspan class=\"a\">+${f.add}\u003c/span> \u003cspan class=\"d\">\u2212${f.del}\u003c/span> lines${big && S.mode === 'ctx' ? ' \u00b7 large file: showing differences only' : ''}\u003c/span>\u003c/div>`",
        "    + `\u003cdiv class=\"dwrap\">\u003cdiv class=\"diff\" id=\"diffBox\">\u003ctable>\u003ccolgroup>\u003ccol class=\"n\">\u003ccol class=\"c\">\u003ccol class=\"n\">\u003ccol class=\"c\">\u003c/colgroup>${rows.join('')}\u003c/table>\u003c/div>\u003cdiv class=\"ov\" title=\"Click to jump\">${marks}\u003c/div>\u003c/div>`;",
        "}",
        "function setupNav() { S.cur = -1; const ov = document.querySelector('.ov'), box = $('diffBox'); if (ov && box) ov.style.height = box.clientHeight + 'px'; }",
        "function nav(dir) {",
        "  if (!S.blocks.length) return;",
        "  S.cur = S.cur \u003c 0 ? (dir > 0 ? 0 : S.blocks.length - 1) : Math.min(S.blocks.length - 1, Math.max(0, S.cur + dir));",
        "  document.querySelectorAll('.diff tr.cur').forEach(r => r.classList.remove('cur'));",
        "  const tr = document.querySelector(`.diff tr[data-blk=\"${S.cur}\"]`), box = $('diffBox');",
        "  if (tr && box) {",
        "    let r = tr; for (let k = 0; k \u003c S.blocks[S.cur].size && r; k++, r = r.nextElementSibling) r.classList.add('cur');",
        "    box.scrollTop = tr.offsetTop - box.clientHeight / 3;",
        "  }",
        "  const pos = $('blkPos'); if (pos) pos.textContent = `Difference ${S.cur + 1} of ${S.blocks.length}`;",
        "}",
        "",
        "// key/value compare (properties, broker.xml, final values)",
        "function kvView(n, kv, title, ha, hb, la, lb, help) {",
        "  const isItem = n.type === 'item';",
        "  let h = titleRow(n, isItem ? n.item.name : title) + (help ? `\u003cp class=\"crumb\">${esc(help)}\u003c/p>` : '') + headPair(n, ha, hb);",
        "  const d = kv.filter(k => k.st !== 'SAME').length;",
        "  const show = kv.filter(k => S.kvf === 'all' || (S.kvf === 'same' ? k.st === 'SAME' : k.st !== 'SAME'));",
        "  // group by application (where the setting is set); settings not found in the BAR are grouped by flow",
        "  const anyLoc = kv.some(k => k.loc);",
        "  const groupOf = k => k.loc ? k.loc.split(', ')[0].split(' > ')[0] : anyLoc ? 'Not set in the BAR' : (k.key.includes('#') ? k.key.slice(0, k.key.indexOf('#')) : 'Other settings');",
        "  const groups = new Map();",
        "  for (const k of show) { const g = groupOf(k); if (!groups.has(g)) groups.set(g, []); groups.get(g).push(k); }",
        "  const names = [...groups.keys()].sort((x, y) => (x === 'Not set in the BAR') - (y === 'Not set in the BAR') || x.localeCompare(y));",
        "  const gid = g => n.id + '|' + g;",
        "  if (!S.kvOpen) S.kvOpen = new Map();",
        "  const isOpen = g => S.kvOpen.has(gid(g)) ? S.kvOpen.get(gid(g)) : (names.length \u003c= 3 || groups.get(g).some(k => k.st !== 'SAME'));",
        "  S.kvNames = names.map(gid);",
        "  h += `\u003cdiv class=\"vtools\">\u003cspan class=\"seg\">${[['diff', 'Only differences'], ['all', 'All'], ['same', 'Only identical']].map(([v, l]) => `\u003cbutton data-kvf=\"${v}\" aria-pressed=\"${S.kvf === v}\">${l}\u003c/button>`).join('')}\u003c/span>`",
        "    + `\u003cbutton class=\"tb\" data-kvx=\"1\">Expand all\u003c/button>\u003cbutton class=\"tb\" data-kvx=\"0\">Collapse all\u003c/button>`",
        "    + `\u003cspan class=\"crumb\" style=\"margin:0\">${plural(d, 'difference')} in ${plural(kv.length, 'key')} \u00b7 ${plural(names.length, anyLoc ? 'application' : 'group')}\u003c/span>\u003c/div>`;",
        "  const cell = (k, s) => {",
        "    const present = s === 'L' ? k.st !== 'ADDED' : k.st !== 'REMOVED', v = s === 'L' ? k.a : k.b, src = s === 'L' ? k.srcA : k.srcB;",
        "    if (!present) return `\u003ctd class=\"v ${s} none\">\u003c/td>`;",
        "    return `\u003ctd class=\"v ${s}\">${esc(v)}${src ? `\u003cspan class=\"src\">from ${esc(src)}\u003c/span>` : ''}\u003c/td>`;",
        "  };",
        "  const tr = k => `\u003ctr class=\"${k.st}\">\u003ctd>${pill(k.st)}${k.st !== 'SAME' ? '\u003cbr>' + rkp(k.risk) : ''}${k.unexp ? '\u003cbr>' + uxp(true) : ''}${k.conf ? '\u003cbr>\u003cspan class=\"rk rk-M\" title=\"Different values in different broker.xml files\">Conflict\u003c/span>' : ''}\u003c/td>\u003ctd class=\"v\">${esc(k.key)}${k.loc ? `\u003cspan class=\"src\">set in: ${esc(k.loc)}\u003c/span>` : ''}\u003c/td>${cell(k, 'L')}${cell(k, 'R')}\u003c/tr>`;",
        "  const body = names.map(g => {",
        "    const rows = groups.get(g), op = isOpen(g), c = st => rows.filter(k => k.st === st).length, hi = rows.some(k => k.st !== 'SAME' && k.risk === 'H');",
        "    const cnt = [[c('CHANGED'), 'changed', 'c'], [c('ADDED'), 'new', 'a'], [c('REMOVED'), 'removed', 'd'], [c('SAME'), 'same', '']].filter(x => x[0]).map(([v, w, cl]) => `\u003cspan class=\"${cl}\">${v} ${w}\u003c/span>`).join(' \u00b7 ');",
        "    return `\u003ctr class=\"grp\" data-kvg=\"${esc(gid(g))}\">\u003ctd colspan=\"4\">\u003cbutton class=\"car\" aria-expanded=\"${op}\" aria-label=\"${op ? 'Collapse' : 'Expand'} ${esc(g)}\">${CARET}\u003c/button>\u003cspan class=\"ico\">${anyLoc ? ICON.container : ICON.kv}\u003c/span>\u003cb>${esc(g)}\u003c/b> ${hi ? rkp('H') : ''}\u003cspan class=\"cnt\">${cnt}\u003c/span>\u003c/td>\u003c/tr>` + (op ? rows.map(tr).join('') : '');",
        "  }).join('');",
        "  h += `\u003cdiv class=\"kvbox\">\u003ctable class=\"kv\">\u003ccolgroup>\u003ccol style=\"width:105px\">\u003ccol style=\"width:32%\">\u003ccol>\u003ccol>\u003c/colgroup>\u003cthead>\u003ctr>\u003cth>Status\u003c/th>\u003cth>Key\u003c/th>\u003cth>${esc(la)}\u003c/th>\u003cth>${esc(lb)}\u003c/th>\u003c/tr>\u003c/thead>\u003ctbody>${body || `\u003ctr>\u003ctd colspan=\"4\" style=\"color:var(--mute)\">${S.kvf === 'same' ? 'No identical keys.' : S.kvf === 'all' ? 'No keys.' : 'No differences.'}\u003c/td>\u003c/tr>`}\u003c/tbody>\u003c/table>\u003c/div>`;",
        "  return h;",
        "}",
        "",
        "// BAR / folder / application overview",
        "function itemView(n) {",
        "  const it = n.item;",
        "  if (n.type === 'folder' || n.type === 'container') {",
        "    const c = n.type === 'container' ? it.conts.get(n.cpath) : null;",
        "    let h = titleRow(n, n.name) + headPair(n, n.L ? { name: n.name, info: c && c.a ? 'Built into the BAR ' + esc(c.a) : '' } : null, n.R ? { name: n.name, info: c && c.b ? 'Built into the BAR ' + esc(c.b) : '' } : null);",
        "    return h + changedList(n);",
        "  }",
        "  let h = titleRow(n, it.name + (it.ver ? '  (' + it.ver + ')' : '')) + headPair(n, metaInfo(it.a), metaInfo(it.b));",
        "  if (it.identical) h += `\u003cdiv class=\"note last\">The two files are byte-for-byte identical.\u003c/div>`;",
        "  if (it.review.length) h += `\u003cdiv class=\"warnbox\">\u003cb>To review\u003c/b>\u003cul>${it.review.map(w => `\u003cli>${esc(w)}\u003c/li>`).join('')}\u003c/ul>\u003c/div>`;",
        "  const apps = appsOf(n);",
        "  if (apps.length) {",
        "    h += `\u003cdiv class=\"sec\">\u003ch4>Applications and libraries: build dates\u003c/h4>\u003cdiv class=\"scroll\">\u003ctable class=\"t\">\u003cthead>\u003ctr>\u003cth>Status\u003c/th>\u003cth>Name\u003c/th>\u003cth>Type\u003c/th>\u003cth>Previous build date\u003c/th>\u003cth>Current build date\u003c/th>\u003cth>Changed / new / removed files\u003c/th>\u003c/tr>\u003c/thead>\u003ctbody>`",
        "      + apps.map(a => `\u003ctr class=\"link\" data-go=\"${a.node.id}\">\u003ctd>${pill(a.node.st)}${a.node.st !== 'SAME' && a.node.risk === 'H' ? ' ' + rkp('H') : ''}\u003c/td>\u003ctd>${esc(a.node.name)}\u003c/td>\u003ctd>${esc(a.node.ctype)}\u003c/td>\u003ctd>${esc(a.c ? a.c.a || '\u2014' : '\u2014')}\u003c/td>\u003ctd>${esc(a.c ? a.c.b || '\u2014' : '\u2014')}\u003c/td>\u003ctd>${a.node.c.chg} / ${a.node.c.add} / ${a.node.c.del}\u003c/td>\u003c/tr>`).join('')",
        "      + `\u003c/tbody>\u003c/table>\u003c/div>\u003c/div>`;",
        "  }",
        "  const kids = n.children.filter(c => c.type === 'eff' || c.type === 'deploy' || c.type === 'props');",
        "  if (kids.length) h += `\u003cdiv class=\"sec\">\u003ch4>Configuration\u003c/h4>\u003cdiv class=\"scroll\">\u003ctable class=\"t\">\u003ctbody>${kids.map(c => `\u003ctr class=\"link\" data-go=\"${c.id}\">\u003ctd style=\"width:110px\">${pill(c.st)}\u003c/td>\u003ctd>${esc(c.type === 'props' ? 'Properties file: ' + (c.nameR || c.nameL) : c.name)}\u003c/td>\u003ctd>${c.keys ? plural(c.keys, 'key') + ' differ' : 'identical'} ${c.st !== 'SAME' ? rkp(c.risk) : ''}\u003c/td>\u003c/tr>`).join('')}\u003c/tbody>\u003c/table>\u003c/div>\u003c/div>`;",
        "  return h + changedList(n);",
        "}",
        "function appsOf(n) {",
        "  const out = [];",
        "  (function walk(x) { for (const c of x.children) { if (c.type === 'container' && c.parent.type !== 'container' && !c.parent.cpath) out.push({ node: c, c: n.item.conts.get(c.cpath) }); else if (c.type === 'folder') walk(c); } })(n);",
        "  return out;",
        "}",
        "function changedList(n) {",
        "  const leaves = []; (function walk(x) { for (const c of x.children) { if (c.type === 'file' && c.st !== 'SAME') leaves.push(c); else if (!isLeaf(c)) walk(c); } })(n);",
        "  if (!leaves.length) return `\u003cdiv class=\"sec\">\u003ch4>Files\u003c/h4>\u003cp class=\"crumb\">No file changed here.\u003c/p>\u003c/div>`;",
        "  return `\u003cdiv class=\"sec\">\u003ch4>Changed files (${leaves.length})\u003c/h4>\u003cdiv class=\"scroll\">\u003ctable class=\"t\">\u003cthead>\u003ctr>\u003cth>Status\u003c/th>\u003cth>File\u003c/th>\u003cth>Lines\u003c/th>\u003c/tr>\u003c/thead>\u003ctbody>`",
        "    + leaves.slice(0, 500).map(l => `\u003ctr class=\"link\" data-go=\"${l.id}\">\u003ctd style=\"width:150px\">${pill(l.st)} ${l.risk === 'H' ? rkp('H') : ''}${uxp(l.ux)}\u003c/td>\u003ctd style=\"font-family:Consolas,monospace;font-size:12.5px\">${esc(l.fd.path.split('!/').join(' \u203a '))}\u003c/td>\u003ctd style=\"width:110px\">${l.fd.d ? `+${l.fd.add} \u2212${l.fd.del}` : ''}\u003c/td>\u003c/tr>`).join('')",
        "    + `\u003c/tbody>\u003c/table>\u003c/div>${leaves.length > 500 ? `\u003cp class=\"crumb\">Showing 500 of ${leaves.length}.\u003c/p>` : ''}\u003c/div>`;",
        "}",
        "",
        "// ------------------------------------------------------------------ summary",
        "function highList() {",
        "  const H = [];",
        "  (function walk(n) {",
        "    for (const c of n.children) {",
        "      if (c.st === 'SAME') continue;",
        "      if (c.risk === 'H' && (c.type === 'file' || c.type === 'props' || c.type === 'deploy' || (c.type === 'item' && (c.item.kind !== 'archive' || c.st === 'ADDED' || c.st === 'REMOVED')))) {",
        "        const p = []; for (let x = c; x && x.type !== 'root'; x = x.parent) p.unshift(x.type === 'props' ? (x.nameR || x.nameL) : x.name);",
        "        let what = LAB[c.st];",
        "        if (c.type === 'props' || c.type === 'deploy') { const hk = (c.type === 'props' ? c.pp.kv : c.item.overrides).filter(k => k.st !== 'SAME' && k.risk === 'H').map(k => k.key); what = plural(hk.length, 'high-risk setting') + ', e.g. ' + hk.slice(0, 3).join(', ') + (hk.length > 3 ? ', \u2026' : ''); }",
        "        else if (c.fd && c.fd.d) what = '+' + c.fd.add + ' \u2212' + c.fd.del + ' lines';",
        "        H.push(`\u003cli>\u003ca data-go=\"${c.id}\">${esc(p.join(' \u203a '))}\u003c/a>: ${esc(what)} ${uxp(c.ux)}\u003c/li>`);",
        "        if (c.type !== 'item') continue;",
        "      }",
        "      if (!isLeaf(c) || c.type === 'item') walk(c);",
        "    }",
        "  })(S.root);",
        "  return H;",
        "}",
        "function renderSummary() {",
        "  const its = S.items, by = s => its.filter(i => i.st === s).length;",
        "  const diffs = its.filter(i => i.st !== 'SAME').length, warn = its.reduce((t, i) => t + i.review.length, 0);",
        "  const files = its.reduce((t, i) => t + (i.kind === 'archive' ? i.counts.chg + i.counts.add + i.counts.del : 0), 0);",
        "  const high = its.reduce((t, i) => t + i.high, 0), unexp = its.reduce((t, i) => t + i.unexpected, 0);",
        "  const apps = []; for (const i of its) if (i.kind === 'archive' && i.node) apps.push(...appsOf(i.node)); const ab = st => apps.filter(a => a.node.st === st).length;",
        "  const n = (v, w, cls) => `\u003cspan class=\"${cls || ''}\">\u003cstrong>${v}\u003c/strong>${w}\u003c/span>`;",
        "  const typeOf = i => { const nm = fname((i.b || i.a || {}).rel || i.name), m = /\\.([^.]+)$/.exec(nm); return m ? m[1].toUpperCase() + ' files' : 'Files without extension'; };",
        "  const groups = new Map(); for (const i of its) { const t = typeOf(i); if (!groups.has(t)) groups.set(t, []); groups.get(t).push(i); }",
        "  const order = [...groups.keys()].sort((x, y) => (y === 'BAR files') - (x === 'BAR files') || x.localeCompare(y));",
        "  const L = [];",
        "  for (const t of order) { const g = groups.get(t), c = st => g.filter(i => i.st === st).length;",
        "    L.push(`\u003cdiv class=\"line\">\u003cb>${esc(t)}\u003c/b>${n(g.length, 'compared')}${n(c('CHANGED'), 'changed', 'c')}${n(c('ADDED'), 'new', 'a')}${n(c('REMOVED'), 'removed', 'd')}${n(c('SAME'), 'identical')}${c('ERROR') ? n(c('ERROR'), 'errors', 'd') : ''}\u003c/div>`); }",
        "  if (apps.length) L.push(`\u003cdiv class=\"line\">\u003cb>Applications\u003c/b>${n(ab('SAME'), 'identical')}${n(ab('CHANGED'), 'changed', 'c')}${n(ab('ADDED'), 'new', 'a')}${n(ab('REMOVED'), 'removed', 'd')}\u003c/div>`);",
        "  const hiN = highList().length;",
        "  L.push(`\u003cdiv class=\"line\">\u003cb>Needs attention\u003c/b>\u003ca data-open=\"hiBox\">${n(hiN, 'high-risk change' + (hiN === 1 ? '' : 's'), 'd')}\u003c/a>\u003ca data-open=\"reviewBox\">${n(warn, 'point' + (warn === 1 ? '' : 's') + ' to review', 'w')}\u003c/a>${D.expect ? n(unexp, 'unexpected', 'd') : ''}\u003c/div>`);",
        "  $('cards').innerHTML = L.join('');",
        "  const H = highList();",
        "  $('hiBox').innerHTML = H.length ? `\u003cdetails class=\"panel hi\">\u003csummary>${plural(H.length, 'high-risk change')}: check these first\u003c/summary>\u003cul>${H.slice(0, 60).join('')}${H.length > 60 ? `\u003cli>\u2026 and ${H.length - 60} more (red High marks in the folder compare)\u003c/li>` : ''}\u003c/ul>\u003c/details>` : '';",
        "  const rv = its.filter(i => i.review.length);",
        "  $('reviewBox').innerHTML = rv.length ? `\u003cdetails class=\"panel rv\">\u003csummary>${plural(warn, 'point')} to review\u003c/summary>\u003cul>${rv.map(i => i.review.map(w => `\u003cli>\u003ca data-go=\"${i.node.id}\">${esc(i.name)}\u003c/a>: ${esc(w)}\u003c/li>`).join('')).join('')}\u003c/ul>\u003c/details>` : '';",
        "}",
        "$('cards').addEventListener('click', e => { const a = e.target.closest('[data-open]'); if (!a) return; const d = $(a.dataset.open).querySelector('details'); if (d) { d.open = true; d.scrollIntoView({ behavior: 'smooth', block: 'start' }); } });",
        "for (const id of ['hiBox', 'reviewBox']) $(id).addEventListener('click', e => { const a = e.target.closest('[data-go]'); if (a) { e.preventDefault(); open(S.nodes.get(a.dataset.go)); } });",
        "",
        "// ------------------------------------------------------------------ start",
        "$('gen').textContent = 'Generated ' + D.generated + ' by BarCompare ' + (D.version || '') + (D.ws ? ' \u00b7 spaces ignored' : '') + (D.blank ? ' \u00b7 empty lines ignored' : '') + (D.strict ? ' \u00b7 build-only changes shown' : ' \u00b7 build-only changes ignored') + (D.metaOnly ? ' \u00b7 META-INF: only broker.xml compared' : '') + (D.expect ? ' \u00b7 expected changes: ' + D.expect : '') + (D.settings ? ' \u00b7 config: ' + D.settings : '') + (D.ignored && D.ignored.length ? ' \u00b7 skipped: ' + D.ignored.join(', ') : '') + (D.secrets ? ' \u00b7 secret values shown' : ' \u00b7 secret values masked');",
        "const fileUrl = p => 'file:///' + encodeURI(String(p || '').replace(/\\\\/g, '/').replace(/^\\/+/, '')).replace(/#/g, '%23').replace(/\\?/g, '%3F');",
        "$('srcA').textContent = D.prevPath; $('srcA').href = fileUrl(D.prevDir || D.prevPath);",
        "$('srcB').textContent = D.currPath; $('srcB').href = fileUrl(D.currDir || D.currPath);",
        "document.querySelector('.src').addEventListener('click', async e => {",
        "  const b = e.target.closest('[data-copy]'); if (!b) return;",
        "  const text = D[b.dataset.copy] || '';",
        "  let ok = false;",
        "  try { await navigator.clipboard.writeText(text); ok = true; } catch (x) {",
        "    const t = document.createElement('textarea'); t.value = text; document.body.appendChild(t); t.select();",
        "    try { ok = document.execCommand('copy'); } catch (y) { } t.remove();",
        "  }",
        "  b.textContent = ok ? 'Copied' : 'Copy failed'; setTimeout(() => b.textContent = 'Copy path', 1500);",
        "});",
        "load(); buildTree();",
        "(function exp(n) { if (n.children.length && !isLeaf(n) && (n.st !== 'SAME' || n.type === 'root')) { S.expanded.add(n.id); n.children.forEach(exp); } })(S.root);",
        "renderSummary(); renderGrid();",
        "}",
        "\u003c/script>",
        "\u003c/body>",
        "\u003c/html>"
    };

    static void writeFile(Path p, String s) throws IOException {
        Path parent = p.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.write(p, s.getBytes(StandardCharsets.UTF_8));
    }
}
