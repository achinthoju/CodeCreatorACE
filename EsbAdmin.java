import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ESB Admin - Linux / MQ / ACE administration over SSH (uses the JSch jar in lib).
 *
 * Every host, user, password, path, queue name pattern and command format comes from
 * config/esb-support.properties (section "ESB Admin"). This file contains no environment data.
 *
 * Registered from EsbSupportServer with one line:  EsbAdmin.register(server, cfg, configFile);
 */
public class EsbAdmin {

    // ------------------------------------------------------------------ config
    private static Properties cfg;
    private static final Map<String, Host> HOSTS = new LinkedHashMap<>();
    private static final Map<String, String[]> LOGS = new LinkedHashMap<>(); // key -> {label, pathTemplate}
    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_USED = new ConcurrentHashMap<>();
    static int sshIdleMinutes = 30;
    private static int cmdTimeoutSec, deployTimeoutSec, sshTimeoutSec, maxBarMb;
    private static final int MAX_OUTPUT = 5_000_000;

    // names that are put into shell commands must match these (prevents command injection)
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9._@#%+-]{1,128}$");
    private static final Pattern QNAME = Pattern.compile("^[A-Za-z0-9._/%]{1,48}$");
    private static final Pattern BAR = Pattern.compile("^[A-Za-z0-9._-]{1,150}\\.bar$");
    private static final Pattern PATH = Pattern.compile("^[A-Za-z0-9._/!~-]+$");

    static class Host {
        String key, label, env, address, user, pass, keyFile;
        int port = 22;
    }

    private static final String ADMIN_TEMPLATE = String.join(System.lineSeparator(),
            "",
            "# =====================================================================",
            "# ESB Admin (Linux / MQ / ACE over SSH) - added automatically.",
            "# Fill in the hosts below, then restart run.bat.",
            "# =====================================================================",
            "",
            "# ---- Admin page (esb-admin.html). Own port = separate address for ESB Admin.",
            "# Leave empty to serve it from the support page's port at /esb-admin.html",
            "admin.server.port=",
            "",
            "# ---- Hosts: one block per Linux server. env groups them in the first dropdown.",
            "admin.host.sit1.env=SIT",
            "admin.host.sit1.label=SIT server 1",
            "admin.host.sit1.address=LINUX_HOST_OR_IP",
            "admin.host.sit1.port=22",
            "admin.host.sit1.username=CHANGE_ME",
            "admin.host.sit1.password=CHANGE_ME",
            "# optional instead of password: admin.host.sit1.key-file=C:/keys/id_rsa",
            "",
            "#admin.host.uat1.env=UAT",
            "#admin.host.uat1.label=UAT server 1",
            "#admin.host.uat1.address=LINUX_HOST_OR_IP",
            "#admin.host.uat1.port=22",
            "#admin.host.uat1.username=${ESB_UAT_SSH_USER}",
            "#admin.host.uat1.password=${ESB_UAT_SSH_PASSWORD}",
            "",
            "# ---- SSH",
            "admin.ssh.timeout-seconds=20",
            "# no = accept server keys without a known_hosts file. For stricter checking set yes + known-hosts path.",
            "admin.ssh.strict-host-key-checking=no",
            "admin.ssh.known-hosts=",
            "admin.command-timeout-seconds=120",
            "# Disconnect from a server that was not used for this many minutes (0 = never)",
            "admin.idle-timeout-minutes=30",
            "",
            "# ---- Shell setup run before every command (loads MQ + ACE environment)",
            "admin.shell.setup=. ~/.bash_profile >/dev/null 2>&1; . /opt/ibm/ace-12/server/bin/mqsiprofile >/dev/null 2>&1",
            "",
            "# ---- MQ / ACE commands. Placeholders: {NODE} {SERVER} {APP} {QMGR}",
            "admin.cmd.qmgrs=dspmq",
            "admin.cmd.nodes=mqsilist",
            "admin.cmd.servers=mqsilist {NODE}",
            "admin.cmd.apps=mqsilist {NODE} -e {SERVER}",
            "admin.cmd.app=mqsilist {NODE} -e {SERVER} -k {APP}",
            "admin.cmd.detail-suffix=-d2",
            "admin.cmd.node.start=mqsistart {NODE}",
            "admin.cmd.node.stop=mqsistop {NODE}",
            "admin.cmd.server.start=mqsistartmsgflow {NODE} -e {SERVER}",
            "admin.cmd.server.stop=mqsistopmsgflow {NODE} -e {SERVER}",
            "admin.cmd.app.start=mqsistartmsgflow {NODE} -e {SERVER} -k {APP}",
            "admin.cmd.app.stop=mqsistopmsgflow {NODE} -e {SERVER} -k {APP}",
            "",
            "# ---- Queues used by an application: only the application's own folder is read (.msgflow, not subflows).",
            "# admin.flow.app-dir = exact folder of the application (leave empty to locate it automatically)",
            "# admin.flow.search-dir = where to look for a folder named exactly like the application",
            "admin.flow.app-dir=",
            "admin.flow.search-dir=/var/mqsi/components/{NODE}/servers/{SERVER}",
            "admin.flow.queue-attributes=queueName,replyToQ",
            "",
            "# ---- Create queues for the selected application.",
            "# {APP} = application name as deployed",
            "# {APP_QNAME} (same as {APP_UPPER}) = capitals, prefix removed, _REST -> .REST (XYZ_InquireRate_Rest -> INQUIRERATE.REST)",
            "# {APP_CORE} = capitals without prefix and suffix (XYZ_InquireRate_Rest -> INQUIRERATE)",
            "# {QUEUE} = each name below, {QMGR} = queue manager",
            "admin.app.strip-suffixes=_Rest,_Soap,_MQ,_App,_Service,_Srv",
            "# leading prefix to drop, as a regular expression (default: 2-4 capital letters + underscore)",
            "admin.app.strip-prefix-pattern=^[A-Z]{2,4}_",
            "admin.queue.names=PREFIX.{APP_QNAME}.REQ,PREFIX.{APP_QNAME}.RES",
            "admin.queue.define=DEFINE QL({QUEUE}) DESCR('{QUEUE}') USAGE(NORMAL) BOQNAME(BACKOUT_QUEUE_NAME) QDEPTHHI(40) QDEPTHLO(20) QDPHIEV(ENABLED) QDPMAXEV(ENABLED) MAXDEPTH(5000)",
            "admin.queue.auth=setmqaut -m {QMGR} -n '{QUEUE}' -t queue -g MQ_GROUP_NAME +browse +get +inq +put",
            "",
            "# ---- BAR deploy",
            "# false = hide the Deploy tab and refuse uploads / deploys",
            "admin.deploy.enabled=true",
            "admin.bar.upload-dir=/tmp/esb_bar_uploads",
            "admin.bar.max-mb=200",
            "admin.deploy.command=mqsideploy {NODE} -e {SERVER} -a {BARFILE} -w 600",
            "admin.deploy.timeout-seconds=900",
            "",
            "# ---- Logs. Placeholders: {QMGR} {QMGR_DIR} (dots become !) {NODE} {SERVER}",
            "admin.log.broker.label=Broker log (/var/log/messages)",
            "admin.log.broker.path=/var/log/messages",
            "admin.log.qmgr.label=Queue manager error log",
            "admin.log.qmgr.path=/var/mqm/qmgrs/{QMGR_DIR}/errors/AMQERR01.LOG",
            "admin.log.mqsys.label=MQ system error log",
            "admin.log.mqsys.path=/var/mqm/errors/AMQERR01.LOG",
            "admin.log.server.label=Integration server events log",
            "admin.log.server.path=/var/mqsi/components/{NODE}/servers/{SERVER}/log/integration_server.{SERVER}.events.txt",
            "admin.log.scan-lines=200000",
            "",
            "# ---- Command box: commands matching this ask for confirmation first",
            "admin.exec.confirm-pattern=\\\\b(rm|rmdir|mv|kill|pkill|killall|shutdown|reboot|halt|endmqm|dltmqm|strmqm|mqsistop|mqsistart|mqsideploy|mqsideletebroker|mqsicreatebroker|chmod|chown|truncate|dd|mkfs|crontab|sed\\\\s+-i)\\\\b|>",
            "");

    // ------------------------------------------------------------------ setup
    static void register(HttpServer mainServer, Properties config, Path configFile) throws IOException {
        boolean hasAdmin = config.stringPropertyNames().stream().anyMatch(k -> k.startsWith("admin."));
        if (!hasAdmin) {
            Files.write(configFile, ADMIN_TEMPLATE.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
            System.out.println("Added the ESB Admin section to " + configFile + " - fill in the hosts and restart.");
            try (java.io.Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
                config.load(r);
            }
        }
        cfg = config;
        cmdTimeoutSec = intCfg("admin.command-timeout-seconds", 120);
        deployTimeoutSec = intCfg("admin.deploy.timeout-seconds", 900);
        sshTimeoutSec = intCfg("admin.ssh.timeout-seconds", 20);
        maxBarMb = intCfg("admin.bar.max-mb", 200);

        List<String> lines = Files.readAllLines(configFile, StandardCharsets.UTF_8);
        for (String key : keysInOrder(lines, "admin\\.host\\.([A-Za-z0-9_-]+)\\.address")) {
            Host h = new Host();
            h.key = key;
            h.address = c("admin.host." + key + ".address", "");
            h.env = c("admin.host." + key + ".env", "DEFAULT");
            h.label = c("admin.host." + key + ".label", key);
            h.port = intCfg("admin.host." + key + ".port", 22);
            h.user = c("admin.host." + key + ".username", "");
            h.pass = c("admin.host." + key + ".password", "");
            h.keyFile = c("admin.host." + key + ".key-file", "");
            if (h.address.contains("LINUX_HOST") || "CHANGE_ME".equals(h.user)) {
                System.out.println("WARNING: admin host '" + key + "' still has placeholder values in " + configFile);
            }
            HOSTS.put(key, h);
        }
        for (String key : keysInOrder(lines, "admin\\.log\\.([A-Za-z0-9_-]+)\\.path")) {
            LOGS.put(key, new String[]{c("admin.log." + key + ".label", key), c("admin.log." + key + ".path", "")});
        }

        // ---- where the admin page lives: its own port (admin.server.port), or the support page's port at /esb-admin.html
        int mainPort = mainServer.getAddress().getPort();
        int adminPort = intCfg("admin.server.port", 0);
        Path baseDir = configFile.toAbsolutePath().getParent().getParent();
        Path adminHtml = baseDir.resolve(c("admin.server.html-file", "esb-admin.html"));
        boolean ownPort = adminPort > 0 && adminPort != mainPort;
        HttpServer server;
        if (ownPort) {
            String host = c("admin.server.host", c("server.host", "127.0.0.1"));
            server = HttpServer.create(new java.net.InetSocketAddress(host, adminPort), 0);
            server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(intCfg("server.threads", 8)));
            server.createContext("/", ex -> serveAdminPage(ex, adminHtml));
        } else {
            server = mainServer;
            server.createContext("/esb-admin.html", ex -> serveAdminPage(ex, adminHtml));
        }

        ctx(server, "/api/admin/hosts", "GET", b -> hosts());
        ctx(server, "/api/admin/status", "GET", b -> {
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("ssh", sshStatus());
            st.put("sshIdleMinutes", sshIdleMinutes);
            return st;
        });
        ctx(server, "/api/admin/features", "GET", b -> {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("deploy", deployEnabled());
            return f;
        });
        ctx(server, "/api/admin/logsources", "GET", b -> logSources());
        ctx(server, "/api/admin/qmgrs", "POST", EsbAdmin::qmgrs);
        ctx(server, "/api/admin/nodes", "POST", EsbAdmin::nodes);
        ctx(server, "/api/admin/servers", "POST", EsbAdmin::servers);
        ctx(server, "/api/admin/apps", "POST", EsbAdmin::apps);
        ctx(server, "/api/admin/detail", "POST", EsbAdmin::detail);
        ctx(server, "/api/admin/action", "POST", EsbAdmin::action);
        ctx(server, "/api/admin/flowqueues", "POST", EsbAdmin::flowQueues);
        ctx(server, "/api/admin/queue", "POST", EsbAdmin::queue);
        ctx(server, "/api/admin/queues/preview", "POST", b -> createQueues(b, false));
        ctx(server, "/api/admin/queues/create", "POST", b -> createQueues(b, true));
        ctx(server, "/api/admin/deploy", "POST", EsbAdmin::deploy);
        ctx(server, "/api/admin/logs", "POST", EsbAdmin::logs);
        ctx(server, "/api/admin/exec", "POST", EsbAdmin::exec);
        ctx(server, "/api/admin/qmqueues", "POST", EsbAdmin::qmQueues);
        ctx(server, "/api/admin/disconnect", "POST", EsbAdmin::disconnect);
        // BAR upload: raw file bytes in the body, host + file name in the query string
        server.createContext("/api/admin/upload", ex -> EsbSupportServer.handle(ex, "POST", () -> upload(
                EsbSupportServer.query(ex), ex.getRequestBody())));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> SESSIONS.values().forEach(Session::disconnect)));
        // every minute: disconnect SSH sessions not used for admin.idle-timeout-minutes
        int idleMin = intCfg("admin.idle-timeout-minutes", intCfg("esb.idle-timeout-minutes", 30));
        sshIdleMinutes = idleMin;
        if (idleMin > 0) {
            java.util.concurrent.ScheduledExecutorService idle = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "admin-idle");
                t.setDaemon(true);
                return t;
            });
            idle.scheduleAtFixedRate(() -> {
                long limit = System.currentTimeMillis() - idleMin * 60_000L;
                for (String key : new ArrayList<>(SESSIONS.keySet())) {
                    if (LAST_USED.getOrDefault(key, 0L) < limit) {
                        Session s = SESSIONS.remove(key);
                        if (s != null) s.disconnect();
                        EsbSupportServer.log("ADMIN host=" + key + " SSH disconnected after " + idleMin + " min without use");
                    }
                }
            }, 1, 1, java.util.concurrent.TimeUnit.MINUTES);
        }
        if (ownPort) server.start();
        String shown = c("admin.server.host", c("server.host", "127.0.0.1"));
        if ("0.0.0.0".equals(shown)) shown = "localhost";
        System.out.println("ESB Admin running: http://" + (ownPort ? shown + ":" + adminPort + "/" : shown + ":" + mainPort + "/esb-admin.html")
                + "  (" + HOSTS.size() + " host(s), " + LOGS.size() + " log source(s))");
    }

    private static void serveAdminPage(HttpExchange ex, Path file) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!path.equals("/") && !path.equals("/" + file.getFileName())) {
            EsbSupportServer.send(ex, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!Files.exists(file)) {
            EsbSupportServer.send(ex, 500, "text/plain", ("Missing " + file.getFileName()).getBytes(StandardCharsets.UTF_8));
            return;
        }
        EsbSupportServer.send(ex, 200, "text/html; charset=UTF-8", Files.readAllBytes(file));
    }

    interface Handler {
        Object run(Map<String, Object> body) throws Exception;
    }

    private static void ctx(HttpServer server, String path, String method, Handler h) {
        server.createContext(path, ex -> EsbSupportServer.handle(ex, method, () -> {
            Object parsed = "POST".equals(method) ? EsbSupportServer.Json.parse(EsbSupportServer.body(ex)) : new HashMap<>();
            @SuppressWarnings("unchecked")
            Map<String, Object> m = parsed instanceof Map ? (Map<String, Object>) parsed : new HashMap<>();
            return h.run(m);
        }));
    }

    // ------------------------------------------------------------------ lists
    private static Object hosts() {
        List<Object> out = new ArrayList<>();
        for (Host h : HOSTS.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", h.key);
            m.put("label", h.label);
            m.put("env", h.env); // never address, user or password
            out.add(m);
        }
        return out;
    }

    private static Object logSources() {
        List<Object> out = new ArrayList<>();
        LOGS.forEach((k, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("label", v[0]);
            m.put("needs", needs(v[1]));
            out.add(m);
        });
        return out;
    }

    private static List<String> needs(String tpl) {
        List<String> n = new ArrayList<>();
        if (tpl.contains("{QMGR")) n.add("QMGR");
        if (tpl.contains("{NODE}")) n.add("NODE");
        if (tpl.contains("{SERVER}")) n.add("SERVER");
        return n;
    }

    private static Object qmgrs(Map<String, Object> b) throws Exception {
        Map<String, Object> r = run(host(b), c("admin.cmd.qmgrs", "dspmq"), cmdTimeoutSec);
        List<Object> items = new ArrayList<>();
        Matcher m = Pattern.compile("QMNAME\\(([^)]+)\\)\\s+STATUS\\(([^)]+)\\)").matcher(str(r.get("output")));
        while (m.find()) items.add(item(m.group(1), m.group(2), null));
        r.put("items", items);
        return r;
    }

    private static Object nodes(Map<String, Object> b) throws Exception {
        Map<String, Object> r = run(host(b), c("admin.cmd.nodes", "mqsilist"), cmdTimeoutSec);
        List<Object> items = new ArrayList<>();
        Matcher m = Pattern.compile("Integration node '([^']+)'(?:[^\\n]*?queue manager '([^']*)')?[^\\n]*?\\bis (\\w+)").matcher(str(r.get("output")));
        while (m.find()) items.add(item(m.group(1), m.group(3), m.group(2)));
        r.put("items", items);
        return r;
    }

    private static Object servers(Map<String, Object> b) throws Exception {
        Map<String, String> v = names(b, "NODE");
        Map<String, Object> r = run(host(b), fill(c("admin.cmd.servers", "mqsilist {NODE}"), v), cmdTimeoutSec);
        List<Object> items = new ArrayList<>();
        Matcher m = Pattern.compile("Integration server '([^']+)'[^\\n]*?\\bis (\\w+)").matcher(str(r.get("output")));
        while (m.find()) items.add(item(m.group(1), m.group(2), null));
        r.put("items", items);
        return r;
    }

    private static Object apps(Map<String, Object> b) throws Exception {
        Map<String, String> v = names(b, "NODE", "SERVER");
        Map<String, Object> r = run(host(b), fill(c("admin.cmd.apps", "mqsilist {NODE} -e {SERVER}"), v), cmdTimeoutSec);
        List<Object> items = new ArrayList<>();
        Matcher m = Pattern.compile("(Application|REST API|Service|Shared library|Static library|Library|Policy project) '([^']+)'[^\\n]*?\\bis (\\w+)").matcher(str(r.get("output")));
        Set<String> seen = new HashSet<>();
        while (m.find()) if (seen.add(m.group(2))) items.add(item(m.group(2), m.group(3), m.group(1)));
        r.put("items", items);
        return r;
    }

    private static Map<String, Object> item(String name, String status, String extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        String s = status == null ? "" : status.trim();
        m.put("status", s.isEmpty() ? "" : s.substring(0, 1).toUpperCase() + s.substring(1).toLowerCase());
        if (extra != null) m.put("extra", extra);
        return m;
    }

    // ------------------------------------------------------------------ details / start / stop
    private static Object detail(Map<String, Object> b) throws Exception {
        String level = str(b.get("level"));
        String tpl;
        Map<String, String> v;
        switch (level) {
            case "node": v = names(b, "NODE"); tpl = c("admin.cmd.servers", "mqsilist {NODE}"); break;
            case "server": v = names(b, "NODE", "SERVER"); tpl = c("admin.cmd.apps", "mqsilist {NODE} -e {SERVER}"); break;
            case "app": v = names(b, "NODE", "SERVER", "APP"); tpl = c("admin.cmd.app", "mqsilist {NODE} -e {SERVER} -k {APP}"); break;
            default: throw new IllegalArgumentException("level must be node, server or app");
        }
        return run(host(b), fill(tpl, v) + " " + c("admin.cmd.detail-suffix", "-d2"), cmdTimeoutSec);
    }

    private static Object action(Map<String, Object> b) throws Exception {
        String level = str(b.get("level")), op = str(b.get("op"));
        if (!op.equals("start") && !op.equals("stop")) throw new IllegalArgumentException("op must be start or stop");
        Map<String, String> v;
        switch (level) {
            case "node": v = names(b, "NODE"); break;
            case "server": v = names(b, "NODE", "SERVER"); break;
            case "app": v = names(b, "NODE", "SERVER", "APP"); break;
            default: throw new IllegalArgumentException("level must be node, server or app");
        }
        String tpl = c("admin.cmd." + level + "." + op, "");
        if (tpl.isEmpty()) throw new IllegalArgumentException("admin.cmd." + level + "." + op + " is not set in the config file");
        return run(host(b), fill(tpl, v), deployTimeoutSec);
    }

    // ------------------------------------------------------------------ queues
    private static Object flowQueues(Map<String, Object> b) throws Exception {
        Map<String, String> v = names(b, "NODE", "SERVER", "APP");
        String base = pathFill(c("admin.flow.search-dir", "/var/mqsi/components/{NODE}/servers/{SERVER}"), v);
        List<String> attrs = new ArrayList<>();
        for (String a : c("admin.flow.queue-attributes", "queueName,replyToQ").split(",")) {
            if (a.trim().matches("[A-Za-z]+")) attrs.add(a.trim());
        }
        // Only the application's own folder is searched: either configured exactly (admin.flow.app-dir),
        // or located by a quick folder-name lookup (no files are read while locating it).
        String appDirTpl = c("admin.flow.app-dir", "");
        String locate = appDirTpl.isEmpty()
                ? "D=$(find \"$B\" -maxdepth 4 -type d -iname '" + v.get("APP") + "' 2>/dev/null | head -1); "
                  + "[ -z \"$D\" ] && D=$(find \"$B\" -maxdepth 4 -type d -iname '*" + appCore(v.get("APP")) + "*' 2>/dev/null | head -1); "
                : "D='" + pathFill(appDirTpl, v) + "'; [ -d \"$D\" ] || D=''; ";
        String flowFiles = "find \"$D\" -type f \\( -name '*.msgflow' -o -name '*.cmf' \\)"; // main flows only, no subflows
        String cmd = "B='" + base + "'; " + locate
                + "if [ -z \"$D\" ]; then echo \"Application folder '" + v.get("APP") + "' (or *" + appCore(v.get("APP")) + "*) not found under $B\"; exit 0; fi; "
                + "echo \"Application folder: $D - $(" + flowFiles + " | wc -l) flow file(s)\"; "
                + flowFiles + " -exec grep -HoE '(" + String.join("|", attrs) + ")=\"[^\"]+\"' {} + 2>/dev/null";
        Map<String, Object> r = run(host(b), cmd, cmdTimeoutSec);
        Map<String, Set<String>> byQueue = new TreeMap<>();
        Matcher m = Pattern.compile("(?m)^([^:\\n]+):[A-Za-z]+=\"([^\"]+)\"").matcher(str(r.get("output")));
        while (m.find()) {
            String file = m.group(1);
            file = file.startsWith(base) ? file.substring(base.length()).replaceFirst("^/", "") : file;
            file = file.replaceFirst("^.*/", ""); // just the flow file name
            byQueue.computeIfAbsent(m.group(2), k -> new TreeSet<>()).add(file);
        }
        List<Object> items = new ArrayList<>();
        byQueue.forEach((q, files) -> {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("name", q);
            it.put("files", new ArrayList<>(files));
            items.add(it);
        });
        r.put("items", items);
        r.put("dir", base);
        return r;
    }

    /** Application name in capitals without suffixes such as _Rest (for queue names). */
    private static String appCore(String app) {
        String core = app;
        String pre = c("admin.app.strip-prefix-pattern", "^[A-Z]{2,4}_");
        if (!pre.isEmpty()) {
            try {
                String cut = core.replaceFirst(pre, "");
                if (!cut.isEmpty()) core = cut;
            } catch (java.util.regex.PatternSyntaxException e) {
                EsbSupportServer.log("ADMIN invalid admin.app.strip-prefix-pattern: " + e.getMessage());
            }
        }
        for (String suf : c("admin.app.strip-suffixes", "_Rest,_Soap,_MQ,_App,_Service,_Srv").split(",")) {
            String x = suf.trim();
            if (!x.isEmpty() && core.length() > x.length() && core.toLowerCase().endsWith(x.toLowerCase())) {
                core = core.substring(0, core.length() - x.length());
                break;
            }
        }
        return core.toUpperCase();
    }

    /** Application name for queue names: prefix removed, capitals, suffix kept but joined with a dot (_REST -> .REST). */
    private static String appQName(String app) {
        String n = app;
        String pre = c("admin.app.strip-prefix-pattern", "^[A-Z]{2,4}_");
        if (!pre.isEmpty()) {
            try {
                String cut = n.replaceFirst(pre, "");
                if (!cut.isEmpty()) n = cut;
            } catch (java.util.regex.PatternSyntaxException ignore) {
            }
        }
        for (String suf : c("admin.app.strip-suffixes", "_Rest,_Soap,_MQ,_App,_Service,_Srv").split(",")) {
            String x = suf.trim();
            if (x.length() > 1 && n.length() > x.length() && n.toLowerCase().endsWith(x.toLowerCase())) {
                n = n.substring(0, n.length() - x.length()) + "." + x.substring(1);
                break;
            }
        }
        return n.toUpperCase();
    }

    /** Queues on the queue manager whose name contains the application name (or matches a * pattern). */
    private static Object qmQueues(Map<String, Object> b) throws Exception {
        String qm = qmgr(b);
        String pattern = str(b.get("pattern")).trim().toUpperCase();
        String core;
        if (!pattern.isEmpty()) {
            if (!pattern.matches("[A-Z0-9._/%*]{1,60}")) throw new IllegalArgumentException("Invalid pattern: use letters, digits, . _ / % and *");
            core = pattern.contains("*") ? pattern : "*" + pattern + "*";
        } else {
            core = "*" + appCore(names(b, "APP").get("APP")) + "*";
        }
        Map<String, Object> r = run(host(b), "echo \"DISPLAY QUEUE(*) TYPE\" | runmqsc " + qm, cmdTimeoutSec);
        Pattern want = Pattern.compile("^" + Pattern.quote(core).replace("*", "\\E.*\\Q") + "$", Pattern.CASE_INSENSITIVE);
        Matcher m = Pattern.compile("QUEUE\\(([^)]+)\\)\\s+TYPE\\(([^)]+)\\)").matcher(str(r.get("output")));
        List<Object> items = new ArrayList<>();
        while (m.find()) {
            String q = m.group(1).trim();
            if (q.startsWith("SYSTEM.") || !want.matcher(q).matches()) continue;
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("name", q);
            it.put("type", m.group(2).trim());
            items.add(it);
        }
        r.put("items", items);
        r.put("pattern", core);
        r.remove("output"); // full queue list can be large; the page shows the matches
        r.put("output", items.size() + " queue(s) on " + qm + " matching " + core + "\n" +
                items.stream().map(i -> ((Map<?, ?>) i).get("name") + "   (" + ((Map<?, ?>) i).get("type") + ")").reduce("", (x, y) -> x + y + "\n"));
        return r;
    }

    private static Object disconnect(Map<String, Object> b) {
        Host h = host(b);
        Session s = SESSIONS.remove(h.key);
        if (s != null) s.disconnect();
        EsbSupportServer.log("ADMIN host=" + h.key + " SSH disconnected");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("disconnected", s != null);
        return r;
    }

    private static Object queue(Map<String, Object> b) throws Exception {
        String qm = qmgr(b);
        String q = str(b.get("queue")).trim();
        if (!QNAME.matcher(q).matches()) throw new IllegalArgumentException("Invalid queue name: " + q);
        String cmd = "printf '%s\\n' \"DISPLAY QUEUE('" + q + "') ALL\" \"DISPLAY QSTATUS('" + q + "') TYPE(QUEUE) ALL\" | runmqsc " + qm;
        Map<String, Object> r = run(host(b), cmd, cmdTimeoutSec);
        String out = str(r.get("output"));
        Map<String, Object> props = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\\b([A-Z][A-Z0-9]{1,15})\\(([^)]*)\\)").matcher(out.replaceAll("(?m)^(AMQ\\d+[A-Z]?:.*|\\s*\\d+\\s*:.*)$", "")); // skip AMQ messages and echoed commands
        while (m.find()) props.putIfAbsent(m.group(1), m.group(2).trim());
        r.put("exists", !out.contains("AMQ8147") && props.containsKey("QUEUE"));
        r.put("properties", props);
        return r;
    }

    private static Object createQueues(Map<String, Object> b, boolean execute) throws Exception {
        Host h = host(b);
        String qm = qmgr(b);
        Map<String, String> v = names(b, "APP");
        // Queue names never carry the application prefix, and a _REST style suffix becomes .REST:
        //   XYZ_FetchRate_REST -> {APP_QNAME} / {APP_UPPER} = FETCHRATE.REST, {APP_CORE} = FETCHRATE
        v.put("APP_QNAME", appQName(v.get("APP")));
        v.put("APP_UPPER", appQName(v.get("APP")));
        v.put("APP_CORE", appCore(v.get("APP")));
        v.put("QMGR", qm);
        List<Object> queues = new ArrayList<>();
        List<String> script = new ArrayList<>();
        // names confirmed on the page win over the admin.queue.names template
        List<String> names = new ArrayList<>();
        if (b.get("queues") instanceof List) {
            for (Object o : (List<?>) b.get("queues")) {
                String q = str(o).trim().toUpperCase();
                if (!q.isEmpty() && !names.contains(q)) names.add(q);
            }
            if (names.size() > 10) throw new IllegalArgumentException("Max 10 queues at a time");
        }
        if (names.isEmpty()) {
            for (String tpl : c("admin.queue.names", "").split(",")) if (!tpl.trim().isEmpty()) names.add(tpl.trim());
        }
        for (String tpl : names) {
            String q = fill(tpl, v);
            if (!QNAME.matcher(q).matches()) throw new IllegalArgumentException("Queue name not valid for MQ (max 48 chars, A-Z 0-9 . _ / %): " + q);
            Map<String, String> qv = new HashMap<>(v);
            qv.put("QUEUE", q);
            String define = fill(c("admin.queue.define", ""), qv);
            String auth = fill(c("admin.queue.auth", ""), qv);
            if (define.contains("\"") || define.contains("`") || define.contains("$")) throw new IllegalArgumentException("admin.queue.define must not contain \" ` or $");
            Map<String, Object> qi = new LinkedHashMap<>();
            qi.put("name", q);
            qi.put("define", "echo \"" + define + "\" | runmqsc " + qm);
            qi.put("auth", auth);
            queues.add(qi);
            script.add((String) qi.get("define"));
            if (!auth.isEmpty()) script.add(auth);
        }
        if (queues.isEmpty()) throw new IllegalArgumentException("admin.queue.names is empty in the config file");

        // check which queues already exist
        StringBuilder chk = new StringBuilder("printf '%s\\n'");
        for (Object o : queues) chk.append(" \"DISPLAY QUEUE('").append(((Map<?, ?>) o).get("name")).append("')\"");
        chk.append(" | runmqsc ").append(qm);
        String chkOut = str(run(h, chk.toString(), cmdTimeoutSec).get("output"));
        for (Object o : queues) {
            @SuppressWarnings("unchecked") Map<String, Object> qi = (Map<String, Object>) o;
            qi.put("exists", Pattern.compile("QUEUE\\(" + Pattern.quote(str(qi.get("name"))) + "\\)").matcher(chkOut).find());
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("queues", queues);
        r.put("script", String.join("\n", script));
        if (!execute) return r;

        StringBuilder all = new StringBuilder();
        long t0 = System.currentTimeMillis();
        for (Object o : queues) {
            @SuppressWarnings("unchecked") Map<String, Object> qi = (Map<String, Object>) o;
            if (Boolean.TRUE.equals(qi.get("exists")) && !Boolean.TRUE.equals(b.get("replaceExisting"))) {
                all.append("### ").append(qi.get("name")).append(" already exists - skipped (not changed)\n\n");
                continue;
            }
            String define = str(qi.get("define"));
            if (Boolean.TRUE.equals(qi.get("exists"))) define = define.replace("\" | runmqsc", " REPLACE\" | runmqsc");
            all.append("$ ").append(define).append('\n').append(str(run(h, define, cmdTimeoutSec).get("output"))).append('\n');
            if (!str(qi.get("auth")).isEmpty()) {
                all.append("$ ").append(qi.get("auth")).append('\n').append(str(run(h, str(qi.get("auth")), cmdTimeoutSec).get("output"))).append('\n');
            }
        }
        r.put("output", all.toString());
        r.put("command", "Create queues for " + v.get("APP") + " on " + qm);
        r.put("elapsedMs", System.currentTimeMillis() - t0);
        return r;
    }

    // ------------------------------------------------------------------ deploy
    private static boolean deployEnabled() {
        return !"false".equalsIgnoreCase(c("admin.deploy.enabled", "true").trim());
    }

    private static Object upload(Map<String, String> q, InputStream in) throws Exception {
        if (!deployEnabled()) throw new IllegalArgumentException("Deploy is switched off (admin.deploy.enabled=false)");
        Host h = HOSTS.get(q.get("host"));
        if (h == null) throw new IllegalArgumentException("Unknown host");
        String name = str(q.get("name")).replace(' ', '_');
        if (!BAR.matcher(name).matches()) throw new IllegalArgumentException("File must be a .bar with letters, digits, . _ - only");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        long max = maxBarMb * 1024L * 1024L;
        while ((n = in.read(b)) > 0) {
            buf.write(b, 0, n);
            if (buf.size() > max) throw new IllegalArgumentException("BAR file larger than admin.bar.max-mb (" + maxBarMb + " MB)");
        }
        String dir = c("admin.bar.upload-dir", "/tmp/esb_bar_uploads");
        if (!PATH.matcher(dir).matches()) throw new IllegalArgumentException("Invalid admin.bar.upload-dir");
        long t0 = System.currentTimeMillis();
        run(h, "mkdir -p '" + dir + "'", cmdTimeoutSec);
        Session s = session(h);
        ChannelSftp sftp = (ChannelSftp) s.openChannel("sftp");
        sftp.connect(sshTimeoutSec * 1000);
        try {
            sftp.put(new ByteArrayInputStream(buf.toByteArray()), dir + "/" + name);
        } finally {
            sftp.disconnect();
        }
        EsbSupportServer.log("ADMIN host=" + h.key + " UPLOAD " + dir + "/" + name + " (" + buf.size() + " bytes)");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("file", dir + "/" + name);
        r.put("bytes", buf.size());
        r.put("elapsedMs", System.currentTimeMillis() - t0);
        return r;
    }

    private static Object deploy(Map<String, Object> b) throws Exception {
        if (!deployEnabled()) throw new IllegalArgumentException("Deploy is switched off (admin.deploy.enabled=false)");
        Map<String, String> v = names(b, "NODE", "SERVER");
        String file = str(b.get("file"));
        String dir = c("admin.bar.upload-dir", "/tmp/esb_bar_uploads");
        String fname = file.startsWith(dir + "/") ? file.substring(dir.length() + 1) : "";
        if (!BAR.matcher(fname).matches()) throw new IllegalArgumentException("Upload the BAR file first");
        v.put("BARFILE", "'" + file + "'");
        return run(host(b), fill(c("admin.deploy.command", "mqsideploy {NODE} -e {SERVER} -a {BARFILE} -w 600"), v), deployTimeoutSec);
    }

    // ------------------------------------------------------------------ logs
    private static Object logs(Map<String, Object> b) throws Exception {
        String key = str(b.get("source"));
        String[] src = LOGS.get(key);
        if (src == null) throw new IllegalArgumentException("Unknown log source: " + key);
        Map<String, String> v = new HashMap<>();
        List<String> need = needs(src[1]);
        if (need.contains("QMGR")) {
            String qm = qmgr(b);
            v.put("QMGR", qm);
            v.put("QMGR_DIR", qm.replace('.', '!'));
        }
        if (need.contains("NODE")) v.putAll(names(b, "NODE"));
        if (need.contains("SERVER")) v.putAll(names(b, "SERVER"));
        String path = pathFill(src[1], v);
        int lines = Math.max(10, Math.min(EsbSupportServer.toInt(b.get("lines"), 300), 20000));
        int scan = intCfg("admin.log.scan-lines", 200000);
        String filter = str(b.get("filter")).trim();
        if (filter.length() > 200 || filter.contains("\n")) throw new IllegalArgumentException("Filter too long");
        String cmd = filter.isEmpty()
                ? "tail -n " + lines + " '" + path + "'"
                : "tail -n " + scan + " '" + path + "' | grep -i -F -e " + shq(filter) + " | tail -n " + lines;
        Map<String, Object> r = run(host(b), cmd, cmdTimeoutSec);
        r.put("path", path);
        return r;
    }

    // ------------------------------------------------------------------ free command
    private static Object exec(Map<String, Object> b) throws Exception {
        String cmd = str(b.get("command")).trim();
        if (cmd.isEmpty()) throw new IllegalArgumentException("Enter a command");
        if (cmd.length() > 4000) throw new IllegalArgumentException("Command too long");
        String pat = c("admin.exec.confirm-pattern", "");
        if (!Boolean.TRUE.equals(b.get("confirmed")) && !pat.isEmpty() && Pattern.compile(pat).matcher(cmd).find()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("needConfirm", true);
            r.put("command", cmd);
            return r;
        }
        return run(host(b), cmd, cmdTimeoutSec);
    }

    // ------------------------------------------------------------------ SSH
    /** host key -> connected (used by the page to notice idle disconnects). */
    static Map<String, Object> sshStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : HOSTS.keySet()) {
            Session s = SESSIONS.get(k);
            m.put(k, s != null && s.isConnected());
        }
        return m;
    }

    private static Session session(Host h) throws Exception {
        LAST_USED.put(h.key, System.currentTimeMillis());
        synchronized (h) {
            Session s = SESSIONS.get(h.key);
            if (s != null && s.isConnected()) return s;
            JSch jsch = new JSch();
            String known = c("admin.ssh.known-hosts", "");
            if (!known.isEmpty()) jsch.setKnownHosts(known);
            if (!h.keyFile.isEmpty()) jsch.addIdentity(h.keyFile);
            s = jsch.getSession(h.user, h.address, h.port);
            if (!h.pass.isEmpty()) s.setPassword(h.pass);
            s.setConfig("StrictHostKeyChecking", c("admin.ssh.strict-host-key-checking", "no"));
            s.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password");
            s.setServerAliveInterval(30000);
            s.connect(sshTimeoutSec * 1000);
            SESSIONS.put(h.key, s);
            EsbSupportServer.log("ADMIN host=" + h.key + " SSH connected");
            return s;
        }
    }

    /** Runs one command (after admin.shell.setup) and returns {command, output, exitCode, elapsedMs, truncated}. */
    private static Map<String, Object> run(Host h, String command, int timeoutSec) throws Exception {
        String setup = c("admin.shell.setup", "");
        String full = (setup.isEmpty() ? "" : setup + "; ") + command;
        long t0 = System.currentTimeMillis();
        Map<String, Object> r;
        try {
            r = runOnce(h, full, timeoutSec);
        } catch (Exception first) { // stale connection: reconnect once
            Session old = SESSIONS.remove(h.key);
            if (old != null) old.disconnect();
            r = runOnce(h, full, timeoutSec);
        }
        r.put("command", command);
        r.put("host", h.label);
        r.put("elapsedMs", System.currentTimeMillis() - t0);
        EsbSupportServer.log("ADMIN host=" + h.key + " exit=" + r.get("exitCode") + " " + r.get("elapsedMs") + "ms $ " + command);
        return r;
    }

    private static Map<String, Object> runOnce(Host h, String full, int timeoutSec) throws Exception {
        Session s = session(h);
        ChannelExec ch = (ChannelExec) s.openChannel("exec");
        CappedOutput out = new CappedOutput(MAX_OUTPUT);
        ch.setCommand(full);
        ch.setInputStream(null);
        ch.setOutputStream(out);
        ch.setErrStream(out);
        ch.connect(sshTimeoutSec * 1000);
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        boolean timedOut = false;
        while (!ch.isClosed()) {
            if (System.currentTimeMillis() > deadline) {
                timedOut = true;
                break;
            }
            Thread.sleep(40);
        }
        int exit = ch.getExitStatus();
        ch.disconnect();
        Map<String, Object> r = new LinkedHashMap<>();
        String text = out.text();
        if (timedOut) text += "\n[Stopped waiting after " + timeoutSec + " s - the command may still be running on the server]";
        r.put("output", text);
        r.put("exitCode", exit);
        r.put("truncated", out.truncated);
        return r;
    }

    static class CappedOutput extends OutputStream {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private final int max;
        boolean truncated;

        CappedOutput(int max) {
            this.max = max;
        }

        @Override
        public synchronized void write(int b) {
            if (buf.size() < max) buf.write(b);
            else truncated = true;
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            int room = max - buf.size();
            if (room <= 0) {
                truncated = true;
                return;
            }
            if (len > room) {
                truncated = true;
                len = room;
            }
            buf.write(b, off, len);
        }

        @Override
        public void close() {
            // JSch closes the stream when the channel ends; keep the data
        }

        synchronized String text() {
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ helpers
    private static Host host(Map<String, Object> b) {
        Host h = HOSTS.get(str(b.get("host")));
        if (h == null) throw new IllegalArgumentException("Select a host first (admin.host.* in the config file)");
        return h;
    }

    private static String qmgr(Map<String, Object> b) {
        String qm = str(b.get("qmgr")).trim();
        if (qm.isEmpty()) throw new IllegalArgumentException("Select a queue manager first");
        if (!QNAME.matcher(qm).matches()) throw new IllegalArgumentException("Invalid queue manager name");
        return qm;
    }

    /** Reads NODE/SERVER/APP from the request and checks they are safe to put in a command. */
    private static Map<String, String> names(Map<String, Object> b, String... keys) {
        Map<String, String> v = new HashMap<>();
        for (String k : keys) {
            String val = str(b.get(k.toLowerCase())).trim();
            String label = k.equals("NODE") ? "integration node" : k.equals("SERVER") ? "integration server" : "application";
            if (val.isEmpty()) throw new IllegalArgumentException("Select an " + label + " first");
            if (!NAME.matcher(val).matches()) throw new IllegalArgumentException("Invalid " + label + " name: " + val);
            v.put(k, val);
        }
        return v;
    }

    private static String fill(String tpl, Map<String, String> v) {
        String s = tpl;
        for (Map.Entry<String, String> e : v.entrySet()) s = s.replace("{" + e.getKey() + "}", e.getValue());
        return s;
    }

    private static String pathFill(String tpl, Map<String, String> v) {
        String p = fill(tpl, v);
        if (p.isEmpty() || !PATH.matcher(p).matches() || p.contains("{")) throw new IllegalArgumentException("Path not valid or not set in config: " + p);
        return p;
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static List<String> keysInOrder(List<String> lines, String regex) {
        Pattern p = Pattern.compile("^\\s*" + regex + "\\s*=");
        List<String> keys = new ArrayList<>();
        for (String line : lines) {
            Matcher m = p.matcher(line);
            if (m.find() && !keys.contains(m.group(1))) keys.add(m.group(1));
        }
        return keys;
    }

    private static String c(String key, String def) {
        return EsbSupportServer.get(cfg, key, def);
    }

    private static int intCfg(String key, int def) {
        try {
            return Integer.parseInt(c(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
