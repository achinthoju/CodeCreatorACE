import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.naming.*;
import javax.naming.directory.*;
import javax.naming.ldap.*;

/**
 * Shows the comment attribute of service accounts in AD, on a page in your browser.
 * Read-only: it logs in with your own user and searches. It changes nothing in AD.
 * The page is only reachable from this PC. The password is never saved or logged.
 *
 * Java 11 or newer:  java AdCommentCheck.java
 * Java 8:            javac AdCommentCheck.java   then   java AdCommentCheck
 */
public class AdCommentCheck {
    static final File SETTINGS = new File(System.getProperty("user.home"), "ad-comment-check.properties");
    static final String TOKEN = UUID.randomUUID().toString();
    static final int MAX_RESULTS = 200;
    static int port;

    public static void main(String[] args) throws Exception {
        // Trust the same certificates that Windows trusts, including the company's own.
        if (System.getProperty("os.name").startsWith("Windows") && System.getProperty("javax.net.ssl.trustStore") == null) {
            System.setProperty("javax.net.ssl.trustStore", "NONE");
            System.setProperty("javax.net.ssl.trustStoreType", "Windows-ROOT");
        }
        HttpServer web = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        port = web.getAddress().getPort();
        web.createContext("/", AdCommentCheck::handle);
        web.start();
        String url = "http://127.0.0.1:" + port + "/";
        System.out.println("Page: " + url);
        System.out.println("Keep this window open. Close it when you are finished.");
        try { Desktop.getDesktop().browse(new URI(url)); }
        catch (Throwable t) { System.out.println("Open the address above in your browser."); }
    }

    static void handle(HttpExchange x) throws IOException {
        try {
            // Only this page, on this PC, may talk to the tool.
            if (!("127.0.0.1:" + port).equals(x.getRequestHeaders().getFirst("Host"))) { send(x, 403, "text/plain", "Forbidden"); return; }
            String path = x.getRequestURI().getPath();
            if (path.equals("/") && x.getRequestMethod().equals("GET")) { send(x, 200, "text/html", page()); return; }
            if (path.equals("/search") && x.getRequestMethod().equals("POST")) {
                if (!TOKEN.equals(x.getRequestHeaders().getFirst("X-Token"))) { send(x, 403, "text/plain", "Forbidden"); return; }
                send(x, 200, "application/json", search(form(x.getRequestBody())));
                return;
            }
            send(x, 404, "text/plain", "Not found");
        } finally { x.close(); }
    }

    static String search(Map<String, String> f) {
        String server = f.getOrDefault("server", "").trim(), ou = f.getOrDefault("ou", "").trim();
        String user = f.getOrDefault("user", "").trim(), password = f.getOrDefault("password", "");
        boolean secure = !"plain".equals(f.get("mode"));
        Set<String> names = new LinkedHashSet<>();
        for (String n : f.getOrDefault("names", "").split("\\R")) if (!n.trim().isEmpty()) names.add(n.trim());
        if (server.isEmpty() || ou.isEmpty() || user.isEmpty() || password.isEmpty() || names.isEmpty())
            return error("Please fill in every box.");
        if (!server.matches("[A-Za-z0-9.-]+")) return error("LDAP server should be only a name or an IP address.");

        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, secure ? "ldaps://" + server + ":" + Integer.getInteger("securePort", 636) : "ldap://" + server + ":" + Integer.getInteger("plainPort", 389));
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, user);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put("com.sun.jndi.ldap.connect.timeout", "8000");
        env.put("com.sun.jndi.ldap.read.timeout", "20000");

        LdapContext ctx = null;
        try {
            ctx = new InitialLdapContext(env, null);
            LdapName base = new LdapName(ou);
            StringBuilder rows = new StringBuilder();
            for (String n : names) find(ctx, base, n, rows);
            save(server, ou, user, secure);
            return "{\"rows\":[" + rows + "]}";
        } catch (Exception e) {
            return error(explain(e, secure));
        } finally {
            if (ctx != null) try { ctx.close(); } catch (NamingException ignored) { }
        }
    }

    static void find(LdapContext ctx, LdapName base, String name, StringBuilder rows) throws NamingException {
        SearchControls c = new SearchControls();
        c.setSearchScope(SearchControls.SUBTREE_SCOPE);
        c.setReturningAttributes(new String[] {"cn", "comment"});
        c.setCountLimit(MAX_RESULTS);
        String n = escape(name);
        // No objectClass filter: the services can be contact or user objects.
        NamingEnumeration<SearchResult> r = ctx.search(base, "(|(cn=" + n + ")(sAMAccountName=" + n + "))", c);
        int count = 0;
        try {
            while (r.hasMore()) {
                Attributes a = r.next().getAttributes();
                String comment = values(a.get("comment")), cn = values(a.get("cn"));
                row(rows, cn.isEmpty() ? name : cn, comment.isEmpty() ? "(no comment returned)" : comment);
                count++;
            }
        } catch (SizeLimitExceededException e) {
            row(rows, name, "More than " + MAX_RESULTS + " matches. Type more of the name.");
            count++;
        } finally { r.close(); }
        if (count == 0) row(rows, name, "NOT FOUND under this OU");
    }

    /** Makes a typed name safe inside an LDAP filter. * still works as a wildcard. */
    static String escape(String s) {
        return s.replace("\\", "\\5c").replace("(", "\\28").replace(")", "\\29").replace("\0", "\\00");
    }

    static String values(Attribute a) throws NamingException {
        if (a == null) return "";
        List<String> v = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) v.add(String.valueOf(a.get(i)));
        return String.join("; ", v);
    }

    static String explain(Exception e, boolean secure) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = e; t != null && all.length() < 2000; t = t.getCause()) all.append(t).append(' ');
        String m = all.toString();
        if (e instanceof InvalidNameException) return "The OU path is not written correctly.";
        if (e instanceof NameNotFoundException) return "Logged in, but the OU path was not found.";
        if (m.contains("data 775")) return "Your AD account is locked.";
        if (m.contains("data 532") || m.contains("data 773")) return "Your password has expired or must be changed.";
        if (e instanceof AuthenticationException) return "Login failed. Check the user and password. Do not keep trying, or your account may lock.";
        if (m.contains("error code 8") || m.contains("00002028")) return "The server refuses unencrypted login. Choose the Secure connection.";
        if (m.contains("SSLHandshake") || m.contains("CertificateException") || m.contains("PKIX") || m.contains("subject alternative"))
            return "The secure connection was not trusted. Try the server's full name instead of its IP address, or ask the AD team which name to use.";
        if (e instanceof CommunicationException || e instanceof ServiceUnavailableException)
            return "Could not connect to the server on port " + (secure ? "636 (secure)" : "389") + ". Check the server and your network, or ask the AD team if this port is open.";
        return "Error: " + e.getMessage();
    }

    static synchronized void save(String server, String ou, String user, boolean secure) {
        Properties p = new Properties();
        p.setProperty("server", server); p.setProperty("ou", ou); p.setProperty("user", user);
        p.setProperty("mode", secure ? "secure" : "plain");
        try (OutputStream o = new FileOutputStream(SETTINGS)) { p.store(o, "AD comment check. No password is stored."); }
        catch (IOException e) { System.out.println("Could not save the settings: " + e.getMessage()); }
    }

    static Map<String, String> form(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) { b.write(buf, 0, n); if (b.size() > 200000) throw new IOException("Too long"); }
        Map<String, String> m = new HashMap<>();
        for (String kv : b.toString("UTF-8").split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return m;
    }

    static void send(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Frame-Options", "DENY");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }

    static void row(StringBuilder rows, String name, String comment) {
        if (rows.length() > 0) rows.append(',');
        rows.append('[').append(json(name)).append(',').append(json(comment)).append(']');
    }
    static String error(String m) { return "{\"error\":" + json(m) + "}"; }
    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
    static String html(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;"); }

    static String page() {
        Properties p = new Properties();
        if (SETTINGS.exists()) try (InputStream i = new FileInputStream(SETTINGS)) { p.load(i); } catch (Exception ignored) { }
        return String.join("\n",
            "<!DOCTYPE html><html lang='en'><head><meta charset='utf-8'><title>AD Comment Check</title><style>",
            "body{font:16px/1.4 'Segoe UI',Arial,sans-serif;max-width:720px;margin:32px auto;padding:0 20px;color:#222;background:#fff}",
            "h1{font-size:24px}label{display:block;margin-top:12px}input,textarea,select{display:block;width:100%;box-sizing:border-box;padding:7px;border:1px solid #888;border-radius:4px;font:inherit;background:#fff;color:#222}",
            "button{margin-top:14px;padding:9px 18px;background:#1f4e79;color:#fff;border:0;border-radius:4px;font:inherit;cursor:pointer}button:disabled{opacity:.6}",
            "#msg{margin:14px 0;min-height:22px}.bad{color:#a11}#warn{color:#a11;font-size:14px}table{width:100%;border-collapse:collapse}td,th{border:1px solid #bbb;padding:7px 9px;text-align:left;overflow-wrap:anywhere}th{background:#eef2f6}",
            "</style></head><body><h1>AD Comment Check</h1><form id='f'>",
            "<label>LDAP server (remembered)<input name='server' value=\"" + html(p.getProperty("server", "")) + "\"></label>",
            "<label>OU path (remembered)<input name='ou' value=\"" + html(p.getProperty("ou", "")) + "\"></label>",
            "<label>User, as DOMAIN\\user (remembered)<input name='user' autocomplete='off' value=\"" + html(p.getProperty("user", "")) + "\"></label>",
            "<label>Password (not saved)<input name='password' type='password' autocomplete='off'></label>",
            "<label>Connection (remembered)<select name='mode'><option value='secure'>Secure (LDAPS, port 636)</option><option value='plain'" + ("plain".equals(p.getProperty("mode")) ? " selected" : "") + ">Not encrypted (port 389)</option></select></label>",
            "<div id='warn' hidden>Your password will cross the network unencrypted. Use this only if your AD team allows it.</div>",
            "<label>Service names, one per line<textarea name='names' rows='5'></textarea></label>",
            "<button>Show comments</button></form><div id='msg' role='status'></div>",
            "<table id='t' hidden><thead><tr><th>Service</th><th>Comment</th></tr></thead><tbody></tbody></table><script>",
            "const f=document.getElementById('f'),m=document.getElementById('msg'),t=document.getElementById('t'),b=f.querySelector('button');",
            "const w=()=>document.getElementById('warn').hidden=f.mode.value!='plain';f.mode.onchange=w;w();",
            "(f.server.value?f.password:f.server).focus();",
            "f.onsubmit=async e=>{e.preventDefault();b.disabled=true;t.hidden=true;m.className='';m.textContent='Searching...';",
            "try{const r=await fetch('/search',{method:'POST',headers:{'X-Token':'" + TOKEN + "'},body:new URLSearchParams(new FormData(f))});const d=await r.json();",
            "if(d.error){m.className='bad';m.textContent=d.error}else{m.textContent='Done.';const y=t.tBodies[0];y.textContent='';for(const r of d.rows){const q=y.insertRow();for(const c of r)q.insertCell().textContent=c}t.hidden=false}}",
            "catch(x){m.className='bad';m.textContent='The Java window seems to be closed. Start it again.'}b.disabled=false}",
            "</script></body></html>");
    }
}
