import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ESB Support - plain Java backend (JDK 11+ and the Oracle JDBC jar only; no Spring, no Maven).
 *
 * All settings (server, port, databases, tables) are read from config/esb-support.properties.
 * That file is created automatically on the first run with placeholders only.
 * No hosts, users or passwords are stored in this code.
 *
 * Folders (created automatically next to this file):
 *   build/   compiled .class files (created by run.bat)
 *   config/  esb-support.properties
 *   logs/    daily request log
 *
 * Endpoints used by esb-support.html:
 *   GET  /api/esb/databases
 *   POST /api/esb/logs
 *   GET  /api/esb/distinct?db=..&column=..&days=..
 *   POST /api/esb/sql
 */
public class EsbSupportServer {

    // ------------------------------------------------------------------ settings (from config file)
    private static Path baseDir, configFile, logDir, htmlFile;
    private static String auditTable, detailTable;
    private static int maxRows, maxDays, timeoutSec, poolSize, idleMinutes;
    private static boolean matchOnLogPoint;
    private static final Map<String, Db> DBS = new LinkedHashMap<>();

    private static final Pattern TABLE_NAME = Pattern.compile("^[A-Za-z0-9_$#.]+$");
    private static final Pattern ENV_VAR = Pattern.compile("\\$\\{([A-Za-z0-9_.]+)}");
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|EXEC|EXECUTE|BEGIN|DECLARE|CALL|COMMIT|ROLLBACK|LOCK|RENAME|PURGE|FLASHBACK)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> DISTINCT_COLUMNS = new HashSet<>(Arrays.asList("SERVICE_NAME", "REQUESTER_ID", "PROVIDER_ID"));
    private static final Map<String, Object[]> DISTINCT_CACHE = new ConcurrentHashMap<>();
    private static final long DISTINCT_CACHE_MS = 10 * 60 * 1000L;

    private static final String CONFIG_TEMPLATE = String.join(System.lineSeparator(),
            "# ESB Support configuration - created automatically on first run.",
            "# Keep this file private. Do not email it or commit it to source control.",
            "# Any value can use ${ENV_VAR_NAME} to read a Windows environment variable instead.",
            "",
            "# ---------------- Server ----------------",
            "# 127.0.0.1 = only this PC can open the page (recommended). 0.0.0.0 = whole network.",
            "server.host=127.0.0.1",
            "server.port=8081",
            "server.threads=8",
            "",
            "# ---------------- Tables ----------------",
            "esb.audit-table=ESB_AUDIT_LOG",
            "esb.detail-table=ESB_AUDIT_DTL_LOG",
            "# true  = match on RRN + TIMESTAMP + LOG_POINT (recommended, no duplicates)",
            "# false = match on RRN + TIMESTAMP only",
            "esb.match-on-log-point=true",
            "esb.max-rows=2000",
            "esb.max-days=31",
            "esb.query-timeout-seconds=60",
            "esb.pool-size=5",
            "# Close database connections that were not used for this many minutes (0 = never)",
            "esb.idle-timeout-minutes=30",
            "",
            "# ---------------- Databases ----------------",
            "# One block per database shown in the dropdown. The key (sit, uat, ...) can be any word.",
            "# URL format: jdbc:oracle:thin:@//HOST:PORT/SERVICE_NAME   or   jdbc:oracle:thin:@HOST:PORT:SID",
            "db.sit.label=SIT",
            "# use = logs (DB Logs tab + Query Library), config (Query Library only) or both",
            "db.sit.use=logs",
            "db.sit.url=jdbc:oracle:thin:@//DB_HOST:1521/SERVICE_NAME",
            "db.sit.username=CHANGE_ME",
            "db.sit.password=CHANGE_ME",
            "",
            "#db.uat.label=UAT",
            "#db.uat.url=jdbc:oracle:thin:@//DB_HOST:1521/SERVICE_NAME",
            "#db.uat.username=${ESB_UAT_DB_USER}",
            "#db.uat.password=${ESB_UAT_DB_PASSWORD}",
            "");

    // ------------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        baseDir = Paths.get(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Path configDir = baseDir.resolve("config");
        logDir = baseDir.resolve("logs");
        Files.createDirectories(configDir);
        Files.createDirectories(logDir);
        configFile = configDir.resolve("esb-support.properties");

        if (!Files.exists(configFile)) {
            Files.write(configFile, CONFIG_TEMPLATE.getBytes(StandardCharsets.UTF_8));
            System.out.println("Created " + configFile);
            System.out.println("Fill in the database details there, then run again.");
            return;
        }

        Properties cfg = new Properties();
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            cfg.load(r);
        }
        String host = get(cfg, "server.host", "127.0.0.1");
        int port = Integer.parseInt(get(cfg, "server.port", "8081"));
        int threads = Integer.parseInt(get(cfg, "server.threads", "8"));
        auditTable = get(cfg, "esb.audit-table", "ESB_AUDIT_LOG");
        detailTable = get(cfg, "esb.detail-table", "ESB_AUDIT_DTL_LOG");
        matchOnLogPoint = Boolean.parseBoolean(get(cfg, "esb.match-on-log-point", "true"));
        maxRows = Integer.parseInt(get(cfg, "esb.max-rows", "2000"));
        maxDays = Integer.parseInt(get(cfg, "esb.max-days", "31"));
        timeoutSec = Integer.parseInt(get(cfg, "esb.query-timeout-seconds", "60"));
        poolSize = Integer.parseInt(get(cfg, "esb.pool-size", "5"));
        idleMinutes = Integer.parseInt(get(cfg, "esb.idle-timeout-minutes", "30"));
        htmlFile = baseDir.resolve(get(cfg, "server.html-file", "esb-support.html"));
        if (!TABLE_NAME.matcher(auditTable).matches() || !TABLE_NAME.matcher(detailTable).matches()) {
            throw new IllegalStateException("Invalid table name in esb.audit-table / esb.detail-table");
        }

        // databases: db.<key>.url / username / password / label
        TreeSet<String> keys = new TreeSet<>();
        for (String name : cfg.stringPropertyNames()) {
            Matcher m = Pattern.compile("^db\\.([A-Za-z0-9_-]+)\\.url$").matcher(name);
            if (m.matches()) keys.add(m.group(1));
        }
        // keep the order of the file
        List<String> ordered = new ArrayList<>();
        for (String line : Files.readAllLines(configFile, StandardCharsets.UTF_8)) {
            Matcher m = Pattern.compile("^\\s*db\\.([A-Za-z0-9_-]+)\\.url\\s*=").matcher(line);
            if (m.find() && keys.contains(m.group(1)) && !ordered.contains(m.group(1))) ordered.add(m.group(1));
        }
        for (String k : ordered) {
            Db db = new Db();
            db.key = k;
            db.label = get(cfg, "db." + k + ".label", k);
            // where the database is offered: logs = DB Logs tab, config = Query Library only, both = everywhere.
            // Not set: a key or label containing "config" counts as config, anything else as logs.
            String use = get(cfg, "db." + k + ".use", "").toLowerCase();
            if (!use.matches("logs|config|both")) use = (k + " " + db.label).toLowerCase().contains("config") ? "config" : "logs";
            db.use = use;
            db.url = get(cfg, "db." + k + ".url", "");
            db.user = get(cfg, "db." + k + ".username", "");
            db.pass = get(cfg, "db." + k + ".password", "");
            if (db.url.contains("DB_HOST") || "CHANGE_ME".equals(db.user)) {
                System.out.println("WARNING: database '" + k + "' still has placeholder values in " + configFile);
            }
            DBS.put(k, db);
        }
        if (DBS.isEmpty()) System.out.println("WARNING: no db.<key>.url entries in " + configFile);

        try {
            Class.forName("oracle.jdbc.OracleDriver");
        } catch (ClassNotFoundException e) {
            System.out.println("WARNING: Oracle JDBC driver not found. Put ojdbc8.jar or ojdbc11.jar in the lib folder.");
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.setExecutor(Executors.newFixedThreadPool(threads));
        server.createContext("/api/esb/databases", ex -> handle(ex, "GET", () -> databases()));
        server.createContext("/api/esb/logs", ex -> handle(ex, "POST", () -> logs(asMap(Json.parse(body(ex))))));
        server.createContext("/api/esb/distinct", ex -> handle(ex, "GET", () -> distinct(query(ex))));
        server.createContext("/api/esb/sql", ex -> handle(ex, "POST", () -> sql(asMap(Json.parse(body(ex))))));
        server.createContext("/api/esb/cancel", ex -> handle(ex, "POST", () -> cancel(asMap(Json.parse(body(ex))))));
        server.createContext("/api/esb/disconnect", ex -> handle(ex, "POST", () -> disconnectDb(asMap(Json.parse(body(ex))))));
        server.createContext("/api/esb/status", ex -> handle(ex, "GET", EsbSupportServer::status));
        // every minute: close database connections idle for longer than esb.idle-timeout-minutes
        if (idleMinutes > 0) {
            ScheduledExecutorService idle = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "esb-idle"); t.setDaemon(true); return t; });
            idle.scheduleAtFixedRate(() -> {
                long limit = System.currentTimeMillis() - idleMinutes * 60_000L;
                for (Db d : DBS.values()) {
                    if (d.openCount() > 0 && d.lastUsed < limit) {
                        d.closeAll();
                        log("IDLE db=" + d.key + " connections closed after " + idleMinutes + " min without use");
                    }
                }
            }, 1, 1, TimeUnit.MINUTES);
        }
        server.createContext("/", EsbSupportServer::serveHtml);
        EsbAdmin.register(server, cfg, configFile); // ESB Admin tab (Linux / MQ / ACE) - see EsbAdmin.java
        server.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> DBS.values().forEach(Db::closeAll)));
        String url = "http://" + ("0.0.0.0".equals(host) ? "localhost" : host) + ":" + port + "/";
        System.out.println("ESB Support running: " + url);
        System.out.println("Config: " + configFile);
        System.out.println("Logs:   " + logDir);
        System.out.println("Press Ctrl+C to stop.");
        log("Server started on " + host + ":" + port + " with " + DBS.size() + " database(s)");
    }

    /** Reads a property, trims it and replaces ${ENV_VAR} with the environment variable value. */
    static String get(Properties p, String key, String def) {
        String v = p.getProperty(key);
        if (v == null || v.trim().isEmpty()) return def;
        v = v.trim();
        Matcher m = ENV_VAR.matcher(v);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String env = System.getenv(m.group(1));
            if (env == null) env = System.getProperty(m.group(1), "");
            m.appendReplacement(sb, Matcher.quoteReplacement(env));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ------------------------------------------------------------------ API: databases
    private static Object databases() {
        List<Object> out = new ArrayList<>();
        for (Db db : DBS.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", db.key);
            m.put("label", db.label); // never the URL, user or password
            m.put("use", db.use);
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ API: log search (merged / audit only / detail only)
    private static Object logs(Map<String, Object> req) throws Exception {
        Db db = db(req.get("db"));
        int days = clamp(toInt(req.get("days"), 1), 1, maxDays);
        int rows = clamp(toInt(req.get("maxRows"), maxRows), 1, maxRows);
        String match = String.valueOf(req.getOrDefault("match", "ALL")).toUpperCase();
        String source = String.valueOf(req.getOrDefault("source", "MERGED")).toUpperCase();
        String auditCols = "a.TIMESTAMP, a.LOG_POINT, a.URL, a.STATUS, a.ESB_STATUS, a.ERROR_SOURCE, a.ERROR_CODE, a.ERROR_DESC,\n" +
                "       a.HOST_ERROR_CODE, a.HOST_ERROR_DESC, a.REQREF_NUMBER, a.ESBREF_NUMBER, a.TRANREF_NUMBER,\n" +
                "       a.SERVICE_NAME, a.REQUESTER_ID, a.PROVIDER_ID";

        List<Object> params = new ArrayList<>();
        String sql;
        if ("DETAIL".equals(source)) {
            // Detail table only. Service / requester are not in this table, so they are matched
            // through the audit table (RRNs of that service / requester), then the detail rows are shown.
            params.add(days);
            StringBuilder f = new StringBuilder();
            addIn(f, params, "d.REQREF_NUMBER", req.get("reqRefs"));
            addIn(f, params, "d.PROVIDER_ID", req.get("providerIds"));
            if (hasValues(req.get("serviceNames")) || hasValues(req.get("requesterIds"))) {
                StringBuilder sub = new StringBuilder(" AND d.REQREF_NUMBER IN (SELECT a.REQREF_NUMBER FROM " + auditTable +
                        " a WHERE a.TIMESTAMP >= SYSDATE - ?");
                params.add(days);
                addIn(sub, params, "a.SERVICE_NAME", req.get("serviceNames"));
                addIn(sub, params, "a.REQUESTER_ID", req.get("requesterIds"));
                f.append(sub).append(")");
            }
            params.add(rows);
            sql = "SELECT PAYLOAD, TIMESTAMP, LOG_POINT, REQREF_NUMBER, ESBREF_NUMBER, PROVIDER_ID FROM (\n" +
                  "  SELECT d.PAYLOAD, d.TIMESTAMP, d.LOG_POINT, d.REQREF_NUMBER, d.ESBREF_NUMBER, d.PROVIDER_ID,\n" +
                  "         ROW_NUMBER() OVER (PARTITION BY d.REQREF_NUMBER, d.LOG_POINT, d.TIMESTAMP ORDER BY d.ROWID) AS RN\n" +
                  "  FROM " + detailTable + " d\n" +
                  "  WHERE d.TIMESTAMP >= SYSDATE - ?" + f + "\n" +
                  ") WHERE RN = 1\n" +
                  "ORDER BY TIMESTAMP DESC, REQREF_NUMBER\n" +
                  "FETCH FIRST ? ROWS ONLY";
        } else {
            params.add(days);
            StringBuilder filters = new StringBuilder();
            addIn(filters, params, "a.REQREF_NUMBER", req.get("reqRefs"));
            addIn(filters, params, "a.SERVICE_NAME", req.get("serviceNames"));
            addIn(filters, params, "a.REQUESTER_ID", req.get("requesterIds"));
            addIn(filters, params, "a.PROVIDER_ID", req.get("providerIds"));
            params.add(rows);
            if ("AUDIT".equals(source)) {
                // Audit table only: every audit column incl. the audit PAYLOAD, duplicates removed, no join (fastest)
                sql = "SELECT PAYLOAD, " + auditCols.replace("a.", "") + " FROM (\n" +
                      "  SELECT a.PAYLOAD, " + auditCols + ",\n" +
                      "         ROW_NUMBER() OVER (PARTITION BY a.REQREF_NUMBER, a.LOG_POINT, a.TIMESTAMP ORDER BY a.ROWID) AS RN\n" +
                      "  FROM " + auditTable + " a\n" +
                      "  WHERE a.TIMESTAMP >= SYSDATE - ?" + filters + "\n" +
                      ") WHERE RN = 1\n" +
                      "ORDER BY TIMESTAMP DESC, REQREF_NUMBER\n" +
                      "FETCH FIRST ? ROWS ONLY";
            } else {
                source = "MERGED";
                String matchFilter = "MATCHED".equals(match) ? " AND d.HIT = 1"
                        : "UNMATCHED".equals(match) ? " AND d.HIT IS NULL" : "";
                // One round trip:
                //  - audit rows filtered first (uses index on REQREF_NUMBER / TIMESTAMP)
                //  - ROW_NUMBER drops duplicate audit rows (same RRN + LOG_POINT + TIMESTAMP)
                //  - OUTER APPLY ... FETCH FIRST 1 ROW: at most one detail row per audit row -> no duplicates
                //  - MATCHED only when RRN and TIMESTAMP (and LOG_POINT) are equal in both tables
                sql = "WITH aud AS (\n" +
                      "  SELECT " + auditCols + ",\n" +
                      "         ROW_NUMBER() OVER (PARTITION BY a.REQREF_NUMBER, a.LOG_POINT, a.TIMESTAMP ORDER BY a.ROWID) AS RN\n" +
                      "  FROM " + auditTable + " a\n" +
                      "  WHERE a.TIMESTAMP >= SYSDATE - ?" + filters + "\n" +
                      ")\n" +
                      "SELECT d.PAYLOAD, " + auditCols + ",\n" +
                      "       CASE WHEN d.HIT = 1 THEN 'MATCHED' ELSE 'NOT MATCHED' END AS MATCH_STATUS\n" +
                      "FROM aud a\n" +
                      "OUTER APPLY (\n" +
                      "  SELECT 1 AS HIT, x.PAYLOAD FROM " + detailTable + " x\n" +
                      "  WHERE x.REQREF_NUMBER = a.REQREF_NUMBER\n" +
                      "    AND x.TIMESTAMP = a.TIMESTAMP\n" +
                      (matchOnLogPoint ? "    AND x.LOG_POINT = a.LOG_POINT\n" : "") +
                      "  FETCH FIRST 1 ROW ONLY\n" +
                      ") d\n" +
                      "WHERE a.RN = 1" + matchFilter + "\n" +
                      "ORDER BY a.TIMESTAMP DESC, a.REQREF_NUMBER\n" +
                      "FETCH FIRST ? ROWS ONLY";
            }
        }

        long t0 = System.currentTimeMillis();
        Connection con = db.borrow();
        String rid = null;
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSec);
            ps.setFetchSize(200);
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            rid = track(req.get("requestId"), ps);
            try (ResultSet rs = ps.executeQuery()) {
                Map<String, Object> out = toTable(rs, rows);
                out.put("elapsedMs", System.currentTimeMillis() - t0);
                out.put("source", source);
                log("LOGS " + source + " db=" + db.key + " days=" + days + " match=" + match
                        + " -> " + out.get("rowCount") + " rows, " + out.get("elapsedMs") + " ms");
                return out;
            }
        } finally {
            untrack(rid);
            db.giveBack(con);
        }
    }

    private static boolean hasValues(Object o) {
        if (!(o instanceof List)) return false;
        for (Object x : (List<?>) o) if (x != null && !String.valueOf(x).trim().isEmpty()) return true;
        return false;
    }

    // ------------------------------------------------------------------ Disconnect DB / connection status
    private static Object disconnectDb(Map<String, Object> req) {
        String key = req.get("db") == null ? "" : String.valueOf(req.get("db"));
        int closed = 0;
        for (Db d : DBS.values()) {
            if (key.isEmpty() || d.key.equals(key)) {
                closed += d.openCount();
                d.closeAll();
            }
        }
        log("DISCONNECT db=" + (key.isEmpty() ? "all" : key) + " (" + closed + " connection(s) closed)");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("closed", closed);
        return out;
    }

    private static Object status() {
        Map<String, Object> db = new LinkedHashMap<>();
        for (Db d : DBS.values()) db.put(d.key, d.openCount());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("idleMinutes", idleMinutes);
        out.put("db", db);
        out.put("ssh", EsbAdmin.sshStatus());
        out.put("sshIdleMinutes", EsbAdmin.sshIdleMinutes);
        return out;
    }

    // ------------------------------------------------------------------ Stop button: cancel a running query in Oracle
    private static final Map<String, Statement> RUNNING = new ConcurrentHashMap<>();
    private static final Set<String> CANCEL_EARLY = ConcurrentHashMap.newKeySet();

    /** Remembers the running statement under the page's request id so Stop can cancel it. */
    private static String track(Object id, Statement st) throws SQLException {
        String rid = id == null ? "" : String.valueOf(id);
        if (!rid.matches("[A-Za-z0-9_-]{1,64}")) return null;
        if (CANCEL_EARLY.remove(rid)) throw new SQLException("ORA-01013: user requested cancel of current operation");
        RUNNING.put(rid, st);
        return rid;
    }

    private static void untrack(String rid) {
        if (rid != null) RUNNING.remove(rid);
    }

    private static Object cancel(Map<String, Object> req) throws SQLException {
        String rid = String.valueOf(req.get("id"));
        Map<String, Object> out = new LinkedHashMap<>();
        Statement st = RUNNING.get(rid);
        if (st != null) {
            st.cancel(); // Oracle stops the statement; the request ends with ORA-01013
            log("CANCEL query " + rid);
            out.put("cancelled", true);
        } else {
            if (rid.matches("[A-Za-z0-9_-]{1,64}")) {
                if (CANCEL_EARLY.size() > 1000) CANCEL_EARLY.clear();
                CANCEL_EARLY.add(rid); // Stop pressed before the query reached the database
            }
            out.put("cancelled", false);
        }
        return out;
    }

    // ------------------------------------------------------------------ API: dropdown values
    private static Object distinct(Map<String, String> q) throws Exception {
        Db db = db(q.get("db"));
        String col = String.valueOf(q.get("column")).toUpperCase();
        if (!DISTINCT_COLUMNS.contains(col)) throw new IllegalArgumentException("Column not allowed");
        int days = clamp(toInt(q.get("days"), 7), 1, maxDays);
        String cacheKey = db.key + "|" + col + "|" + days;
        Object[] cached = DISTINCT_CACHE.get(cacheKey);
        if (cached != null && System.currentTimeMillis() - (Long) cached[0] < DISTINCT_CACHE_MS) return cached[1];

        String sql = "SELECT " + col + " FROM " + auditTable + " WHERE TIMESTAMP >= SYSDATE - ? AND " + col +
                " IS NOT NULL GROUP BY " + col + " ORDER BY " + col + " FETCH FIRST 1000 ROWS ONLY";
        List<Object> values = new ArrayList<>();
        Connection con = db.borrow();
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSec);
            ps.setInt(1, days);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) values.add(rs.getString(1));
            }
        } finally {
            db.giveBack(con);
        }
        DISTINCT_CACHE.put(cacheKey, new Object[]{System.currentTimeMillis(), values});
        return values;
    }

    // ------------------------------------------------------------------ API: direct SQL (read only)
    private static Object sql(Map<String, Object> req) throws Exception {
        Db db = db(req.get("db"));
        String sql = req.get("sql") == null ? "" : String.valueOf(req.get("sql")).trim();
        while (sql.endsWith(";") || sql.endsWith("/")) sql = sql.substring(0, sql.length() - 1).trim();
        String head = sql.replaceAll("(?s)^(\\s*(--[^\\n]*\\n|/\\*.*?\\*/))*\\s*", "").toUpperCase();
        if (!(head.startsWith("SELECT") || head.startsWith("WITH")))
            throw new IllegalArgumentException("Only SELECT / WITH queries are allowed.");
        if (sql.contains(";")) throw new IllegalArgumentException("Run one statement at a time.");
        if (FORBIDDEN.matcher(sql).find())
            throw new IllegalArgumentException("Statement contains a blocked keyword (DML/DDL/PLSQL).");
        int rows = clamp(toInt(req.get("maxRows"), maxRows), 1, maxRows);

        long t0 = System.currentTimeMillis();
        Connection con = db.borrow();
        try {
            con.setAutoCommit(false);
            try (Statement ro = con.createStatement()) {
                ro.execute("SET TRANSACTION READ ONLY"); // database itself refuses any change
            }
            try (Statement st = con.createStatement()) {
                st.setQueryTimeout(timeoutSec);
                st.setMaxRows(rows + 1);
                st.setFetchSize(200);
                String rid = track(req.get("requestId"), st);
                try (ResultSet rs = st.executeQuery(sql)) {
                    Map<String, Object> out = toTable(rs, rows);
                    out.put("elapsedMs", System.currentTimeMillis() - t0);
                    log("SQL db=" + db.key + " -> " + out.get("rowCount") + " rows, " + out.get("elapsedMs") + " ms: "
                            + sql.replaceAll("\\s+", " ").substring(0, Math.min(sql.length(), 300)));
                    return out;
                } finally {
                    untrack(rid);
                }
            }
        } finally {
            db.giveBack(con); // rolls back and restores auto-commit
        }
    }

    // ------------------------------------------------------------------ helpers
    private static Db db(Object key) {
        Db db = DBS.get(key == null ? "" : String.valueOf(key));
        if (db == null) throw new IllegalArgumentException("Unknown database: " + key);
        return db;
    }

    /**
     * Adds "AND col IN (...)" for exact values and "col LIKE ?" for values with % or * (wildcard),
     * e.g. %1234 = ends with 1234. Exact and wildcard values can be mixed: (col IN (...) OR col LIKE ? ...).
     */
    private static void addIn(StringBuilder sb, List<Object> params, String col, Object values) {
        if (!(values instanceof List)) return;
        LinkedHashSet<String> exact = new LinkedHashSet<>(), like = new LinkedHashSet<>();
        for (Object o : (List<?>) values) {
            String v = o == null ? "" : String.valueOf(o).trim();
            if (v.isEmpty()) continue;
            if (v.contains("%") || v.contains("*")) {
                String pattern = v.replace("\\", "\\\\").replace("_", "\\_").replace('*', '%');
                if (pattern.replace("%", "").isEmpty()) throw new IllegalArgumentException("A wildcard needs some characters, e.g. %1234");
                like.add(pattern);
            } else {
                exact.add(v);
            }
        }
        if (exact.isEmpty() && like.isEmpty()) return;
        if (exact.size() > 1000) throw new IllegalArgumentException("Max 1000 values for " + col);
        if (like.size() > 20) throw new IllegalArgumentException("Max 20 wildcard values for " + col);
        List<String> parts = new ArrayList<>();
        if (!exact.isEmpty()) {
            StringBuilder in = new StringBuilder(col).append(" IN (");
            int i = 0;
            for (String v : exact) {
                in.append(i++ == 0 ? "?" : ",?");
                params.add(v);
            }
            parts.add(in.append(")").toString());
        }
        for (String p : like) {
            parts.add(col + " LIKE ? ESCAPE '\\'");
            params.add(p);
        }
        sb.append(" AND ").append(parts.size() == 1 ? parts.get(0) : "(" + String.join(" OR ", parts) + ")");
    }

    /** {columns:[...], rows:[[...]], rowCount, truncated}. CLOB payloads are read as text. */
    private static Map<String, Object> toTable(ResultSet rs, int limit) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        List<Object> cols = new ArrayList<>();
        int[] types = new int[n + 1];
        for (int i = 1; i <= n; i++) {
            cols.add(md.getColumnLabel(i));
            types[i] = md.getColumnType(i);
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        List<Object> rows = new ArrayList<>();
        boolean truncated = false;
        while (rs.next()) {
            if (rows.size() >= limit) {
                truncated = true;
                break;
            }
            List<Object> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) {
                int t = types[i];
                if (t == Types.BLOB || t == Types.BINARY || t == Types.VARBINARY || t == Types.LONGVARBINARY) {
                    row.add("[binary]");
                } else if (t == Types.DATE || t == Types.TIMESTAMP || t == Types.TIMESTAMP_WITH_TIMEZONE || t == -101 || t == -102) {
                    Timestamp ts = rs.getTimestamp(i);
                    row.add(ts == null ? null : fmt.format(ts));
                } else {
                    row.add(rs.getString(i));
                }
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", cols);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        out.put("truncated", truncated);
        return out;
    }

    static int toInt(Object o, int def) {
        try {
            return o == null ? def : (int) Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (!(o instanceof Map)) throw new IllegalArgumentException("JSON object expected");
        return (Map<String, Object>) o;
    }

    static synchronized void log(String msg) {
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new java.util.Date());
        Path file = logDir.resolve("esb-support-" + now.substring(0, 10) + ".log");
        try {
            Files.write(file, (now + "  " + msg + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignore) {
        }
    }

    // ------------------------------------------------------------------ HTTP plumbing
    interface Action {
        Object run() throws Exception;
    }

    static void handle(HttpExchange ex, String method, Action action) throws IOException {
        int status = 200;
        Object result;
        try {
            if (!method.equalsIgnoreCase(ex.getRequestMethod())) {
                status = 405;
                result = Collections.singletonMap("error", "Use " + method);
            } else {
                result = action.run();
            }
        } catch (Exception e) {
            status = 400;
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String msg = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage().trim();
            result = Collections.singletonMap("error", msg);
            log("ERROR " + ex.getRequestURI().getPath() + ": " + msg);
        }
        send(ex, status, "application/json; charset=UTF-8", Json.write(result).getBytes(StandardCharsets.UTF_8));
    }

    private static void serveHtml(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!path.equals("/") && !path.equals("/" + htmlFile.getFileName())) {
            send(ex, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!Files.exists(htmlFile)) {
            send(ex, 500, "text/plain", ("Missing " + htmlFile.getFileName()).getBytes(StandardCharsets.UTF_8));
            return;
        }
        send(ex, 200, "text/html; charset=UTF-8", Files.readAllBytes(htmlFile));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] data) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    static String body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
                if (buf.size() > 5_000_000) throw new IOException("Request too large");
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String part : q.split("&")) {
            int i = part.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    // ------------------------------------------------------------------ tiny connection pool
    static class Db {
        String key, label, url, user, pass, use = "logs";
        private final BlockingQueue<Connection> idle = new LinkedBlockingQueue<>();

        volatile long lastUsed = System.currentTimeMillis();

        int openCount() {
            return idle.size();
        }

        Connection borrow() throws SQLException {
            lastUsed = System.currentTimeMillis();
            Connection c;
            while ((c = idle.poll()) != null) {
                try {
                    if (c.isValid(2)) return c;
                } catch (SQLException ignore) {
                }
                closeQuietly(c);
            }
            Properties p = new Properties();
            p.setProperty("user", user);
            p.setProperty("password", pass);
            p.setProperty("defaultRowPrefetch", "200");
            DriverManager.setLoginTimeout(15);
            return DriverManager.getConnection(url, p);
        }

        void giveBack(Connection c) {
            lastUsed = System.currentTimeMillis();
            try {
                if (!c.getAutoCommit()) {
                    c.rollback();
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                closeQuietly(c);
                return;
            }
            if (idle.size() < poolSize) idle.offer(c);
            else closeQuietly(c);
        }

        void closeAll() {
            Connection c;
            while ((c = idle.poll()) != null) closeQuietly(c);
        }

        private static void closeQuietly(Connection c) {
            try {
                c.close();
            } catch (Exception ignore) {
            }
        }
    }

    // ------------------------------------------------------------------ minimal JSON (no library needed)
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String text) {
            Json p = new Json(text == null ? "" : text.trim());
            if (p.s.isEmpty()) return new LinkedHashMap<String, Object>();
            Object v = p.value();
            p.ws();
            if (p.i != p.s.length()) throw new IllegalArgumentException("Invalid JSON");
            return v;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("Invalid JSON");
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<>();
                i++;
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    ws();
                    String k = str();
                    ws();
                    expect(':');
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect('}');
                    return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<>();
                i++;
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect(']');
                    return l;
                }
            }
            if (c == '"') return str();
            if (s.startsWith("true", i)) {
                i += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", i)) {
                i += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (st == i) throw new IllegalArgumentException("Invalid JSON");
            return Double.parseDouble(s.substring(st, i));
        }

        private void expect(char c) {
            if (i >= s.length() || s.charAt(i) != c) throw new IllegalArgumentException("Invalid JSON");
            i++;
        }

        private String str() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                        default: b.append(e);
                    }
                } else b.append(c);
            }
            throw new IllegalArgumentException("Invalid JSON");
        }

        static String write(Object o) {
            StringBuilder b = new StringBuilder();
            write(o, b);
            return b.toString();
        }

        private static void write(Object o, StringBuilder b) {
            if (o == null) b.append("null");
            else if (o instanceof Number || o instanceof Boolean) b.append(o);
            else if (o instanceof Map) {
                b.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                    if (!first) b.append(',');
                    first = false;
                    quote(String.valueOf(e.getKey()), b);
                    b.append(':');
                    write(e.getValue(), b);
                }
                b.append('}');
            } else if (o instanceof Collection) {
                b.append('[');
                boolean first = true;
                for (Object v : (Collection<?>) o) {
                    if (!first) b.append(',');
                    first = false;
                    write(v, b);
                }
                b.append(']');
            } else quote(String.valueOf(o), b);
        }

        private static void quote(String s, StringBuilder b) {
            b.append('"');
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                switch (c) {
                    case '"': b.append("\\\""); break;
                    case '\\': b.append("\\\\"); break;
                    case '\n': b.append("\\n"); break;
                    case '\r': b.append("\\r"); break;
                    case '\t': b.append("\\t"); break;
                    default:
                        if (c < 0x20 || c == '<' || c == '>' || c == '&') b.append(String.format("\\u%04x", (int) c));
                        else b.append(c);
                }
            }
            b.append('"');
        }
    }
}
