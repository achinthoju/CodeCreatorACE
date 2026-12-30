import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.net.Socket;
import java.security.KeyStore;
import java.security.SecureRandom;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/** Generic runner: every project-specific name comes from config.properties. */
public class CollectionRunner {

    // Lenient about raw line breaks inside text values (Postman accepts them), the program writes them back escaped
    static final ObjectMapper MAPPER = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .enable(com.fasterxml.jackson.core.json.JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).build();
    static final Map<String, String> vars = new HashMap<>();
    static final Properties cfg = new Properties();
    static Set<String> skipFields = new HashSet<>();   // sections left untouched in BUSINESS_ERROR
    static String authToken;   // set once by fetchToken(), added to every request
    static JsonNode collectionRoot;

    // Usage: CollectionRunner SCENARIO [folderOrRequestName ...]
    public static void main(String[] args) throws Exception {
        try (InputStream in = new FileInputStream("config.properties")) {
            cfg.load(in);
        }
        System.out.println("Config: ref.no.variable=" + conf("ref.no.variable", "requestRefNo")
                + ", ssl.verify=" + conf("ssl.verify", "true")
                + ", client cert=" + (conf("client.cert.file", "").isEmpty() ? "none" : "set"));
        skipFields = new HashSet<>(Arrays.asList(list("business.error.skip")));

        if (args.length > 0 && args[0].equalsIgnoreCase("gui")) {
            startGui();
            return;
        }

        String scenario = args.length > 0 ? args[0] : "SUCCESS";
        Set<String> selected = new HashSet<>();
        for (int i = 1; i < args.length; i++) selected.add(args[i]);

        JsonNode collection = MAPPER.readTree(
                Files.readString(Path.of(conf("collection.file", "collection.json"))));
        JsonNode environment = MAPPER.readTree(
                Files.readString(Path.of(conf("environment.file", "environment.json"))));
        loadVars(collection.path("variable"));
        collectionRoot = collection;
        loadVars(environment.path("values"));

        List<JsonNode> requests = new ArrayList<>();
        walk(collection.get("item"), false, selected, requests);
        String tokenReq = conf("token.request.name", "");
        requests.removeIf(r -> !tokenReq.isEmpty()
                && r.path("name").asText().trim().equalsIgnoreCase(tokenReq) && !selected.contains(tokenReq));

        // A new results file for every run: prefix_SCENARIO_yyyyMMdd_HHmmss.json
        String runStamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        File out = new File(outDir("results"), conf("results.prefix", "results") + "_" + scenario + "_" + runStamp + ".json");
        ArrayNode results = MAPPER.createArrayNode();

        HttpClient.Builder cb = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30));
        // Client certificate and/or skipping server certificate checks, from config.properties
        SSLContext ssl = buildSslContext();
        if (ssl != null) cb.sslContext(ssl);
        HttpClient client = cb.build();

        fetchToken(client, collection);   // first call the token service, if configured

        for (JsonNode item : requests) {
            results.add(runOne(client, item, scenario));
        }
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(out, results);
        System.out.println("Ran " + requests.size() + " requests. Results in " + out.getName());
    }

    static ObjectNode runOne(HttpClient client, JsonNode item, String scenario) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("scenario", scenario);
        entry.put("serviceName", item.path("name").asText());
        try {
            JsonNode req = item.path("request");
            vars.put(conf("ref.no.variable", "requestRefNo"), newRefNo());
            vars.put(conf("timestamp.variable", "formattedTimestamp"), newTimestamp());
            generateRandomVars();

            JsonNode u = req.path("url");
            String url = resolve(u.isTextual() ? u.asText() : u.path("raw").asText());
            System.out.println("Calling " + req.path("method").asText("POST") + " " + url);
            entry.put("requestMethod", req.path("method").asText("POST"));
            entry.put("requestUrl", url);   // the complete URL that was called (host and port included)

            JsonNode body = MAPPER.readTree(resolve(req.path("body").path("raw").asText("{}")));

            // Read before any business-error changes, so the results keep the real service name
            String serviceName = valueAt(body, conf("service.name.path", ""));
            if (!serviceName.isEmpty()) entry.put("serviceName", serviceName);
            entry.put("requestRefNo", valueAt(body, conf("ref.no.path", "")));
            entry.put("requesterId", valueAt(body, conf("requester.id.path", "")));
            entry.put("providerId", valueAt(body, conf("provider.id.path", "")));
            entry.put("requestType", valueAt(body, conf("request.type.path", "")));

            // Fields that must change on every request for this service (dynamic.<service> in config.properties).
            // The RRN and the request timestamp are common to all services and are never touched here.
            java.util.Set<String> common = new HashSet<>();
            try {
                DynamicFields.protectedNames(MAPPER.readTree(req.path("body").path("raw").asText("{}")),
                        conf("ref.no.variable", "requestRefNo"), conf("timestamp.variable", "formattedTimestamp"),
                        conf("ref.no.path", ""), common);
            } catch (Exception ignored) {
                // a body with placeholders outside quotes: only the RRN field name is protected
                DynamicFields.protectedNames(null, "", "", conf("ref.no.path", ""), common);
            }
            ArrayNode dyn = DynamicFields.apply(body, Arrays.asList(entry.path("serviceName").asText(), item.path("name").asText()), common);
            for (JsonNode d : dyn) System.out.println("Changed " + d.path("path").asText() + " = " + d.path("value").asText());

            if (isBusinessScenario(scenario)) body = tweak(body);
            if (scenario.equals("HEADER_VALIDATION")) {
                if (!removeField(body, conf("header.test.container", "ClientContext"), headerTestField())) {
                    System.out.println("WARNING: " + headerTestField() + " not found under "
                            + conf("header.test.container", "ClientContext") + ", nothing was removed");
                }
            }
            if (scenario.equals("BODY_VALIDATION")) {
                if (skipFields.isEmpty()) System.out.println("WARNING: business.error.skip is empty, so the body cannot be removed");
                body = headerOnly(body);
            }

            HttpResponse<String> resp = send(client, req, url, MAPPER.writeValueAsString(body));
            String statusCode = statusOf(resp);
            String errorCode = errorOf(resp);
            if (statusCode.startsWith("NO_STATUS")) {
                String raw = resp.body() == null ? "" : resp.body();
                System.out.println("No status found. Response was: "
                        + (raw.length() > 500 ? raw.substring(0, 500) + "..." : raw));
            }

            // Like the Postman force-refresh flag: if the server reports a token error,
            // get a fresh token and send the request once more
            String tokenError = conf("token.error.code", "");
            if (!tokenError.isEmpty() && (statusCode.equals(tokenError) || errorCode.equals(tokenError))) {
                System.out.println("Token error, getting a new token and retrying: "
                        + entry.path("serviceName").asText());
                fetchToken(client, collectionRoot);
                resp = send(client, req, url, MAPPER.writeValueAsString(body));
                statusCode = statusOf(resp);
                errorCode = errorOf(resp);
            }

            // Status comes from the StatusCode in the API response. When it is not the success value,
            // the error code comes from the ErrorInfo; if that is missing, the StatusCode itself is used.
            boolean ok = statusCode.equals(conf("success.value", ""));
            entry.put("status", ok ? "SUCCESS" : "FAILURE");
            entry.put("statusCode", statusCode);
            if (ok) entry.putNull("errorCode");
            else entry.put("errorCode", errorCode.isEmpty() ? statusCode : errorCode);
        } catch (DynamicFields.RuleError e) {
            System.out.println("ERROR in " + entry.path("serviceName").asText() + ": " + e.getMessage());
            entry.put("status", "FAILURE");
            entry.put("errorCode", "DYNAMIC_FIELD: " + e.getMessage());
        } catch (Exception e) {
            System.out.println("ERROR in " + entry.path("serviceName").asText() + ": " + e);
            if (e.getCause() != null) System.out.println("   cause: " + e.getCause());
            entry.put("status", "FAILURE");
            entry.put("errorCode", "NO_RESPONSE: " + e.getClass().getSimpleName());
        }
        return entry;
    }

    // Sends one request. Adds the token (if any) as the configured header, e.g. Authorization: Bearer <token>
    static HttpResponse<String> send(HttpClient client, JsonNode req, String url, String bodyText) throws Exception {
        String tokenHeader = conf("token.header.name", "Authorization");
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60));
        boolean hasContentType = false;
        for (JsonNode h : req.path("header")) {
            if (h.path("disabled").asBoolean(false)) continue;
            String k = h.path("key").asText();
            if (k.equalsIgnoreCase("Content-Length") || k.equalsIgnoreCase("Host")) continue;
            if (authToken != null && k.equalsIgnoreCase(tokenHeader)) continue;   // replaced by the fresh token
            if (k.equalsIgnoreCase("Content-Type")) hasContentType = true;
            b.header(k, resolve(h.path("value").asText()));
        }
        if (!hasContentType) b.header("Content-Type", "application/json");
        if (authToken != null) {
            String prefix = conf("token.header.prefix", "Bearer");
            b.header(tokenHeader, prefix.isEmpty() ? authToken : prefix + " " + authToken);
        }
        b.method(req.path("method").asText("POST"), HttpRequest.BodyPublishers.ofString(bodyText));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // Java version of the Postman pre-request script: calls the token service and keeps the token
    // for all requests.
    // Mode 1: URL and body come from environment variables (token.url.variable, token.body.variable).
    // Mode 2: the token service is a request inside the collection (token.request.name).
    static void fetchToken(HttpClient client, JsonNode collection) throws Exception {
        String name = conf("token.request.name", "");
        String urlVar = conf("token.url.variable", "");
        if (name.isEmpty() && urlVar.isEmpty()) return;

        vars.put(conf("ref.no.variable", "requestRefNo"), newRefNo());
        vars.put(conf("timestamp.variable", "formattedTimestamp"), newTimestamp());

        JsonNode req;
        String url;
        String body;
        if (!urlVar.isEmpty()) {
            url = resolve("{{" + urlVar + "}}");
            String bodyVar = conf("token.body.variable", "");
            String raw = bodyVar.isEmpty() ? "" : resolve("{{" + bodyVar + "}}");
            body = raw.isEmpty() ? "" : MAPPER.writeValueAsString(MAPPER.readTree(raw));
            req = MAPPER.createObjectNode().put("method", "POST");
        } else {
            List<String> names = new ArrayList<>();
            collectNames(collection.get("item"), names);
            String exact = null;
            for (String n : names) {
                if (n.trim().equalsIgnoreCase(name)) { exact = n; break; }
            }
            if (exact == null) {
                StringBuilder hint = new StringBuilder();
                for (String n : names) {
                    if (n.toLowerCase().contains("token")) hint.append("\n   - ").append(n);
                }
                throw new IllegalStateException("Token request not found in collection: " + name
                        + (hint.length() > 0
                            ? ". Requests with 'token' in the name:" + hint
                            : ". No request has 'token' in its name. Re-export the collection from Postman."));
            }
            List<JsonNode> found = new ArrayList<>();
            walk(collection.get("item"), false, new HashSet<>(Collections.singleton(exact)), found);
            req = found.get(0).path("request");

            JsonNode u = req.path("url");
            url = resolve(u.isTextual() ? u.asText() : u.path("raw").asText());

            JsonNode bd = req.path("body");
            if (bd.path("mode").asText().equals("urlencoded")) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode p : bd.path("urlencoded")) {
                    if (p.path("disabled").asBoolean(false)) continue;
                    if (sb.length() > 0) sb.append('&');
                    sb.append(URLEncoder.encode(resolve(p.path("key").asText()), StandardCharsets.UTF_8))
                      .append('=')
                      .append(URLEncoder.encode(resolve(p.path("value").asText()), StandardCharsets.UTF_8));
                }
                body = sb.toString();
            } else {
                body = resolve(bd.path("raw").asText(""));
            }
        }

        authToken = null;   // never send the old token to the token service
        System.out.println("Getting token: " + req.path("method").asText("POST") + " " + url);
        HttpResponse<String> resp = send(client, req, url, body);

        String token = "";
        try {
            token = valueAt(MAPPER.readTree(resp.body()), conf("token.path", ""));
        } catch (Exception ex) {
            // response was not JSON
        }
        if (token.isEmpty()) {
            throw new IllegalStateException("Token not found in the response (HTTP " + resp.statusCode()
                    + "). Check the token settings and token.path in config.properties");
        }
        authToken = token;
        if (!conf("token.variable", "").isEmpty()) vars.put(conf("token.variable", ""), token);
        System.out.println("Token received.");
    }

    // Lists every request name in the collection (used for the token request hint)
    static void collectNames(JsonNode items, List<String> out) {
        for (JsonNode item : items) {
            if (item.has("item")) collectNames(item.get("item"), out);
            else out.add(item.path("name").asText());
        }
    }

    // Reads the error code from the response body (error.code.path); empty if there is none
    static String errorOf(HttpResponse<String> resp) {
        String path = conf("error.code.path", "");
        if (path.isEmpty()) return "";
        try {
            return valueAt(MAPPER.readTree(resp.body()), path);
        } catch (Exception ex) {
            return "";
        }
    }

    // Reads the application status from the response body path (status.path) or from an HTTP header
    static String statusOf(HttpResponse<String> resp) {
        String statusPath = conf("status.path", "");
        if (!statusPath.isEmpty()) {
            String s = "";
            try {
                s = valueAt(MAPPER.readTree(resp.body()), statusPath);
            } catch (Exception ex) {
                // response was not JSON
            }
            return s.isEmpty() ? "NO_STATUS_IN_RESPONSE (HTTP " + resp.statusCode() + ")" : s;
        }
        return resp.headers().firstValue(conf("status.header", "")).orElse("NO_STATUS_HEADER");
    }

    // Collects requests: everything if nothing selected, else matching folder or request names
    static void walk(JsonNode items, boolean inSelected, Set<String> selected, List<JsonNode> out) {
        for (JsonNode item : items) {
            String name = item.path("name").asText();
            if (item.has("item")) {
                walk(item.get("item"), inSelected || selected.contains(name), selected, out);
            } else if (selected.isEmpty() || inSelected || selected.contains(name)) {
                out.add(item);
            }
        }
    }

    // Follows a path like */A/B/C through the JSON; * = first key at that level
    static String valueAt(JsonNode node, String path) {
        if (path.isEmpty()) return "";
        if (path.startsWith("**/")) return findField(node, path.substring(3));
        for (String seg : path.split("/")) {
            if (node == null || node.isMissingNode()) return "";
            if (seg.equals("*")) {
                Iterator<JsonNode> it = node.elements();
                node = it.hasNext() ? it.next() : null;
            } else {
                node = node.path(seg);
            }
        }
        return node == null ? "" : node.asText();
    }

    // Finds the first field with this name anywhere in the JSON (depth first)
    static String findField(JsonNode node, String name) {
        if (node == null) return "";
        if (node.isObject()) {
            JsonNode direct = node.get(name);
            if (direct != null && direct.isValueNode() && !direct.isNull()) return direct.asText();
            for (Iterator<JsonNode> it = node.elements(); it.hasNext(); ) {
                String r = findField(it.next(), name);
                if (!r.isEmpty()) return r;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String r = findField(child, name);
                if (!r.isEmpty()) return r;
            }
        }
        return "";
    }

    // BUSINESS_ERROR: changes the data in the body, except the skipped sections (business.error.skip,
    // for example the request header). Digits stay digits and letters stay letters, so the message
    // keeps its shape.
    static JsonNode tweak(JsonNode node) {
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            obj.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (!skipFields.contains(name)) obj.set(name, tweak(obj.get(name)));
            }
            return obj;
        }
        if (node.isArray()) {
            ArrayNode arr = (ArrayNode) node;
            for (int i = 0; i < arr.size(); i++) arr.set(i, tweak(arr.get(i)));
            return arr;
        }
        if (node.isTextual()) {
            String s = node.asText();
            // Dates would fail format validation instead of reaching the business rules, so leave them
            if (s.matches("\\d{4}[-/]\\d{2}[-/]\\d{2}.*") || s.matches("\\d{2}[-/]\\d{2}[-/]\\d{4}.*")) return node;
            return MAPPER.getNodeFactory().textNode(shift(s, false));
        }
        if (node.isIntegralNumber()) {
            return MAPPER.getNodeFactory().numberNode(
                    new BigInteger(shift(node.bigIntegerValue().toString(), true)));
        }
        if (node.isFloatingPointNumber()) {
            return MAPPER.getNodeFactory().numberNode(
                    new BigDecimal(shift(node.decimalValue().toPlainString(), true)));
        }
        return node;   // true/false and null stay as they are
    }

    // Moves every digit and letter one step forward (5 -> 6, 9 -> 0, a -> b, Z -> A).
    // Other characters (dash, dot, space, @) stay, so the format is kept.
    static String shift(String s, boolean noLeadingZero) {
        StringBuilder sb = new StringBuilder();
        boolean seenDigit = false;
        for (char c : s.toCharArray()) {
            char r = c;
            if (c >= '0' && c <= '9') {
                r = (char) ('0' + (c - '0' + 1) % 10);
                if (noLeadingZero && !seenDigit && r == '0') r = '1';
                seenDigit = true;
            } else if (c >= 'a' && c <= 'z') {
                r = (char) ('a' + (c - 'a' + 1) % 26);
            } else if (c >= 'A' && c <= 'Z') {
                r = (char) ('A' + (c - 'A' + 1) % 26);
            }
            sb.append(r);
        }
        return sb.toString();
    }

    // Fresh random values for the variables listed in random.vars, for use as {{Name}} in a body.
    // Each one is set in config as random.<Name>=<length>,<type>
    // where type is digits, number (no leading zero), letters or alnum.
    static void generateRandomVars() {
        for (String name : list("random.vars")) {
            String[] spec = conf("random." + name, "10,digits").split(",");
            int length = Integer.parseInt(spec[0].trim());
            String type = spec.length > 1 ? spec[1].trim().toLowerCase() : "digits";
            vars.put(name, randomValue(length, type));
        }
    }

    static String randomValue(int length, String type) {
        String chars;
        switch (type) {
            case "letters": chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"; break;
            case "alnum": chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"; break;
            default: chars = "0123456789";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            String pool = (type.equals("number") && i == 0) ? "123456789" : chars;
            sb.append(pool.charAt(ThreadLocalRandom.current().nextInt(pool.length())));
        }
        return sb.toString();
    }

    // Postman built-in variables that may appear in bodies
    static String dynamicVar(String key) {
        switch (key) {
            case "$timestamp": return String.valueOf(System.currentTimeMillis() / 1000);
            case "$isoTimestamp": return java.time.Instant.now().toString();
            case "$guid":
            case "$randomUUID": return UUID.randomUUID().toString();
            case "$randomInt": return String.valueOf(ThreadLocalRandom.current().nextInt(1001));
            default: return null;
        }
    }

    // ===== Browser page (started with: java ... CollectionRunner gui) =====

    static JsonNode guiCollection;
    static final List<JsonNode> guiRequests = new ArrayList<>();
    static String guiEnv = "";
    static HttpClient guiClient;

    static void startGui() throws Exception {
        HttpClient.Builder cb = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30));
        SSLContext ssl = buildSslContext();
        if (ssl != null) cb.sslContext(ssl);
        guiClient = cb.build();

        int port = Integer.parseInt(conf("gui.port", "8080"));
        // Only this computer can open the page
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);

        server.createContext("/", ex -> {
            try {
                if (!ex.getRequestURI().getPath().equals("/")) {
                    respond(ex, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                ex.getResponseHeaders().set("Cache-Control", "no-store");   // always the newest page
                respond(ex, 200, "text/html; charset=utf-8",
                        Files.readAllBytes(Path.of(conf("gui.page", "index.html"))));
            } catch (Exception e) {
                fail(ex, e);
            }
        });
        server.createContext("/api/services", ex -> {
            try {
                respond(ex, 200, "application/json", MAPPER.writeValueAsBytes(listServices()));
            } catch (Exception e) {
                fail(ex, e);
            }
        });
        server.createContext("/api/run", ex -> {
            try {
                JsonNode in = MAPPER.readTree(ex.getRequestBody());
                ObjectNode out = runForGui(in.path("env").asText(), in.path("scenario").asText(),
                        in.path("id").asInt());
                respond(ex, 200, "application/json", MAPPER.writeValueAsBytes(out));
            } catch (Exception e) {
                fail(ex, e);
            }
        });
        server.createContext("/api/report", ex -> {
            try {
                JsonNode in = MAPPER.readTree(ex.getRequestBody());
                File dir = conf("report.dir", "").isEmpty() ? outDir("reports") : new File(conf("report.dir", ""));
                ObjectNode out = MAPPER.createObjectNode();
                out.set("files", TestReport.generate(dir, in, cfg));
                out.put("folder", dir.getAbsolutePath());
                respond(ex, 200, "application/json", MAPPER.writeValueAsBytes(out));
            } catch (Exception e) {
                fail(ex, e);
            }
        });
        server.createContext("/reports/", ex -> {
            try {
                String name = ex.getRequestURI().getPath().substring("/reports/".length());
                if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
                    respond(ex, 400, "text/plain", "Bad file name".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                File f = new File(conf("report.dir", "").isEmpty() ? outDir("reports") : new File(conf("report.dir", "")), name);
                if (!f.isFile()) {
                    respond(ex, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + name + "\"");
                respond(ex, 200, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        Files.readAllBytes(f.toPath()));
            } catch (Exception e) {
                fail(ex, e);
            }
        });
        // Optional parts (MqTool, CollectionEditor, DbTool, DbImport). A class that is not compiled in is skipped.
        for (String part : new String[]{"MqTool", "CollectionEditor", "DbTool", "DbImport"}) {
            try {
                Class.forName(part).getMethod("register", HttpServer.class).invoke(null, server);
            } catch (ClassNotFoundException e) {
                // not installed
            } catch (Throwable e) {
                System.out.println(part + " not started: " + e);
            }
        }
        server.start();
        System.out.println("Open \u0068ttp://localhost:" + port + " in your browser. Press Ctrl+C to stop.");
    }

    static void respond(HttpExchange ex, int code, String type, byte[] data) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    static void fail(HttpExchange ex, Exception e) throws IOException {
        System.out.println("ERROR: " + e);
        ObjectNode o = MAPPER.createObjectNode();
        o.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        respond(ex, 500, "application/json", MAPPER.writeValueAsBytes(o));
    }

    // environments=SIT=SIT_file.json,UAT=UAT_file.json
    static Map<String, String> environments() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String pair : list("environments")) {
            int i = pair.indexOf('=');
            if (i > 0) m.put(pair.substring(0, i).trim(), pair.substring(i + 1).trim());
        }
        if (m.isEmpty()) m.put("Default", conf("environment.file", "environment.json"));
        return m;
    }

    // Reads the collection again (so a new export is picked up) and lists the services by folder
    static ObjectNode listServices() throws Exception {
        guiCollection = MAPPER.readTree(Files.readString(Path.of(conf("collection.file", "collection.json"))));
        collectionRoot = guiCollection;
        guiRequests.clear();
        guiEnv = "";   // forces the variables to be loaded again

        Map<String, ArrayNode> groups = new LinkedHashMap<>();
        buildGroups(guiCollection.get("item"), null, groups);

        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode envs = out.putArray("environments");
        for (String name : environments().keySet()) envs.add(name);
        ArrayNode g = out.putArray("groups");
        for (Map.Entry<String, ArrayNode> e : groups.entrySet()) {
            ObjectNode one = g.addObject();
            one.put("name", e.getKey());
            one.set("services", e.getValue());
        }
        return out;
    }

    static void buildGroups(JsonNode items, String group, Map<String, ArrayNode> groups) {
        String tokenName = conf("token.request.name", "");
        for (JsonNode item : items) {
            String name = item.path("name").asText();
            if (item.has("item")) {
                buildGroups(item.get("item"), group == null ? name : group, groups);
            } else {
                if (!tokenName.isEmpty() && name.trim().equalsIgnoreCase(tokenName)) continue;
                guiRequests.add(item);
                ObjectNode svc = MAPPER.createObjectNode();
                svc.put("id", guiRequests.size() - 1);
                svc.put("name", displayName(item));
                svc.put("request", name);   // Postman request name, to tell same-named services apart
                groups.computeIfAbsent(group == null ? "(no folder)" : group,
                        k -> MAPPER.createArrayNode()).add(svc);
            }
        }
    }

    // The actual service name from the request body; the Postman request name if it cannot be read
    static String displayName(JsonNode item) {
        try {
            String raw = item.path("request").path("body").path("raw").asText("");
            String n = valueAt(MAPPER.readTree(raw), conf("service.name.path", ""));
            if (!n.isEmpty()) return n;
        } catch (Exception ex) {
            // body has placeholders outside quotes; use the request name
        }
        return item.path("name").asText();
    }

    static void useEnvironment(String env) throws Exception {
        if (env.equals(guiEnv)) return;
        String file = environments().get(env);
        if (file == null) throw new IllegalArgumentException("Unknown environment: " + env);
        vars.clear();
        loadVars(guiCollection.path("variable"));
        loadVars(MAPPER.readTree(Files.readString(Path.of(file))).path("values"));
        authToken = null;   // a new environment needs its own token
        guiEnv = env;
        System.out.println("Environment: " + env + " (" + file + ")");
    }

    static ObjectNode runForGui(String env, String scenario, int id) throws Exception {
        if (guiCollection == null) listServices();
        useEnvironment(env);
        if (authToken == null) fetchToken(guiClient, guiCollection);
        ObjectNode e = runOne(guiClient, guiRequests.get(id), scenario);
        e.put("verdict", verdict(scenario, e));
        return e;
    }

    // BUSINESS_ERROR, ESB_ERROR and BACKEND_ERROR all send the changed (business error) data
    static boolean isBusinessScenario(String scenario) {
        return scenario.equals("BUSINESS_ERROR") || scenario.equals("ESB_ERROR")
                || scenario.equals("BACKEND_ERROR");
    }

    // green = expected result, yellow = expected system error, red = anything else
    static String verdict(String scenario, ObjectNode e) {
        String status = e.path("status").asText();
        String code = e.path("errorCode").isNull() ? "" : e.path("errorCode").asText("");
        boolean systemOrNoReply = code.startsWith(conf("sys.error.prefix", "SYS_ERR")) || code.startsWith("NO_");
        switch (scenario) {
            case "SUCCESS":
                return status.equals("SUCCESS") ? "green" : "red";
            case "BUSINESS_ERROR":
                return status.equals("FAILURE") && !systemOrNoReply ? "green" : "red";
            case "ESB_ERROR":
                return code.equals(conf("esb.error.code", "SYS_ERR_ESB")) ? "yellow" : "red";
            case "BACKEND_ERROR":
                return code.equals(conf("backend.error.prefix", "SYS_ERR_") + e.path("providerId").asText())
                        ? "yellow" : "red";
            case "HEADER_VALIDATION":
            case "BODY_VALIDATION":
                // expected: the system validation error (default SYS_ERR_VAL); anything else is a fail
                return code.equals(conf("validation.error.code", "SYS_ERR_VAL")) ? "yellow" : "red";
            default:
                return "red";
        }
    }

    // Header validation: the field removed from the header (default: the requester id field)
    static String headerTestField() {
        String f = conf("header.test.field", "");
        if (f.isEmpty()) {
            String p = conf("requester.id.path", "");
            f = p.substring(p.lastIndexOf('/') + 1);
        }
        return f;
    }

    // Removes a field from the object called "container" (for example ClientContext), wherever it is
    static boolean removeField(JsonNode node, String container, String field) {
        if (field.isEmpty()) return false;
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            JsonNode c = container.isEmpty() ? obj : obj.get(container);
            if (c != null && c.isObject() && ((ObjectNode) c).has(field)) {
                ((ObjectNode) c).remove(field);
                return true;
            }
            for (Iterator<JsonNode> it = obj.elements(); it.hasNext(); ) {
                if (removeField(it.next(), container, field)) return true;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (removeField(child, container, field)) return true;
            }
        }
        return false;
    }

    // Body validation: keeps only the skipped sections (the request header) and removes the rest
    static JsonNode headerOnly(JsonNode node) {
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            boolean hasHeader = false;
            for (String name : skipFields) {
                if (obj.has(name)) hasHeader = true;
            }
            if (hasHeader) {
                List<String> names = new ArrayList<>();
                obj.fieldNames().forEachRemaining(names::add);
                for (String name : names) {
                    if (!skipFields.contains(name)) obj.remove(name);
                }
            } else {
                for (JsonNode child : obj) headerOnly(child);
            }
        }
        return node;
    }

    // Fills {{variable}} placeholders
    static String resolve(String s) { return resolve(s, false); }

    // For a JSON body: a variable value with a line break, tab or quote would break the JSON text,
    // so those characters are escaped while the value is put in.
    static String resolveJson(String s) { return resolve(s, true); }

    static String escapeForJson(String v) {
        StringBuilder o = new StringBuilder();
        for (char c : v.toCharArray()) {
            if (c == '\n') o.append("\\n");
            else if (c == '\r') o.append("\\r");
            else if (c == '\t') o.append("\\t");
            else if (c < 0x20) o.append(String.format("\\u%04x", (int) c));
            else o.append(c);
        }
        return o.toString();
    }

    static String resolve(String s, boolean json) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (true) {
            int a = s.indexOf("{{", i);
            int e = a < 0 ? -1 : s.indexOf("}}", a);
            if (a < 0 || e < 0) { sb.append(s.substring(i)); break; }
            sb.append(s, i, a);
            String key = s.substring(a + 2, e).trim();
            String val = vars.get(key);
            if (val == null && key.startsWith("$")) val = dynamicVar(key);
            if (val == null) {
                System.out.println("WARNING: variable not found: " + key);
                val = "{{" + key + "}}";
            }
            sb.append(json ? escapeForJson(val) : val);
            i = e + 2;
        }
        return sb.toString();
    }

    static void loadVars(JsonNode arr) {
        for (JsonNode v : arr) {
            if (v.path("enabled").asBoolean(true) && !v.path("disabled").asBoolean(false)) {
                vars.put(v.path("key").asText(), v.path("value").asText());
            }
        }
    }

    // Date-time with milliseconds, then random digits, cut to the configured length.
    // Generated fresh for every request, so it is unique every time.
    static String newRefNo() {
        int length = Integer.parseInt(conf("ref.no.length", "20"));
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS"));
        StringBuilder sb = new StringBuilder(stamp);
        while (sb.length() < length) {
            sb.append(ThreadLocalRandom.current().nextInt(10));
        }
        return sb.substring(sb.length() - length);
    }

    // Builds the SSL settings from config.properties:
    //  client.cert.file / client.cert.password / client.cert.type -> certificate sent to the server
    //  ssl.verify=false -> accept any server certificate (test environments only)
    // Returns null when neither is set, so Java's defaults are used.
    static SSLContext buildSslContext() throws Exception {
        String certFile = conf("client.cert.file", "");
        boolean skipVerify = conf("ssl.verify", "true").equalsIgnoreCase("false");
        if (certFile.isEmpty() && !skipVerify) return null;

        KeyManager[] keyManagers = null;
        if (!certFile.isEmpty()) {
            char[] pwd = conf("client.cert.password", "").toCharArray();
            KeyStore ks = KeyStore.getInstance(conf("client.cert.type", "PKCS12"));
            try (InputStream in = new FileInputStream(certFile)) {
                ks.load(in, pwd);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pwd);
            keyManagers = kmf.getKeyManagers();
        }

        TrustManager[] trustManagers = null;
        if (skipVerify) {
            trustManagers = new TrustManager[] { new X509ExtendedTrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
                public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}
                public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}
                public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}
                public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            } };
        }

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keyManagers, trustManagers, new SecureRandom());
        return ctx;
    }

    static String newTimestamp() {
        return LocalDateTime.now().format(
                DateTimeFormatter.ofPattern(conf("timestamp.format", "yyyy-MM-dd'T'HH:mm:ss.SSS")));
    }

    // Everything the program writes while it runs goes under one folder (output.dir, default "output"):
    // output/results, output/reports, output/backups. Class files go to build/classes (see compile.bat / compile.sh).
    static File outDir(String sub) {
        File d = new File(conf("output.dir", "output"), sub);
        if (!d.isDirectory() && !d.mkdirs()) System.out.println("Cannot create folder " + d.getAbsolutePath());
        return d;
    }

    static String conf(String key, String def) {
        return cfg.getProperty(key, def).trim();
    }

    static String[] list(String key) {
        String v = conf(key, "");
        if (v.isEmpty()) return new String[0];
        String[] parts = v.split(",");
        for (int i = 0; i < parts.length; i++) parts[i] = parts[i].trim();
        return parts;
    }
}
