import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * Edit, add and delete the requests of the Postman collection file from the browser page.
 * Started from CollectionRunner when this class is compiled in; everything else works the same without it.
 * Before the first change of a run, the collection file is copied to a backup next to it.
 */
public class CollectionEditor {

    static final Pattern METHOD = Pattern.compile("[A-Za-z]{3,7}");
    static boolean backedUp;

    public static void register(HttpServer server) {
        GuiApi.api(server, "/api/edit/get", CollectionEditor::get);
        GuiApi.api(server, "/api/edit/save", CollectionEditor::save);
        GuiApi.api(server, "/api/edit/add", CollectionEditor::add);
        GuiApi.api(server, "/api/edit/delete", CollectionEditor::delete);
        System.out.println("Collection editor is on.");
    }

    // ===== Actions =====

    // The request as it is now, for the edit form
    static synchronized JsonNode get(JsonNode in) throws Exception {
        JsonNode item = request(in);
        JsonNode req = item.path("request");
        ObjectNode o = GuiApi.MAPPER.createObjectNode();
        o.put("name", item.path("name").asText());
        o.put("group", groupOf(item));
        o.put("method", req.path("method").asText("POST"));
        JsonNode u = req.path("url");
        o.put("url", u.isTextual() ? u.asText() : u.path("raw").asText(""));
        StringBuilder h = new StringBuilder();
        for (JsonNode x : req.path("header")) {
            if (x.path("disabled").asBoolean(false)) h.append("# ");
            h.append(x.path("key").asText()).append(": ").append(x.path("value").asText()).append('\n');
        }
        o.put("headers", h.toString().trim());
        o.put("body", req.path("body").path("raw").asText(""));
        return o;
    }

    static synchronized JsonNode save(JsonNode in) throws Exception {
        JsonNode item = request(in);
        apply((ObjectNode) item, in);
        write();
        return done(item);
    }

    // New request in a folder. Settings the form leaves out are taken from a request that already exists
    // (templateId, or the first request of the folder).
    static synchronized JsonNode add(JsonNode in) throws Exception {
        String group = in.path("group").asText("");
        ArrayNode target = folder(group);
        ObjectNode item = GuiApi.MAPPER.createObjectNode();
        JsonNode template = null;
        if (in.has("templateId")) {
            int t = in.path("templateId").asInt(-1);
            if (t >= 0 && t < CollectionRunner.guiRequests.size()) template = CollectionRunner.guiRequests.get(t);
        }
        if (template == null) template = firstRequest(target);
        if (template != null && template.has("request")) {
            item.set("request", template.get("request").deepCopy());
        }
        apply(item, in);
        // the name comes first in a Postman file
        ObjectNode ordered = GuiApi.MAPPER.createObjectNode();
        ordered.put("name", item.path("name").asText());
        ordered.set("request", item.get("request"));
        // keep the group in alphabetical order: put the new request before the first request whose name comes after it
        String newName = ordered.path("name").asText();
        int pos = target.size();
        for (int i = 0; i < target.size(); i++) {
            JsonNode n = target.get(i);
            if (n.has("item")) continue;   // a sub-folder
            if (n.path("name").asText().compareToIgnoreCase(newName) > 0) { pos = i; break; }
        }
        target.insert(pos, ordered);
        write();
        return done(ordered);
    }

    static synchronized JsonNode delete(JsonNode in) throws Exception {
        JsonNode item = request(in);
        ArrayNode parent = parentOf(CollectionRunner.guiCollection.get("item"), item);
        if (parent == null) throw new GuiApi.UserError("The request was not found. Reload the services and try again.");
        for (int i = 0; i < parent.size(); i++) {
            if (parent.get(i) == item) {
                parent.remove(i);
                break;
            }
        }
        write();
        ObjectNode o = GuiApi.MAPPER.createObjectNode();
        o.put("ok", true);
        return o;
    }

    // ===== Helpers =====

    static JsonNode request(JsonNode in) throws GuiApi.UserError {
        int id = in.path("id").asInt(-1);
        if (CollectionRunner.guiCollection == null || id < 0 || id >= CollectionRunner.guiRequests.size()) {
            throw new GuiApi.UserError("The request was not found. Reload the services and try again.");
        }
        return CollectionRunner.guiRequests.get(id);
    }

    // Fills in name, method, URL, headers and body from the form
    static void apply(ObjectNode item, JsonNode in) throws Exception {
        String name = in.path("name").asText("").trim();
        if (name.isEmpty()) throw new GuiApi.UserError("Enter a request name.");
        String method = in.path("method").asText("POST").trim();
        if (!METHOD.matcher(method).matches()) throw new GuiApi.UserError("The method is not valid (for example POST).");
        String url = in.path("url").asText("").trim();
        if (url.isEmpty()) throw new GuiApi.UserError("Enter the URL.");

        String body = in.path("body").asText("");
        if (!body.trim().isEmpty()) {
            try {
                // {{variables}} are fine inside or outside quotes
                GuiApi.MAPPER.readTree(body.replaceAll("\\{\\{[^}]*\\}\\}", "0"));
            } catch (Exception e) {
                throw new GuiApi.UserError("The body is not valid JSON: " + String.valueOf(e.getMessage()).split("\n")[0]);
            }
        }

        ObjectNode req;
        if (item.get("request") instanceof ObjectNode) req = (ObjectNode) item.get("request");
        else req = item.putObject("request");

        item.put("name", name);
        req.put("method", method.toUpperCase());

        JsonNode old = req.get("url");
        if (old != null && old.isObject()) {
            ObjectNode u = (ObjectNode) old;
            u.put("raw", url);
            // the parts would no longer match the raw text; the runner uses the raw text
            u.remove("protocol");
            u.remove("host");
            u.remove("port");
            u.remove("path");
            u.remove("query");
        } else if (old != null && old.isTextual()) {
            req.put("url", url);
        } else {
            req.putObject("url").put("raw", url);
        }

        ArrayNode headers = GuiApi.MAPPER.createArrayNode();
        for (String line : in.path("headers").asText("").split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            boolean off = t.startsWith("#");
            if (off) t = t.substring(1).trim();
            int c = t.indexOf(':');
            if (c <= 0) throw new GuiApi.UserError("A header must look like Name: value. Check this line: " + line.trim());
            ObjectNode h = headers.addObject();
            h.put("key", t.substring(0, c).trim());
            h.put("value", t.substring(c + 1).trim());
            h.put("type", "text");
            if (off) h.put("disabled", true);
        }
        req.set("header", headers);

        ObjectNode b;
        if (req.get("body") instanceof ObjectNode) b = (ObjectNode) req.get("body");
        else b = req.putObject("body");
        b.put("mode", "raw");
        b.put("raw", body);
        if (!b.has("options")) b.putObject("options").putObject("raw").put("language", "json");
    }

    // The list of requests a new request goes into: the folder with this name, or the top level
    static ArrayNode folder(String group) throws GuiApi.UserError {
        ArrayNode root = (ArrayNode) CollectionRunner.guiCollection.get("item");
        if (group.isEmpty() || group.equals("(no folder)")) return root;
        for (JsonNode x : root) {
            if (x.has("item") && x.path("name").asText().equals(group)) return (ArrayNode) x.get("item");
        }
        throw new GuiApi.UserError("The folder was not found: " + group);
    }

    static JsonNode firstRequest(ArrayNode items) {
        for (JsonNode x : items) {
            if (x.has("item")) {
                JsonNode r = firstRequest((ArrayNode) x.get("item"));
                if (r != null) return r;
            } else if (x.has("request")) {
                return x;
            }
        }
        return null;
    }

    static ArrayNode parentOf(JsonNode items, JsonNode target) {
        if (items == null || !items.isArray()) return null;
        for (JsonNode x : items) {
            if (x == target) return (ArrayNode) items;
            if (x.has("item")) {
                ArrayNode p = parentOf(x.get("item"), target);
                if (p != null) return p;
            }
        }
        return null;
    }

    static String groupOf(JsonNode target) {
        for (JsonNode x : CollectionRunner.guiCollection.get("item")) {
            if (x == target) return "(no folder)";
            if (x.has("item") && parentOf(x.get("item"), target) != null) return x.path("name").asText();
        }
        return "";
    }

    // Writes the collection file (a backup of the original first), then reads the services again
    static void write() throws Exception {
        Path file = Path.of(CollectionRunner.conf("collection.file", "collection.json"));
        if (!backedUp && Files.exists(file)) {
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            Path backupDir = Path.of(CollectionRunner.conf("output.dir", "output"), "backups");
            Files.createDirectories(backupDir);
            Path backup = backupDir.resolve(file.getFileName() + ".backup_" + stamp);
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("Collection backup: " + backup.toAbsolutePath());
            backedUp = true;
        }
        byte[] data = GuiApi.MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsString(CollectionRunner.guiCollection).getBytes(StandardCharsets.UTF_8);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        CollectionRunner.listServices();
    }

    static JsonNode done(JsonNode item) {
        ObjectNode o = GuiApi.MAPPER.createObjectNode();
        o.put("ok", true);
        o.put("name", item.path("name").asText());
        return o;
    }
}
