import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.*;

/**
 * Specification generator: writes the next version of an API specification Word file (.docx).
 * The existing document is used as the pattern, so its formatting is kept. Nothing is sent anywhere.
 */
public class SpecGenerator {
    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    static final String PR = "http://schemas.openxmlformats.org/package/2006/relationships";
    static final String HYPERLINK = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink";
    static final String OLE_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/oleObject";
    static final String IMAGE_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/image";
    static final String VML = "urn:schemas-microsoft-com:vml", OFFICE = "urn:schemas-microsoft-com:office:office";
    static final String CT = "http://schemas.openxmlformats.org/package/2006/content-types";

    /** Settings with their defaults; the main program writes them to the settings file. */
    static final String[][] DEFAULTS = {
        {"spec.heading.prefix", "API Name:", "Text in front of the service name in each service heading"},
        {"spec.req.title", "Request Message Structure", "Heading text above the request fields table"},
        {"spec.res.title", "Response Message Structure", "Heading text above the response fields table"},
        {"spec.group.once", "This group will occur only once", "Group row text for the request and response root"},
        {"spec.group.many", "This group may occur multiple times", "Group row text for a repeating group"},
        {"spec.group.dash", "\u2013", "Dash between the group path and the group text (a space is put on each side)"},
        {"spec.date.format", "dd-MMM-yyyy", "Date format in the version history"},
        {"spec.history.cols", "Version,Revision Date,Details of Change,Reason for Change,Affected Sections,Updated By", "Version history column headers, in this order: version, date, services, reason, sections, updated by"},
        {"spec.apilist.cols", "S.No,API Name,API Description", "API list table column headers"},
        {"spec.samples.labels", "Sample Request,Sample Response,Error Response", "Labels written above each message in the samples text file"},
        {"spec.required.default", "O", "Required value for new fields"},
        {"spec.type.default", "String", "Data type for new fields"},
    };

    static String cfg(String k) { return AceGenerator.cfg(k); }
    static List<String> cfgList(String k) { return AceGenerator.cfgList(k); }
    static String str(Map<String, Object> m, String k) { return AceGenerator.str(m, k); }
    static Map<String, Object> asMap(Object o) { return AceGenerator.asMap(o); }
    static List<Object> asList(Object o) { return AceGenerator.asList(o); }

    static Object handle(String path, Map<String, Object> in) throws Exception {
        switch (path) {
            case "/api/spec/open": return open(in);
            case "/api/spec/section": return section(in);
            case "/api/spec/fields": return fields(in);
            case "/api/spec/headers": return headers(in);
            case "/api/spec/generate": return generate(in);
            case "/api/spec/import": return importSpec(in);
            case "/api/spec/csv": return exportCsv(in);
            case "/api/spec/index": return index(pathOf(in));
            case "/api/spec/compare": return compare(in);
            case "/api/spec/health": return health(in);
            default: return null;
        }
    }

    // =====================================================================
    // Word file access
    // =====================================================================

    static class Docx {
        final Path file;
        final Map<String, byte[]> parts = new LinkedHashMap<>();
        Document doc, rels;
        Element body;

        Docx(Path file) throws Exception {
            this.file = file;
            try (ZipInputStream z = new ZipInputStream(Files.newInputStream(file))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) if (!e.isDirectory()) parts.put(e.getName(), z.readAllBytes());
            }
            if (!parts.containsKey("word/document.xml")) throw new IllegalArgumentException("Not a Word (.docx) file: " + file);
            doc = parse(parts.get("word/document.xml"));
            body = first(doc.getDocumentElement(), "body");
            byte[] r = parts.get("word/_rels/document.xml.rels");
            rels = r == null ? null : parse(r);
        }

        static Document parse(byte[] b) throws Exception {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            Document d = f.newDocumentBuilder().parse(new ByteArrayInputStream(b));
            d.setXmlStandalone(true);
            return d;
        }

        static byte[] bytes(Document d) throws Exception {
            Transformer t = TransformerFactory.newInstance().newTransformer();
            t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            t.setOutputProperty(OutputKeys.INDENT, "no");
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            t.transform(new DOMSource(d), new StreamResult(o));
            return o.toByteArray();
        }

        /** Removes relationships (and their parts) that nothing in the document uses any more, e.g. a replaced attachment. */
        void dropUnused(Set<String> candidates) throws Exception {
            if (rels == null || candidates.isEmpty()) return;
            Set<String> used = new HashSet<>();
            Matcher m = Pattern.compile("\\br:(?:id|embed|link|pict)=\"([^\"]+)\"").matcher(new String(bytes(doc), StandardCharsets.UTF_8));
            while (m.find()) used.add(m.group(1));
            NodeList l = rels.getDocumentElement().getElementsByTagNameNS(PR, "Relationship");
            Document ct = parse(parts.get("[Content_Types].xml"));
            for (int i = l.getLength() - 1; i >= 0; i--) {
                Element e = (Element) l.item(i);
                String id = e.getAttribute("Id"), target = e.getAttribute("Target");
                if (!candidates.contains(id) || used.contains(id)) continue;
                boolean shared = false;
                for (int k = 0; k < l.getLength(); k++) { Element o = (Element) l.item(k); if (o != e && o.getAttribute("Target").equals(target) && used.contains(o.getAttribute("Id"))) shared = true; }
                e.getParentNode().removeChild(e);
                if (shared) continue;
                String part = "word/" + target;
                parts.remove(part);
                NodeList ov = ct.getDocumentElement().getElementsByTagNameNS(CT, "Override");
                for (int k = ov.getLength() - 1; k >= 0; k--) if (((Element) ov.item(k)).getAttribute("PartName").equals("/" + part)) ov.item(k).getParentNode().removeChild(ov.item(k));
            }
            parts.put("[Content_Types].xml", bytes(ct));
        }

        final Set<String> replaced = new HashSet<>();

        void save(Path out) throws Exception {
            dropUnused(replaced);
            parts.put("word/document.xml", bytes(doc));
            if (rels != null) parts.put("word/_rels/document.xml.rels", bytes(rels));
            Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(tmp))) {
                for (Map.Entry<String, byte[]> e : parts.entrySet()) {
                    z.putNextEntry(new ZipEntry(e.getKey()));
                    z.write(e.getValue());
                    z.closeEntry();
                }
            }
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        }

        String relTarget(String id) {
            if (rels == null) return null;
            NodeList l = rels.getDocumentElement().getElementsByTagNameNS(PR, "Relationship");
            for (int i = 0; i < l.getLength(); i++) {
                Element e = (Element) l.item(i);
                if (e.getAttribute("Id").equals(id)) return e.getAttribute("Target");
            }
            return null;
        }

        /** Part bytes for a relationship target relative to word/. */
        byte[] part(String target) {
            if (target == null) return null;
            String p = target.startsWith("/") ? target.substring(1) : "word/" + target;
            return parts.get(Paths.get(p).normalize().toString().replace('\\', '/'));
        }

        String addRel(String type, String target) {
            Element root = rels.getDocumentElement();
            Set<String> ids = new HashSet<>();
            NodeList l = root.getElementsByTagNameNS(PR, "Relationship");
            for (int i = 0; i < l.getLength(); i++) ids.add(((Element) l.item(i)).getAttribute("Id"));
            int n = 1;
            while (ids.contains("rIdSpec" + n)) n++;
            Element e = rels.createElementNS(PR, "Relationship");
            e.setAttribute("Id", "rIdSpec" + n);
            e.setAttribute("Type", type);
            e.setAttribute("Target", target);
            root.appendChild(e);
            return "rIdSpec" + n;
        }

        /** Adds a part (e.g. word/embeddings/x.bin) with its content type; returns the name used. */
        String addPart(String folder, String base, String ext, byte[] bytes, String contentType) throws Exception {
            int n = 1;
            while (parts.containsKey("word/" + folder + "/" + base + n + "." + ext)) n++;
            String name = "word/" + folder + "/" + base + n + "." + ext;
            parts.put(name, bytes);
            Document ct = parse(parts.get("[Content_Types].xml"));
            Element o = ct.createElementNS(CT, "Override");
            o.setAttribute("PartName", "/" + name);
            o.setAttribute("ContentType", contentType);
            ct.getDocumentElement().appendChild(o);
            parts.put("[Content_Types].xml", bytes(ct));
            return name.substring("word/".length());
        }

        /** Makes Word update fields (table of contents, page numbers) when the file is opened. */
        void updateFieldsOnOpen() throws Exception {
            byte[] b = parts.get("word/settings.xml");
            if (b == null) return;
            Document st = parse(b);
            Element root = st.getDocumentElement();
            if (first(root, "updateFields") != null) { first(root, "updateFields").setAttributeNS(W, "w:val", "true"); parts.put("word/settings.xml", bytes(st)); return; }
            Element u = st.createElementNS(W, "w:updateFields");
            u.setAttributeNS(W, "w:val", "true");
            List<String> after = Arrays.asList("hdrShapeDefaults", "footnotePr", "endnotePr", "compat", "docVars", "rsids", "mathPr", "attachedSchema", "themeFontLang",
                "clrSchemeMapping", "doNotIncludeSubdocsInStats", "doNotAutoCompressPictures", "forceUpgrade", "captions", "readModeInkLockDown", "smartTagType",
                "schemaLibrary", "shapeDefaults", "doNotEmbedSmartTags", "decimalSymbol", "listSeparator");
            Node ref = null;
            for (Node n = root.getFirstChild(); n != null && ref == null; n = n.getNextSibling())
                if (n instanceof Element && after.contains(n.getLocalName())) ref = n;
            root.insertBefore(u, ref);
            parts.put("word/settings.xml", bytes(st));
        }

        /** Adds an external hyperlink relationship and returns its id. */
        String addLink(String url) {
            Element root = rels.getDocumentElement();
            Set<String> ids = new HashSet<>();
            NodeList l = root.getElementsByTagNameNS(PR, "Relationship");
            for (int i = 0; i < l.getLength(); i++) ids.add(((Element) l.item(i)).getAttribute("Id"));
            int n = 1;
            while (ids.contains("rIdSpec" + n)) n++;
            Element e = rels.createElementNS(PR, "Relationship");
            e.setAttribute("Id", "rIdSpec" + n);
            e.setAttribute("Type", HYPERLINK);
            e.setAttribute("Target", url);
            e.setAttribute("TargetMode", "External");
            root.appendChild(e);
            return "rIdSpec" + n;
        }
    }

    static Element first(Element p, String local) {
        for (Node n = p.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && W.equals(n.getNamespaceURI()) && local.equals(n.getLocalName())) return (Element) n;
        return null;
    }

    static List<Element> kids(Element p, String local) {
        List<Element> l = new ArrayList<>();
        for (Node n = p.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && W.equals(n.getNamespaceURI()) && (local == null || local.equals(n.getLocalName()))) l.add((Element) n);
        return l;
    }

    static List<Element> all(Element p, String local) {
        List<Element> l = new ArrayList<>();
        NodeList nl = p.getElementsByTagNameNS(W, local);
        for (int i = 0; i < nl.getLength(); i++) l.add((Element) nl.item(i));
        return l;
    }

    static boolean is(Node n, String local) { return n instanceof Element && W.equals(n.getNamespaceURI()) && local.equals(n.getLocalName()); }

    /** Text of a paragraph, cell or row: w:t plus tabs and breaks. */
    static String text(Element e) {
        StringBuilder b = new StringBuilder();
        textInto(e, b);
        return b.toString();
    }

    static void textInto(Node n, StringBuilder b) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (is(c, "t")) b.append(c.getTextContent());
            else if (is(c, "tab")) b.append('\t');
            else if (is(c, "br") || is(c, "cr")) b.append('\n');
            else if (is(c, "delText") || is(c, "instrText")) continue;
            else if (c instanceof Element) textInto(c, b);
        }
    }

    static String cellText(Element tc) {
        List<String> lines = new ArrayList<>();
        for (Element p : kids(tc, "p")) lines.add(text(p));
        return String.join("\n", lines).trim();
    }

    /** Replaces the text of a table cell, keeping the first paragraph's and first run's formatting. */
    static void setCellText(Element tc, String value) {
        List<Element> ps = kids(tc, "p");
        Document d = tc.getOwnerDocument();
        Element pt = ps.isEmpty() ? d.createElementNS(W, "w:p") : ps.get(0);
        Element pPr = first(pt, "pPr");
        Element rPr = null;
        for (Element r : all(pt, "r")) { rPr = first(r, "rPr"); if (rPr != null) break; }
        if (rPr == null && pPr != null && first(pPr, "rPr") != null) {
            rPr = (Element) first(pPr, "rPr").cloneNode(true);
            rPr = (Element) d.renameNode(rPr, W, "w:rPr");
        }
        for (Element p : ps) tc.removeChild(p);
        String[] lines = value.replace("\r", "").split("\n", -1);
        for (String line : lines) {
            Element p = d.createElementNS(W, "w:p");
            if (pPr != null) p.appendChild(pPr.cloneNode(true));
            Element r = d.createElementNS(W, "w:r");
            if (rPr != null) r.appendChild(rPr.cloneNode(true));
            Element t = d.createElementNS(W, "w:t");
            t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
            t.setTextContent(line);
            r.appendChild(t);
            p.appendChild(r);
            tc.appendChild(p);
        }
    }

    /** Replaces text inside one paragraph even when Word has split it over several runs. */
    static boolean replaceInParagraph(Element p, String from, String to) {
        List<Element> ts = new ArrayList<>();
        for (Element t : all(p, "t")) ts.add(t);
        StringBuilder all = new StringBuilder();
        List<int[]> spans = new ArrayList<>();
        for (Element t : ts) { int s = all.length(); all.append(t.getTextContent()); spans.add(new int[]{s, all.length()}); }
        int at = all.indexOf(from);
        if (at < 0 || from.isEmpty()) return false;
        int end = at + from.length();
        boolean placed = false;
        for (int i = 0; i < ts.size(); i++) {
            int s = spans.get(i)[0], e = spans.get(i)[1];
            if (e <= at || s >= end) continue;
            String tx = ts.get(i).getTextContent();
            int a = Math.max(at, s) - s, b = Math.min(end, e) - s;
            String repl = placed ? "" : to;
            placed = true;
            ts.get(i).setTextContent(tx.substring(0, a) + repl + tx.substring(b));
            ts.get(i).setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
        }
        return true;
    }

    static String norm(String s) { return s == null ? "" : s.toLowerCase().replaceAll("[^a-z0-9]", ""); }

    static Element findTable(Document d, List<String> headers) {
        for (Element tbl : all(d.getDocumentElement(), "tbl")) {
            List<Element> rows = kids(tbl, "tr");
            if (rows.isEmpty()) continue;
            String h = norm(text(rows.get(0)));
            boolean ok = true;
            for (String x : headers) if (!h.contains(norm(x))) ok = false;
            if (ok) return tbl;
        }
        return null;
    }

    /** Column index of each header name (by text), -1 when missing. */
    static int[] columns(Element tbl, List<String> names) {
        List<Element> cells = kids(kids(tbl, "tr").get(0), "tc");
        int[] idx = new int[names.size()];
        for (int k = 0; k < names.size(); k++) {
            idx[k] = -1;
            for (int c = 0; c < cells.size(); c++) if (norm(cellText(cells.get(c))).equals(norm(names.get(k)))) { idx[k] = c; break; }
            if (idx[k] < 0) for (int c = 0; c < cells.size(); c++) if (norm(cellText(cells.get(c))).contains(norm(names.get(k)))) { idx[k] = c; break; }
        }
        return idx;
    }

    // =====================================================================
    // Document model: version, history, sections
    // =====================================================================

    static class Spec {
        final Docx d;
        Element history, apiList;
        String version = "", prefix = "", ext = ".docx";
        final List<Map<String, Object>> sections = new ArrayList<>();

        final Map<String, Integer> styleLevels = new HashMap<>();

        Spec(Path f) throws Exception {
            d = new Docx(f);
            readStyles();
            Matcher m = Pattern.compile("(?i)^(.*[_-]v)(\\d+(?:\\.\\d+)*)(\\.docx)$").matcher(f.getFileName().toString());
            if (m.matches()) { prefix = m.group(1); version = m.group(2); ext = m.group(3); }
            List<String> hc = cfgList("spec.history.cols");
            history = findTable(d.doc, Arrays.asList(hc.get(0), hc.get(1)));
            List<String> ac = cfgList("spec.apilist.cols");
            apiList = findTable(d.doc, Arrays.asList(ac.get(0), ac.get(1)));
            String pre = norm(cfg("spec.heading.prefix"));
            for (Element p : kids(d.body, "p")) {
                String t = text(p).trim();
                if (!pre.isEmpty() && norm(t.replaceFirst("^[\\d.\\s]+", "")).startsWith(pre)) {
                    int c = t.indexOf(':');
                    String name = c >= 0 ? t.substring(c + 1).trim() : t;
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("el", p);
                    sections.add(s);
                }
            }
        }

        String nextVersion() {
            if (version.isEmpty()) return "";
            String[] p = version.split("\\.");
            p[p.length - 1] = String.valueOf(Integer.parseInt(p[p.length - 1]) + 1);
            return String.join(".", p);
        }

        Element headingOf(String service) {
            for (Map<String, Object> s : sections) if (norm((String) s.get("name")).equals(norm(service))) return (Element) s.get("el");
            return null;
        }

        /** Rows of the version history as lists of cell texts, in the configured column order. */
        List<String[]> historyRows() {
            List<String[]> out = new ArrayList<>();
            if (history == null) return out;
            int[] ci = columns(history, cfgList("spec.history.cols"));
            List<Element> rows = kids(history, "tr");
            for (int r = 1; r < rows.size(); r++) {
                List<Element> cells = kids(rows.get(r), "tc");
                String[] v = new String[ci.length];
                for (int k = 0; k < ci.length; k++) v[k] = ci[k] >= 0 && ci[k] < cells.size() ? cellText(cells.get(ci[k])) : "";
                out.add(v);
            }
            return out;
        }

        static final Pattern SEC = Pattern.compile("\\b(\\d+)\\.(\\d+)\\b");

        /** Highest section number in the history's Affected Sections column, e.g. {4, 21}. */
        int[] maxSection() {
            int[] best = null;
            for (String[] r : historyRows()) {
                Matcher m = SEC.matcher(r[4]);
                while (m.find()) {
                    int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2));
                    if (best == null || a > best[0] || (a == best[0] && b > best[1])) best = new int[]{a, b};
                }
            }
            return best;
        }

        /** Section of an existing service, from the latest history row that names it. */
        String sectionOf(String service) {
            List<String[]> rows = historyRows();
            for (int i = rows.size() - 1; i >= 0; i--) {
                String[] r = rows.get(i);
                List<String> names = new ArrayList<>();
                for (String line : r[2].split("\n")) if (!line.trim().isEmpty()) names.add(line.trim());
                int at = -1;
                for (int k = 0; k < names.size(); k++) if (norm(names.get(k)).equals(norm(service))) at = k;
                if (at < 0) continue;
                List<String> secs = new ArrayList<>();
                Matcher m = SEC.matcher(r[4]);
                while (m.find()) secs.add(m.group());
                if (secs.isEmpty()) continue;
                return secs.size() == names.size() ? secs.get(at) : secs.get(0);
            }
            return "";
        }

        /** Block elements (paragraphs, tables) of a service section, from its heading up to the next heading. */
        List<Element> block(Element heading) {
            List<Element> out = new ArrayList<>();
            int lvl = level(heading);
            out.add(heading);
            for (Node n = heading.getNextSibling(); n != null; n = n.getNextSibling()) {
                if (!(n instanceof Element)) continue;
                Element e = (Element) n;
                if (is(e, "sectPr")) break;
                if (is(e, "p")) {
                    boolean isApi = false;
                    for (Map<String, Object> s : sections) if (s.get("el") == e) isApi = true;
                    int l = level(e);
                    if (isApi || (l > 0 && lvl > 0 && l <= lvl)) break;
                }
                out.add(e);
            }
            return out;
        }

        /** Outline level of each paragraph style in styles.xml, following "based on" styles. */
        void readStyles() throws Exception {
            byte[] b = d.parts.get("word/styles.xml");
            if (b == null) return;
            Document st = Docx.parse(b);
            Map<String, String> basedOn = new HashMap<>();
            Map<String, Integer> own = new HashMap<>();
            for (Element e : all(st.getDocumentElement(), "style")) {
                String id = e.getAttributeNS(W, "styleId");
                Element bo = first(e, "basedOn");
                if (bo != null) basedOn.put(id, bo.getAttributeNS(W, "val"));
                Element pPr = first(e, "pPr");
                Element ol = pPr == null ? null : first(pPr, "outlineLvl");
                if (ol != null) try { own.put(id, Integer.parseInt(ol.getAttributeNS(W, "val")) + 1); } catch (Exception ignore) { }
            }
            for (String id : basedOn.keySet()) {
                String cur = id;
                for (int i = 0; i < 10 && cur != null; i++) {
                    if (own.containsKey(cur)) { styleLevels.put(id, own.get(cur)); break; }
                    cur = basedOn.get(cur);
                }
            }
            styleLevels.putAll(own);
        }

        /** Heading level from the paragraph's outline level or its style (Heading2 = 2); 0 when not a heading. */
        int level(Element p) {
            Element pPr = first(p, "pPr");
            if (pPr == null) return 0;
            Element ol = first(pPr, "outlineLvl");
            if (ol != null) try { int v = Integer.parseInt(ol.getAttributeNS(W, "val")); return v >= 9 ? 0 : v + 1; } catch (Exception ignore) { }
            Element st = first(pPr, "pStyle");
            if (st == null) return 0;
            String id = st.getAttributeNS(W, "val");
            Integer lv = styleLevels.get(id);
            if (lv != null) return lv >= 10 ? 0 : lv;
            Matcher m = Pattern.compile("(?i)^(heading|berschrift|titre|titolo|kop)\\D*(\\d)$").matcher(id);
            return m.find() ? Integer.parseInt(m.group(2)) : 0;
        }

        /** The request and response tables in a section block, found by the heading text above them. */
        Element[] structureTables(List<Element> block) {
            Element req = null, res = null;
            String last = "";
            for (Element e : block) {
                if (is(e, "p")) { String t = text(e).trim(); if (!t.isEmpty()) last = t; continue; }
                if (!is(e, "tbl")) continue;
                if (req == null && norm(last).contains(norm(cfg("spec.req.title")))) req = e;
                else if (res == null && norm(last).contains(norm(cfg("spec.res.title")))) res = e;
            }
            return new Element[]{req, res};
        }
    }

    static Path pathOf(Map<String, Object> in) {
        String f = str(in, "file").trim().replaceAll("^\"|\"$", "");
        if (f.isEmpty()) throw new IllegalArgumentException("Choose the existing specification (.docx).");
        Path p = Paths.get(f);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("File not found: " + f);
        return p;
    }

    // =====================================================================
    // API: open the document
    // =====================================================================

    static Map<String, Object> open(Map<String, Object> in) throws Exception {
        Path f = pathOf(in);
        Spec s = new Spec(f);
        Map<String, Object> r = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        r.put("file", f.toString());
        r.put("version", s.version);
        r.put("nextVersion", s.nextVersion());
        if (s.version.isEmpty()) notes.add("The file name has no version (…_v2.7.docx or …-v2.7.docx). Type the new version yourself.");
        if (s.history == null) notes.add("No version history table found (headers " + cfgList("spec.history.cols").subList(0, 2) + ").");
        if (s.apiList == null) notes.add("No API list table found (headers " + cfgList("spec.apilist.cols") + ").");
        int[] max = s.maxSection();
        r.put("maxSection", max == null ? "" : max[0] + "." + max[1]);
        List<Object> list = new ArrayList<>();
        for (Map<String, Object> sec : s.sections) {
            String name = (String) sec.get("name");
            list.add(AceGenerator.map("name", name, "section", s.sectionOf(name)));
        }
        r.put("services", list);
        if (s.sections.isEmpty()) notes.add("No service headings found (text starting with '" + cfg("spec.heading.prefix") + "').");
        else {
            // the last section is the pattern for new services: give its table columns
            Map<String, Object> lastSec = s.sections.get(s.sections.size() - 1);
            Element[] t = s.structureTables(s.block((Element) lastSec.get("el")));
            r.put("patternService", lastSec.get("name"));
            r.put("reqCols", t[0] == null ? new ArrayList<>() : headerCells(t[0]));
            r.put("resCols", t[1] == null ? new ArrayList<>() : headerCells(t[1]));
            if (t[0] == null || t[1] == null) notes.add("The last service section (" + lastSec.get("name") + ") has no '" + cfg("spec.req.title") + "' or '" + cfg("spec.res.title") + "' table to copy.");
        }
        r.put("notes", notes);
        return r;
    }

    static List<Object> headerCells(Element tbl) {
        List<Object> l = new ArrayList<>();
        for (Element tc : kids(kids(tbl, "tr").get(0), "tc")) l.add(cellText(tc));
        return l;
    }

    // =====================================================================
    // API: read the fields of an existing service
    // =====================================================================

    static Map<String, Object> section(Map<String, Object> in) throws Exception {
        Spec s = new Spec(pathOf(in));
        String svc = str(in, "service").trim();
        Element h = s.headingOf(svc);
        if (h == null) throw new IllegalArgumentException("No section with the heading '" + cfg("spec.heading.prefix") + " " + svc + "' in the document.");
        Element[] t = s.structureTables(s.block(h));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("section", s.sectionOf(svc));
        r.put("request", t[0] == null ? null : readTable(t[0]));
        r.put("response", t[1] == null ? null : readTable(t[1]));
        return r;
    }

    static Map<String, Object> readTable(Element tbl) {
        List<Element> rows = kids(tbl, "tr");
        List<Object> out = new ArrayList<>();
        int cols = kids(rows.get(0), "tc").size();
        for (int i = 1; i < rows.size(); i++) {
            List<Element> cells = kids(rows.get(i), "tc");
            List<Object> v = new ArrayList<>();
            for (Element c : cells) v.add(cellText(c));
            boolean group = cells.size() == 1 || (cells.size() < cols && cells.size() <= 2);
            if (group) { String all = String.join(" ", v.stream().map(String::valueOf).toArray(String[]::new)).trim(); v = new ArrayList<>(); v.add(all); }
            out.add(AceGenerator.map("kind", group ? "group" : "field", "cells", v, "orig", i));
        }
        return AceGenerator.map("cols", headerCells(tbl), "rows", out);
    }

    // =====================================================================
    // API: fields from a pasted sample message or pasted Excel rows
    // =====================================================================

    static Map<String, Object> fields(Map<String, Object> in) throws Exception {
        String text = str(in, "text");
        String root = str(in, "root").trim();
        List<Object> cols = asList(in.get("cols"));
        List<Map<String, String>> fl = str(in, "kind").equals("excel") ? fromExcel(text, root) : fromSample(text, root);
        return AceGenerator.map("rows", toRows(fl, root, cols));
    }

    static List<Map<String, String>> fromExcel(String text, String root) {
        List<Map<String, String>> out = new ArrayList<>();
        for (String line : text.replace("\r", "").split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] c = line.split("\t", -1);
            String path = c[0].trim().replace('.', '/');
            if (norm(path).equals("fieldname") || norm(path).equals("field") || norm(path).equals("fieldpath")) continue;
            Map<String, String> f = new LinkedHashMap<>();
            f.put("path", path);
            f.put("desc", c.length > 1 ? c[1].trim() : "");
            f.put("req", c.length > 2 ? c[2].trim() : "");
            f.put("type", c.length > 3 ? c[3].trim() : "");
            f.put("size", c.length > 4 ? c[4].trim() : "");
            f.put("remarks", c.length > 5 ? c[5].trim() : "");
            out.add(f);
        }
        return out;
    }

    /** Fields of a JSON or XML sample; a wrapper element (backend root, SOAP envelope) is dropped. */
    static List<Map<String, String>> fromSample(String text, String root) throws Exception {
        String t = text.trim();
        List<Map<String, String>> out = new ArrayList<>();
        if (t.startsWith("<")) {
            Document d = Docx.parse(t.getBytes(StandardCharsets.UTF_8));
            Element e = d.getDocumentElement();
            while (true) {
                List<Element> ch = elementKids(e);
                String ln = local(e);
                if (ln.equalsIgnoreCase("Envelope")) { e = byLocal(ch, "Body") != null ? byLocal(ch, "Body") : e; continue; }
                if (ln.equalsIgnoreCase("Body") && ch.size() == 1) { e = ch.get(0); continue; }
                break;
            }
            xmlLeaves(e, "", out, new HashSet<>());
        } else {
            Object o = AceGenerator.Json.parse(t);
            if (o instanceof Map && ((Map<?, ?>) o).size() == 1) {
                Object v = ((Map<?, ?>) o).values().iterator().next();
                if (v instanceof Map) o = v;
            }
            jsonLeaves(o, "", out, new HashSet<>());
        }
        return out;
    }

    static List<Element> elementKids(Element e) {
        List<Element> l = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element) l.add((Element) n);
        return l;
    }
    static String local(Element e) { return e.getLocalName() != null ? e.getLocalName() : e.getNodeName().replaceAll(".*:", ""); }
    static Element byLocal(List<Element> l, String name) { for (Element e : l) if (local(e).equalsIgnoreCase(name)) return e; return null; }

    static void xmlLeaves(Element e, String path, List<Map<String, String>> out, Set<String> seen) {
        Map<String, Integer> count = new HashMap<>();
        for (Element c : elementKids(e)) count.merge(local(c), 1, Integer::sum);
        for (Element c : elementKids(e)) {
            String p = (path.isEmpty() ? "" : path + "/") + local(c) + (count.get(local(c)) > 1 ? "[]" : "");
            if (elementKids(c).isEmpty()) { if (seen.add(p)) out.add(field(p, c.getTextContent().trim())); }
            else if (!seen.contains(p + "/*")) { seen.add(p + "/*"); xmlLeaves(c, p, out, seen); }
        }
    }

    static void jsonLeaves(Object o, String path, List<Map<String, String>> out, Set<String> seen) {
        if (o instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) jsonLeaves(e.getValue(), (path.isEmpty() ? "" : path + "/") + e.getKey(), out, seen);
        } else if (o instanceof List) {
            List<?> l = (List<?>) o;
            if (l.isEmpty()) { if (seen.add(path + "[]")) out.add(field(path + "[]", "")); return; }
            if (l.get(0) instanceof Map || l.get(0) instanceof List) for (Object x : l) jsonLeaves(x, path + "[]", out, seen);
            else if (seen.add(path + "[]")) out.add(field(path + "[]", String.valueOf(l.get(0))));
        } else if (seen.add(path)) out.add(field(path, o == null ? "" : String.valueOf(o)));
    }

    static Map<String, String> field(String path, String value) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("path", path);
        f.put("value", value);
        return f;
    }

    /** Field list to table rows: root group row, a group row before each repeating group, then the fields. */
    static List<Object> toRows(List<Map<String, String>> fl, String root, List<Object> cols) {
        String dash = " " + cfg("spec.group.dash") + " ";
        List<Object> rows = new ArrayList<>();
        rows.add(AceGenerator.map("kind", "group", "cells", new ArrayList<>(Collections.singletonList(root + dash + cfg("spec.group.once")))));
        Set<String> groups = new HashSet<>();
        for (Map<String, String> f : fl) {
            String p = f.get("path").replaceAll("^/+", "");
            if (!root.isEmpty() && !p.equals(root) && !p.startsWith(root + "/")) p = root + "/" + p;
            // a repeating group gets its group row once, before its first field
            int k = p.indexOf("[]");
            while (k >= 0) {
                String g = p.substring(0, k);
                if (groups.add(g) && !(k + 2 >= p.length())) rows.add(AceGenerator.map("kind", "group", "cells", new ArrayList<>(Collections.singletonList(g + dash + cfg("spec.group.many")))));
                k = p.indexOf("[]", k + 2);
            }
            String name = p.replace("[]", "");
            List<Object> cells = new ArrayList<>();
            for (Object c : cols) {
                String h = norm(String.valueOf(c));
                String v = "";
                if (h.contains("fieldname") || h.equals("field") || h.contains("fieldpath")) v = name;
                else if (h.contains("description")) v = f.getOrDefault("desc", "");
                else if (h.contains("required") || h.contains("mandatory")) v = f.getOrDefault("req", "").isEmpty() ? cfg("spec.required.default") : f.get("req");
                else if (h.contains("datatype") || h.equals("type")) v = f.getOrDefault("type", "").isEmpty() ? cfg("spec.type.default") : f.get("type");
                else if (h.contains("size") || h.contains("length")) v = f.getOrDefault("size", "");
                else if (h.contains("remark")) v = f.getOrDefault("remarks", "");
                cells.add(v);
            }
            rows.add(AceGenerator.map("kind", "field", "cells", cells, "value", f.getOrDefault("value", "")));
        }
        return rows;
    }

    // =====================================================================
    // API: sample header templates, kept in a file on this PC
    // =====================================================================

    static Path headersFile() { return AceGenerator.HOME.resolve("spec-headers.json"); }

    static final String DEFAULT_HEADERS = "{\n"
        + "  \"request\": {\"RequestHeader\": {\"APIContext\": {\"ServiceName\": \"{SERVICE}\", \"ProviderID\": \"{PROVIDER}\"}, \"ClientContext\": {\"ChannelID\": \"CH01\", \"ReqRefNo\": \"REF0000000001\", \"ReqTimestamp\": \"2026-01-01T10:00:00.000\"}, \"ServerContext\": {}}},\n"
        + "  \"response\": {\"ResponseHeader\": {\"APIContext\": {\"ServiceName\": \"{SERVICE}\", \"ProviderID\": \"{PROVIDER}\"}, \"ClientContext\": {\"ChannelID\": \"CH01\", \"ReqRefNo\": \"REF0000000001\", \"ReqTimestamp\": \"2026-01-01T10:00:00.000\"}, \"ServerContext\": {}, \"APIResponse\": {\"RespRefNo\": \"ESB0000000001\", \"RespTimestamp\": \"2026-01-01T10:00:01.000\", \"StatusCode\": \"0\"}}},\n"
        + "  \"error\": {\"ResponseHeader\": {\"APIContext\": {\"ServiceName\": \"{SERVICE}\", \"ProviderID\": \"{PROVIDER}\"}, \"ClientContext\": {\"ChannelID\": \"CH01\", \"ReqRefNo\": \"REF0000000001\", \"ReqTimestamp\": \"2026-01-01T10:00:00.000\"}, \"ServerContext\": {}, \"APIResponse\": {\"RespRefNo\": \"ESB0000000001\", \"RespTimestamp\": \"2026-01-01T10:00:01.000\", \"StatusCode\": \"1\"}, \"ErrorDetails\": {\"ErrorInfo\": {\"ErrorSrc\": \"ESB\", \"ErrorCode\": \"ESB000200\", \"ErrorLongDesc\": \"Technical error\", \"ErrorShortDesc\": \"Technical error\", \"HostErrorCode\": \"\", \"HostErrorDesc\": \"\", \"ErrorType\": \"T\"}}}}\n"
        + "}\n";

    static Map<String, Object> headers(Map<String, Object> in) throws Exception {
        if (in.containsKey("text")) {
            String t = str(in, "text");
            Map<String, Object> m = asMap(AceGenerator.Json.parse(t));
            for (String k : Arrays.asList("request", "response", "error")) if (!(m.get(k) instanceof Map)) throw new IllegalArgumentException("The header templates need request, response and error objects.");
            Files.write(headersFile(), t.getBytes(StandardCharsets.UTF_8));
            return AceGenerator.map("ok", true, "text", t);
        }
        return AceGenerator.map("text", Files.exists(headersFile()) ? new String(Files.readAllBytes(headersFile()), StandardCharsets.UTF_8) : DEFAULT_HEADERS);
    }

    static Map<String, Object> headerTemplates() throws Exception {
        String t = Files.exists(headersFile()) ? new String(Files.readAllBytes(headersFile()), StandardCharsets.UTF_8) : DEFAULT_HEADERS;
        return asMap(AceGenerator.Json.parse(t));
    }

    // =====================================================================
    // API: generate the next version
    // =====================================================================

    static Map<String, Object> generate(Map<String, Object> in) throws Exception {
        Path src = pathOf(in);
        Spec s = new Spec(src);
        List<String> log = new ArrayList<>(), warn = new ArrayList<>();
        String version = str(in, "version").trim();
        if (version.isEmpty()) version = s.nextVersion();
        if (version.isEmpty()) throw new IllegalArgumentException("Type the new version.");
        String by = str(in, "updatedBy").trim();
        if (by.isEmpty()) throw new IllegalArgumentException("Enter 'Updated by'.");
        List<Map<String, Object>> svcs = new ArrayList<>();
        for (Object o : asList(in.get("services"))) {
            Map<String, Object> m = asMap(o);
            if (!str(m, "name").trim().isEmpty()) svcs.add(m);
        }
        if (svcs.isEmpty()) throw new IllegalArgumentException("Add at least one service.");
        Set<String> seenSvc = new HashSet<>();
        for (Map<String, Object> m : svcs) {
            if (!seenSvc.add(norm(str(m, "name")))) throw new IllegalArgumentException(str(m, "name") + " is listed twice.");
            for (String side : Arrays.asList("request", "response")) {
                Map<String, Object> t = asMap(m.get(side));
                List<String> dups = duplicates(asList(t.get("rows")));
                if (!dups.isEmpty()) throw new IllegalArgumentException(str(m, "name") + " " + side + ": duplicate field(s) " + dups + ". A JSON message cannot have the same field twice.");
            }
        }
        for (Map<String, Object> m : svcs) {
            boolean isNew = !str(m, "mode").equals("update");
            String n = str(m, "name").trim();
            if (isNew && str(m, "apiDesc").trim().isEmpty()) throw new IllegalArgumentException("Give the API description for the new service " + n + ".");
            if (isNew && s.headingOf(n) != null) throw new IllegalArgumentException(n + " is already in the document. Choose Update for it.");
            if (!isNew && s.headingOf(n) == null) throw new IllegalArgumentException("No section for " + n + " in the document. Choose New for it.");
            if (str(m, "change").trim().isEmpty()) throw new IllegalArgumentException("Give the change description for " + n + ".");
        }

        Path outDir = str(in, "outputDir").trim().isEmpty() ? src.getParent() : Paths.get(str(in, "outputDir").trim());
        Files.createDirectories(outDir);
        String outName = s.prefix.isEmpty() ? src.getFileName().toString().replaceAll("(?i)\\.docx$", "") + "_v" + version + ".docx" : s.prefix + version + s.ext;
        Path out = outDir.resolve(outName);
        if (Files.exists(out) && !AceGenerator.bool(in, "overwrite")) throw new IllegalArgumentException(out + " already exists. Tick Overwrite to replace it.");

        List<String> vChecks = versionChecks(s, version);
        // section numbers: existing from the history, new ones after the highest
        int[] max = s.maxSection();
        List<String> sectionNos = new ArrayList<>();
        for (Map<String, Object> m : svcs) {
            String given = str(m, "section").trim();
            if (!str(m, "mode").equals("update")) {
                if (!given.isEmpty()) sectionNos.add(given);
                else if (max == null) { sectionNos.add(""); warn.add("No section numbers in the version history, so Affected Sections for " + str(m, "name") + " is empty."); }
                else { max = new int[]{max[0], max[1] + 1}; sectionNos.add(max[0] + "." + max[1]); }
            } else sectionNos.add(given.isEmpty() ? s.sectionOf(str(m, "name").trim()) : given);
        }

        // 1. version history row
        if (s.history == null) warn.add("No version history table found: the history row was not added.");
        else {
            List<Element> rows = kids(s.history, "tr");
            Element nr = (Element) rows.get(rows.size() - 1).cloneNode(true);
            clean(nr);
            List<Element> cells = kids(nr, "tc");
            int[] ci = columns(s.history, cfgList("spec.history.cols"));
            List<String> names = new ArrayList<>(), reasons = new ArrayList<>();
            for (Map<String, Object> m : svcs) {
                names.add(str(m, "name").trim());
                reasons.add(svcs.size() == 1 ? str(m, "change").trim() : str(m, "name").trim() + ": " + str(m, "change").trim());
            }
            List<String> secs = new ArrayList<>();
            for (String x : sectionNos) if (!x.isEmpty()) secs.add(x);
            String date = new SimpleDateFormat(cfg("spec.date.format"), Locale.ENGLISH).format(new Date());
            String[] values = {version, date, String.join("\n", names), String.join("\n", reasons), String.join(", ", secs), by};
            for (int k = 0; k < ci.length; k++) if (ci[k] >= 0 && ci[k] < cells.size()) setCellText(cells.get(ci[k]), values[k]);
            s.history.insertBefore(nr, null);
            log.add("Version history: added " + version + ", " + date + ", " + String.join(" / ", names) + ", sections " + String.join(", ", secs) + ", by " + by + ".");
        }

        // 2. API list: one row per new service
        Map<String, Object> hdr = headerTemplates();
        Element lastHeading = s.sections.isEmpty() ? null : (Element) s.sections.get(s.sections.size() - 1).get("el");
        List<Element> insertAfter = lastHeading == null ? null : s.block(lastHeading);
        List<Map<String, Object>> samplesOut = new ArrayList<>();
        for (int i = 0; i < svcs.size(); i++) {
            Map<String, Object> m = svcs.get(i);
            String name = str(m, "name").trim();
            if (str(m, "mode").equals("update")) continue;
            if (s.apiList == null) warn.add("No API list table found: " + name + " was not added to it.");
            else {
                List<Element> rows = kids(s.apiList, "tr");
                int maxNo = 0;
                int[] ac = columns(s.apiList, cfgList("spec.apilist.cols"));
                for (int r = 1; r < rows.size(); r++) {
                    List<Element> c = kids(rows.get(r), "tc");
                    if (ac[0] >= 0 && ac[0] < c.size()) { Matcher mm = Pattern.compile("\\d+").matcher(cellText(c.get(ac[0]))); if (mm.find()) maxNo = Math.max(maxNo, Integer.parseInt(mm.group())); }
                }
                Element nr = (Element) rows.get(rows.size() - 1).cloneNode(true);
                clean(nr);
                List<Element> c = kids(nr, "tc");
                String[] v = {String.valueOf(maxNo + 1), name, str(m, "apiDesc").trim()};
                for (int k = 0; k < 3; k++) if (ac[k] >= 0 && ac[k] < c.size()) setCellText(c.get(ac[k]), v[k]);
                s.apiList.insertBefore(nr, null);
                log.add("API list: added " + (maxNo + 1) + ". " + name + ".");
            }
        }

        // 3. sections: update existing, add new ones after the last service section
        for (int i = 0; i < svcs.size(); i++) {
            Map<String, Object> m = svcs.get(i);
            String name = str(m, "name").trim();
            Map<String, Object> reqT = asMap(m.get("request")), resT = asMap(m.get("response"));
            if (str(m, "mode").equals("update")) {
                List<Element> block = s.block(s.headingOf(name));
                Element[] t = s.structureTables(block);
                if (reqT.containsKey("rows") && t[0] != null) { writeTable(t[0], asList(reqT.get("rows"))); log.add(name + ": request table updated (" + countFields(reqT) + " fields)."); }
                if (resT.containsKey("rows") && t[1] != null) { writeTable(t[1], asList(resT.get("rows"))); log.add(name + ": response table updated (" + countFields(resT) + " fields)."); }
                List<Element> runs = objectRuns(block);
                String[] att = runs.isEmpty() ? null : readAttachment(s.d, runs.get(0));
                String old = !str(m, "samplesText").trim().isEmpty() ? str(m, "samplesText") : att == null ? "" : att[1];
                if (!old.trim().isEmpty()) {
                    String upd = updateSamples(old, name, reqT, resT, warn);
                    samplesOut.add(AceGenerator.map("service", name, "text", upd));
                    if (att != null) {
                        writeAttachment(s.d, runs.get(0), att[0], upd, false);
                        log.add(name + ": attachment " + att[0] + " updated.");
                    } else warn.add(name + ": no attachment found in its section, so the updated samples are only in the samples file. Attach it in Word.");
                    if (runs.size() > 1) warn.add(name + ": the section has " + runs.size() + " attachments; only the first one was updated.");
                } else warn.add(name + ": no samples attachment could be read from its section and none was pasted, so the sample messages were not updated.");
            } else {
                if (insertAfter == null) { warn.add("No service section to copy, so the section for " + name + " was not created."); continue; }
                Element pattern = insertAfter.get(0);
                String oldName = "";
                for (Map<String, Object> sec : s.sections) if (sec.get("el") == pattern) oldName = (String) sec.get("name");
                List<Element> copy = new ArrayList<>();
                for (Element e : insertAfter) { Element c = (Element) e.cloneNode(true); clean(c); copy.add(c); }
                newSection(s, copy, oldName, name, sectionNos.get(i), reqT, resT, log, warn);
                String smp = newSamples(name, str(m, "provider").trim().isEmpty() ? str(in, "provider").trim() : str(m, "provider").trim(), reqT, resT, hdr);
                newAttachment(s, copy, oldName, name, smp, log, warn);
                if (copy.size() > 80) warn.add(name + ": the copied section of " + oldName + " is long (" + copy.size() + " paragraphs and tables). Check in Word that it ends where the service ends.");
                Node ref = insertAfter.get(insertAfter.size() - 1).getNextSibling();
                for (Element c : copy) s.d.body.insertBefore(c, ref);
                insertAfter = copy;
                samplesOut.add(AceGenerator.map("service", name, "text", smp));
                log.add(name + ": new section " + sectionNos.get(i) + " added after " + oldName + ".");
            }
        }

        Map<String, String> smpBy = new HashMap<>();
        for (Map<String, Object> so : samplesOut) smpBy.put(str(so, "service"), str(so, "text"));
        List<String> checkList = new ArrayList<>(vChecks);
        checkList.addAll(checks(s, version, svcs, smpBy));
        s.d.updateFieldsOnOpen();
        log.add("The table of contents and page numbers are updated by Word when the file is opened.");
        List<Object> summary = new ArrayList<>();
        for (Map<String, Object> m : svcs) summary.add(AceGenerator.map("service", str(m, "name"), "mode", str(m, "mode").equals("update") ? "Update" : "New",
            "request", changes(asMap(m.get("request"))), "response", changes(asMap(m.get("response")))));
        String date = new SimpleDateFormat(cfg("spec.date.format"), Locale.ENGLISH).format(new Date());
        String note = releaseNote(outName, version, date, by, svcs, sectionNos, summary);
        if (AceGenerator.bool(in, "dryRun")) {
            return AceGenerator.map("ok", true, "dryRun", true, "file", out.toString(), "log", log, "warnings", warn, "checks", checkList,
                "samples", samplesOut, "summary", summary, "releaseNote", note);
        }
        s.d.save(out);
        log.add("Saved " + out);
        warn.addAll(readBack(out, version, svcs, sectionNos));
        List<Object> files = new ArrayList<>();
        files.add(out.toString());
        for (Map<String, Object> so : samplesOut) {
            Path p = outDir.resolve(str(so, "service").replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_|_$", "") + "_samples_v" + version + ".txt");
            Files.write(p, str(so, "text").getBytes(StandardCharsets.UTF_8));
            files.add(p.toString());
            log.add("Copy of the samples of " + str(so, "service") + ": " + p.getFileName() + ".");
        }
        // request messages for testing after deployment
        Path tm = outDir.resolve("test-messages");
        for (Map<String, Object> so : samplesOut) {
            String t = str(so, "text");
            for (int[] b : jsonBlocks(t)) {
                String block = t.substring(b[0], b[1]);
                Object o;
                try { o = AceGenerator.Json.parse(block); } catch (Exception e) { continue; }
                if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1 || !((Map<?, ?>) o).keySet().iterator().next().toString().toLowerCase().endsWith("req")) continue;
                Files.createDirectories(tm);
                Path p = tm.resolve(sampleBase(str(so, "service")) + "_request_v" + version + ".json");
                Files.write(p, AceGenerator.Json.write(o).getBytes(StandardCharsets.UTF_8));
                files.add(p.toString());
                break;
            }
        }
        return AceGenerator.map("ok", true, "file", out.toString(), "files", files, "log", log, "warnings", warn, "checks", checkList, "samples", samplesOut,
            "summary", summary, "releaseNote", note);
    }

    /** Opens the saved file again and confirms that what was written can be found and read. */
    static List<String> readBack(Path out, String version, List<Map<String, Object>> svcs, List<String> sectionNos) {
        List<String> w = new ArrayList<>();
        try {
            Spec r = new Spec(out);
            List<String[]> h = r.historyRows();
            if (h.isEmpty() || !h.get(h.size() - 1)[0].trim().equals(version)) w.add("Read-back: the last version history row is not " + version + ".");
            for (Map<String, Object> m : svcs) {
                String name = str(m, "name").trim();
                Element hd = r.headingOf(name);
                if (hd == null) { w.add("Read-back: no section for " + name + "."); continue; }
                List<Element> block = r.block(hd);
                Element[] t = r.structureTables(block);
                for (int k = 0; k < 2; k++) {
                    Map<String, Object> tb = asMap(m.get(k == 0 ? "request" : "response"));
                    if (!tb.containsKey("rows")) continue;
                    if (t[k] == null) { w.add("Read-back: " + name + " has no " + (k == 0 ? "request" : "response") + " table."); continue; }
                    int want = countFields(tb), got = countFields(readTable(t[k]));
                    if (want != got) w.add("Read-back: " + name + " " + (k == 0 ? "request" : "response") + " table has " + got + " fields, expected " + want + ".");
                }
                List<Element> runs = objectRuns(block);
                if (!runs.isEmpty() && readAttachment(r.d, runs.get(0)) == null) w.add("Read-back: the samples attachment of " + name + " cannot be read.");
            }
            if (w.isEmpty()) w.add("Read-back check passed: the new file was opened again and everything written was found.");
            else w.add(0, "Read-back check found problems; check the file in Word:");
        } catch (Exception e) { w.add("Read-back: the new file could not be opened again (" + e.getMessage() + ")."); }
        return w;
    }

    /** Short text for the release ticket or email; it is not added to the document. */
    @SuppressWarnings("unchecked")
    static String releaseNote(String file, String version, String date, String by, List<Map<String, Object>> svcs, List<String> secs, List<Object> summary) {
        StringBuilder b = new StringBuilder();
        b.append(file).append(" - version ").append(version).append(", ").append(date).append(", updated by ").append(by).append("\n");
        for (int i = 0; i < svcs.size(); i++) {
            Map<String, Object> m = svcs.get(i);
            b.append("\n").append(str(m, "name").trim()).append(" (").append(str(m, "mode").equals("update") ? "update" : "new service")
                .append(secs.get(i).isEmpty() ? "" : ", section " + secs.get(i)).append("): ").append(str(m, "change").trim()).append("\n");
            Map<String, Object> sm = asMap(summary.get(i));
            for (String side : Arrays.asList("request", "response"))
                for (Object c : asList(sm.get(side))) b.append("  - ").append(side).append(": ").append(c).append("\n");
        }
        return b.toString();
    }

    /** Field names used more than once in a table. */
    static List<String> duplicates(List<Object> rows) {
        Set<String> seen = new HashSet<>();
        Set<String> dup = new LinkedHashSet<>();
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if ("group".equals(str(r, "kind"))) continue;
            String n = fieldName(asList(r.get("cells"))).replace('.', '/');
            if (n.isEmpty()) continue;
            if (!seen.add(n.toLowerCase())) dup.add(n);
        }
        return new ArrayList<>(dup);
    }

    /** Field-level changes of a table, for the summary on screen. */
    static List<Object> changes(Map<String, Object> t) {
        List<Object> out = new ArrayList<>();
        List<Object> rows = asList(t.get("rows")), orig = asList(t.get("origRows"));
        Map<String, Map<String, Object>> byOrig = new HashMap<>();
        for (Object o : orig) { Map<String, Object> r = asMap(o); byOrig.put(String.valueOf(r.get("orig")), r); }
        Set<String> kept = new HashSet<>();
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if ("group".equals(str(r, "kind"))) continue;
            String name = fieldName(asList(r.get("cells")));
            Map<String, Object> was = r.get("orig") == null ? null : byOrig.get(String.valueOf(r.get("orig")));
            if (was == null) { out.add("Added " + name); continue; }
            kept.add(String.valueOf(r.get("orig")));
            String wasName = fieldName(asList(was.get("cells")));
            if (!wasName.equals(name)) out.add("Renamed " + wasName + " to " + name);
            else if (!String.valueOf(was.get("cells")).equals(String.valueOf(r.get("cells")))) out.add("Changed " + name);
        }
        for (Map.Entry<String, Map<String, Object>> e : byOrig.entrySet())
            if (!kept.contains(e.getKey()) && !"group".equals(str(e.getValue(), "kind"))) out.add("Deleted " + fieldName(asList(e.getValue().get("cells"))));
        return out;
    }

    // =====================================================================
    // Index of a document: for search, description fill, compare and health check
    // =====================================================================

    static final Map<String, Object[]> INDEX_CACHE = new HashMap<>();

    /** Everything searchable in a specification; cached until the file changes. */
    static synchronized Map<String, Object> index(Path f) throws Exception {
        String key = f.toAbsolutePath().toString();
        long mod = Files.getLastModifiedTime(f).toMillis();
        Object[] c = INDEX_CACHE.get(key);
        if (c != null && (long) c[0] == mod) return asMap(c[1]);
        Spec s = new Spec(f);
        Map<String, String> apiDesc = new HashMap<>();
        if (s.apiList != null) {
            int[] ac = columns(s.apiList, cfgList("spec.apilist.cols"));
            List<Element> rows = kids(s.apiList, "tr");
            for (int r = 1; r < rows.size(); r++) {
                List<Element> cells = kids(rows.get(r), "tc");
                if (ac[1] >= 0 && ac[1] < cells.size() && ac[2] >= 0 && ac[2] < cells.size()) apiDesc.put(norm(cellText(cells.get(ac[1]))), cellText(cells.get(ac[2])));
            }
        }
        List<Object> services = new ArrayList<>(), fields = new ArrayList<>();
        Pattern url = Pattern.compile("https?://\\S+");
        for (Map<String, Object> sec : s.sections) {
            String name = (String) sec.get("name");
            List<Element> block = s.block((Element) sec.get("el"));
            String u = "";
            for (Element e : block) { if (!is(e, "p")) continue; Matcher m = url.matcher(text(e)); if (m.find()) { u = m.group(); break; } }
            Element[] t = s.structureTables(block);
            Map<String, Object> req = t[0] == null ? null : readTable(t[0]), res = t[1] == null ? null : readTable(t[1]);
            List<Element> runs = objectRuns(block);
            String[] att = runs.isEmpty() ? null : readAttachment(s.d, runs.get(0));
            services.add(AceGenerator.map("name", name, "section", s.sectionOf(name), "apiDesc", apiDesc.getOrDefault(norm(name), ""), "url", u,
                "request", req, "response", res, "attachment", att == null ? (runs.isEmpty() ? "" : "(not readable)") : att[0], "attachments", runs.size(),
                "samples", att == null ? "" : att[1]));
            for (Object[] side : new Object[][]{{"Request", req}, {"Response", res}}) {
                if (side[1] == null) continue;
                Map<String, Object> tb = asMap(side[1]);
                List<Object> cols = asList(tb.get("cols"));
                for (Object o : asList(tb.get("rows"))) {
                    Map<String, Object> r = asMap(o);
                    if ("group".equals(str(r, "kind"))) continue;
                    Map<String, String> v = cellsByRole(cols, asList(r.get("cells")));
                    fields.add(AceGenerator.map("service", name, "side", side[0], "name", v.get("name"), "desc", v.get("desc"), "req", v.get("req"),
                        "type", v.get("type"), "size", v.get("size"), "remarks", v.get("remarks")));
                }
            }
        }
        List<Object> hist = new ArrayList<>();
        for (String[] r : s.historyRows()) hist.add(Arrays.asList((Object[]) r));
        Map<String, Object> out = AceGenerator.map("file", key, "version", s.version, "services", services, "fields", fields, "history", hist);
        INDEX_CACHE.put(key, new Object[]{mod, out});
        return out;
    }

    /** Cell values by meaning (name, desc, req, type, size, remarks), using the table's header texts. */
    static Map<String, String> cellsByRole(List<Object> cols, List<Object> cells) {
        Map<String, String> v = new HashMap<>();
        for (String k : Arrays.asList("name", "desc", "req", "type", "size", "remarks")) v.put(k, "");
        for (int c = 0; c < cols.size() && c < cells.size(); c++) {
            String h = norm(String.valueOf(cols.get(c))), x = String.valueOf(cells.get(c));
            if (h.contains("fieldname") || h.contains("fieldpath") || h.equals("field")) v.put("name", x);
            else if (h.contains("description")) v.put("desc", x);
            else if (h.contains("required") || h.contains("mandatory")) v.put("req", x);
            else if (h.contains("datatype") || h.equals("type")) v.put("type", x);
            else if (h.contains("size") || h.contains("length")) v.put("size", x);
            else if (h.contains("remark")) v.put("remarks", x);
        }
        if (v.get("name").isEmpty()) v.put("name", fieldName(cells));
        return v;
    }

    /** Differences between two versions of a specification, per service and field. */
    static Map<String, Object> compare(Map<String, Object> in) throws Exception {
        Map<String, Object> a = index(pathOf(AceGenerator.map("file", str(in, "fileA")))), b = index(pathOf(AceGenerator.map("file", str(in, "fileB"))));
        Map<String, Map<String, Object>> sa = new LinkedHashMap<>(), sb = new LinkedHashMap<>();
        for (Object o : asList(a.get("services"))) sa.put(norm(str(asMap(o), "name")), asMap(o));
        for (Object o : asList(b.get("services"))) sb.put(norm(str(asMap(o), "name")), asMap(o));
        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : sb.entrySet()) {
            Map<String, Object> nb = e.getValue(), na = sa.get(e.getKey());
            if (na == null) { out.add(AceGenerator.map("service", nb.get("name"), "change", "Added", "items", new ArrayList<>())); continue; }
            List<Object> items = new ArrayList<>();
            if (!str(na, "url").equals(str(nb, "url"))) items.add("API URL: " + str(na, "url") + " -> " + str(nb, "url"));
            if (!str(na, "apiDesc").equals(str(nb, "apiDesc"))) items.add("API description changed");
            for (String side : Arrays.asList("request", "response")) items.addAll(fieldDiff(side, asMap(na.get(side)), asMap(nb.get(side))));
            if (!str(na, "samples").equals(str(nb, "samples"))) items.add("Samples attachment changed");
            if (!items.isEmpty()) out.add(AceGenerator.map("service", nb.get("name"), "change", "Changed", "items", items));
        }
        for (Map.Entry<String, Map<String, Object>> e : sa.entrySet())
            if (!sb.containsKey(e.getKey())) out.add(AceGenerator.map("service", e.getValue().get("name"), "change", "Removed", "items", new ArrayList<>()));
        List<Object> ha = asList(a.get("history")), hb = asList(b.get("history"));
        List<Object> newHist = hb.size() > ha.size() ? new ArrayList<>(hb.subList(ha.size(), hb.size())) : new ArrayList<>();
        return AceGenerator.map("versionA", a.get("version"), "versionB", b.get("version"), "services", out, "history", newHist);
    }

    static List<Object> fieldDiff(String side, Map<String, Object> ta, Map<String, Object> tb) {
        List<Object> items = new ArrayList<>();
        Map<String, Map<String, String>> fa = new LinkedHashMap<>(), fb = new LinkedHashMap<>();
        for (Object o : asList(ta.get("rows"))) { Map<String, Object> r = asMap(o); if (!"group".equals(str(r, "kind"))) { Map<String, String> v = cellsByRole(asList(ta.get("cols")), asList(r.get("cells"))); fa.put(v.get("name"), v); } }
        for (Object o : asList(tb.get("rows"))) { Map<String, Object> r = asMap(o); if (!"group".equals(str(r, "kind"))) { Map<String, String> v = cellsByRole(asList(tb.get("cols")), asList(r.get("cells"))); fb.put(v.get("name"), v); } }
        for (String n : fb.keySet()) {
            if (!fa.containsKey(n)) { items.add(side + ": added " + n); continue; }
            List<String> ch = new ArrayList<>();
            for (String k : Arrays.asList("desc", "req", "type", "size", "remarks"))
                if (!fa.get(n).get(k).equals(fb.get(n).get(k))) ch.add(k + " '" + fa.get(n).get(k) + "' -> '" + fb.get(n).get(k) + "'");
            if (!ch.isEmpty()) items.add(side + ": " + n + ": " + String.join(", ", ch));
        }
        for (String n : fa.keySet()) if (!fb.containsKey(n)) items.add(side + ": removed " + n);
        return items;
    }

    /** Document health check: what the generator can find and read in a specification. */
    static Map<String, Object> health(Map<String, Object> in) throws Exception {
        Path f = pathOf(in);
        Spec s = new Spec(f);
        Map<String, Object> ix = index(f);
        List<Object> ok = new ArrayList<>(), bad = new ArrayList<>();
        (s.version.isEmpty() ? bad : ok).add(s.version.isEmpty() ? "No version in the file name (…_v2.7.docx)." : "Version " + s.version + " from the file name.");
        (s.history == null ? bad : ok).add(s.history == null ? "Version history table not found." : "Version history: " + s.historyRows().size() + " rows.");
        if (s.history != null && !s.version.isEmpty()) {
            List<String[]> h = s.historyRows();
            String last = h.isEmpty() ? "" : h.get(h.size() - 1)[0].trim();
            if (!last.equals(s.version)) bad.add("The last version history row is " + last + " but the file name says " + s.version + ".");
        }
        (s.apiList == null ? bad : ok).add(s.apiList == null ? "API list table not found." : "API list table found.");
        ok.add(s.sections.size() + " service sections.");
        for (Object o : asList(ix.get("services"))) {
            Map<String, Object> sv = asMap(o);
            String n = str(sv, "name");
            if (sv.get("request") == null) bad.add(n + ": no request table.");
            if (sv.get("response") == null) bad.add(n + ": no response table.");
            if (str(sv, "attachment").isEmpty()) bad.add(n + ": no samples attachment.");
            else if (str(sv, "attachment").startsWith("(")) bad.add(n + ": the samples attachment cannot be read.");
            if (str(sv, "section").isEmpty()) bad.add(n + ": no section number in the version history.");
            for (String side : Arrays.asList("request", "response")) {
                List<String> d = sv.get(side) == null ? new ArrayList<>() : duplicates(asList(asMap(sv.get(side)).get("rows")));
                if (!d.isEmpty()) bad.add(n + " " + side + ": duplicate fields " + d + ".");
            }
        }
        return AceGenerator.map("ok", ok, "issues", bad);
    }

    /** Checks before writing: fields, sample values, samples against tables, version. Returns warnings. */
    static List<String> versionChecks(Spec s, String version) {
        List<String> w = new ArrayList<>();
        for (String[] r : s.historyRows()) if (r[0].trim().equals(version)) w.add("Version " + version + " is already in the version history.");
        if (!s.version.isEmpty() && compareVersions(version, s.version) <= 0) w.add("The new version " + version + " is not higher than the file's version " + s.version + ".");
        List<String[]> h = s.historyRows();
        if (!h.isEmpty() && !s.version.isEmpty() && !h.get(h.size() - 1)[0].trim().equals(s.version))
            w.add("The last version history row is " + h.get(h.size() - 1)[0].trim() + " but the file name says " + s.version + ".");
        return w;
    }

    static List<String> checks(Spec s, String version, List<Map<String, Object>> svcs, Map<String, String> samplesBySvc) {
        List<String> w = new ArrayList<>();
        for (Map<String, Object> m : svcs) {
            String name = str(m, "name").trim(), base = sampleBase(name);
            for (String side : Arrays.asList("request", "response")) {
                Map<String, Object> t = asMap(m.get(side));
                if (!t.containsKey("rows")) continue;
                String root = base + (side.equals("request") ? "Req" : "Res");
                List<Object> cols = asList(t.get("cols"));
                for (Object o : asList(t.get("rows"))) {
                    Map<String, Object> r = asMap(o);
                    if ("group".equals(str(r, "kind"))) continue;
                    Map<String, String> v = cols.isEmpty() ? null : cellsByRole(cols, asList(r.get("cells")));
                    String f = v == null ? fieldName(asList(r.get("cells"))) : v.get("name");
                    String at = name + " " + side + " " + f + ": ";
                    if (!f.replace('.', '/').startsWith(root + "/")) w.add(at + "not under " + root + ".");
                    if (v == null) continue;
                    if (v.get("desc").trim().isEmpty()) w.add(at + "no description.");
                    if (!v.get("req").trim().matches("(?i)[MO]")) w.add(at + "Required is '" + v.get("req") + "' (M or O expected).");
                    if (v.get("type").trim().isEmpty()) w.add(at + "no data type.");
                    String size = v.get("size").trim();
                    if (!size.isEmpty() && !size.matches("\\d+([.,]\\d+)?")) w.add(at + "Size '" + size + "' is not a number.");
                    if (size.matches("\\d+") && str(r, "value").length() > Integer.parseInt(size)) w.add(at + "sample value '" + str(r, "value") + "' is longer than Size " + size + ".");
                }
            }
            String smp = samplesBySvc.get(name);
            if (smp != null) for (String[] side : new String[][]{{"request", "Req"}, {"response", "Res"}}) {
                Map<String, Object> t = asMap(m.get(side[0]));
                if (!t.containsKey("rows")) continue;
                Set<String> table = new TreeSet<>();
                for (String[] p : paths(asList(t.get("rows")), base + side[1])) table.add(p[0].replace("[]", ""));
                Set<String> sample = samplePaths(smp, side[1]);
                if (sample == null) continue;
                Set<String> missing = new TreeSet<>(table); missing.removeAll(sample);
                Set<String> extra = new TreeSet<>(sample); extra.removeAll(table);
                if (!missing.isEmpty()) w.add(name + " " + side[0] + " sample: missing " + missing + ".");
                if (!extra.isEmpty()) w.add(name + " " + side[0] + " sample: has fields that are not in the table " + extra + ".");
            }
        }
        return w;
    }

    static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parseInt(x[i]) : 0, q = i < y.length ? parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    static int parseInt(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; } }

    /** Field paths (without the root and headers) of the first request / success response message in a samples text. */
    @SuppressWarnings("unchecked")
    static Set<String> samplePaths(String text, String suffix) {
        for (int[] b : jsonBlocks(text)) {
            Object o;
            try { o = AceGenerator.Json.parse(text.substring(b[0], b[1])); } catch (Exception e) { continue; }
            if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1) continue;
            String root = ((Map<?, ?>) o).keySet().iterator().next().toString();
            if (!root.toLowerCase().endsWith(suffix.toLowerCase())) continue;
            Object body = ((Map<?, ?>) o).get(root);
            if (!(body instanceof Map)) continue;
            Set<String> out = new TreeSet<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) body).entrySet()) {
                if (e.getKey().toLowerCase().endsWith("header")) continue;
                leafPaths(e.getValue(), e.getKey(), out);
            }
            if (suffix.equalsIgnoreCase("Res") && out.isEmpty()) continue;
            return out;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static void leafPaths(Object v, String p, Set<String> out) {
        if (v instanceof Map) { if (((Map<?, ?>) v).isEmpty()) out.add(p); for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) leafPaths(e.getValue(), p + "/" + e.getKey(), out); }
        else if (v instanceof List) { List<Object> l = (List<Object>) v; if (l.isEmpty() || !(l.get(0) instanceof Map || l.get(0) instanceof List)) out.add(p); else for (Object x : l) leafPaths(x, p, out); }
        else out.add(p);
    }

    // =====================================================================
    // Mapping sheet (CSV) and import into the application generator
    // =====================================================================

    static final String[] CSV_COLS = {"Service", "Side", "Kind", "Field path", "Description", "Required", "Data type", "Size", "Remarks", "Sample value"};

    static String csvCell(String v) {
        v = v == null ? "" : v;
        return v.matches(".*[\",\r\n].*") || v.startsWith(" ") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean q = false;
        // Excel saves CSV with ';' in some regional settings
        String firstLine = text.split("\\r?\\n", 2)[0];
        char sep = firstLine.indexOf(';') >= 0 && firstLine.indexOf(',') < 0 ? ';' : ',';
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (q) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else if (c == '"') q = false;
                else cell.append(c);
            } else if (c == '"') q = true;
            else if (c == sep) { row.add(cell.toString()); cell.setLength(0); }
            else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString()); cell.setLength(0);
                if (!(row.size() == 1 && row.get(0).isEmpty())) rows.add(row);
                row = new ArrayList<>();
            } else cell.append(c);
        }
        row.add(cell.toString());
        if (!(row.size() == 1 && row.get(0).isEmpty())) rows.add(row);
        return rows;
    }

    /** The mapping sheet of one service: every request and response row, with its sample value. */
    static Map<String, Object> exportCsv(Map<String, Object> in) {
        String svc = str(in, "service").trim();
        StringBuilder b = new StringBuilder(String.join(",", CSV_COLS)).append("\r\n");
        for (String side : Arrays.asList("request", "response")) {
            Map<String, Object> t = asMap(in.get(side));
            List<Object> cols = asList(t.get("cols"));
            for (Object o : asList(t.get("rows"))) {
                Map<String, Object> r = asMap(o);
                List<Object> cells = asList(r.get("cells"));
                boolean g = "group".equals(str(r, "kind"));
                String[] v = new String[CSV_COLS.length];
                Arrays.fill(v, "");
                v[0] = svc; v[1] = side.equals("request") ? "Request" : "Response"; v[2] = g ? "Group" : "Field";
                if (g) v[3] = cells.isEmpty() ? "" : String.valueOf(cells.get(0));
                else {
                    for (int c = 0; c < cols.size() && c < cells.size(); c++) {
                        String h = norm(String.valueOf(cols.get(c))), x = String.valueOf(cells.get(c));
                        if (h.contains("fieldname") || h.contains("fieldpath") || h.equals("field")) v[3] = x;
                        else if (h.contains("description")) v[4] = x;
                        else if (h.contains("required") || h.contains("mandatory")) v[5] = x;
                        else if (h.contains("datatype") || h.equals("type")) v[6] = x;
                        else if (h.contains("size") || h.contains("length")) v[7] = x;
                        else if (h.contains("remark")) v[8] = x;
                    }
                    if (v[3].isEmpty()) v[3] = fieldName(cells);
                    v[9] = str(r, "value");
                }
                for (int i = 0; i < v.length; i++) b.append(i == 0 ? "" : ",").append(csvCell(v[i]));
                b.append("\r\n");
            }
        }
        List<String> dups = new ArrayList<>();
        dups.addAll(duplicates(asList(asMap(in.get("request")).get("rows"))));
        dups.addAll(duplicates(asList(asMap(in.get("response")).get("rows"))));
        if (!dups.isEmpty()) throw new IllegalArgumentException("Duplicate field(s) " + dups + ". Fix them before exporting.");
        return AceGenerator.map("csv", b.toString(), "name", svc.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_|_$", "") + "_mapping_sheet.csv");
    }

    /**
     * For the application generator: client request and response of one service, from the approved Word file
     * (its tables and attachment) or from a mapping sheet CSV.
     */
    static Map<String, Object> importSpec(Map<String, Object> in) throws Exception {
        String svc;
        List<Object> req = new ArrayList<>(), res = new ArrayList<>();
        String samples = "";
        List<String> notes = new ArrayList<>();
        if (!str(in, "csv").trim().isEmpty()) {
            List<List<String>> rows = parseCsv(str(in, "csv"));
            if (rows.isEmpty() || !norm(String.join("", rows.get(0))).contains("fieldpath")) throw new IllegalArgumentException("This is not a mapping sheet from the specification generator (no 'Field path' column).");
            List<String> h = rows.get(0);
            int[] ix = new int[CSV_COLS.length];
            for (int k = 0; k < CSV_COLS.length; k++) { ix[k] = -1; for (int c = 0; c < h.size(); c++) if (norm(h.get(c)).equals(norm(CSV_COLS[k]))) ix[k] = c; }
            svc = "";
            for (int r = 1; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                java.util.function.IntFunction<String> at = k -> ix[k] >= 0 && ix[k] < row.size() ? row.get(ix[k]).trim() : "";
                if (svc.isEmpty()) svc = at.apply(0);
                boolean group = at.apply(2).equalsIgnoreCase("group");
                List<Object> cells = new ArrayList<>();
                Map<String, Object> m;
                if (group) { cells.add(at.apply(3)); m = AceGenerator.map("kind", "group", "cells", cells); }
                else {
                    cells.add(""); cells.add(at.apply(3)); cells.add(at.apply(4)); cells.add(at.apply(5)); cells.add(at.apply(6)); cells.add(at.apply(7)); cells.add(at.apply(8));
                    m = AceGenerator.map("kind", "field", "cells", cells, "value", at.apply(9), "required", at.apply(5));
                }
                (at.apply(1).toLowerCase().startsWith("res") ? res : req).add(m);
            }
            if (svc.isEmpty()) throw new IllegalArgumentException("The mapping sheet has no service name.");
            notes.add("Read " + (req.size() + res.size()) + " rows from the mapping sheet.");
        } else {
            Spec s = new Spec(pathOf(in));
            svc = str(in, "service").trim();
            Element h = s.headingOf(svc);
            if (h == null) throw new IllegalArgumentException("No section for " + svc + " in the document.");
            List<Element> block = s.block(h);
            Element[] t = s.structureTables(block);
            if (t[0] != null) for (Object o : asList(readTable(t[0]).get("rows"))) req.add(withRequired(asMap(o), headerCells(t[0])));
            if (t[1] != null) for (Object o : asList(readTable(t[1]).get("rows"))) res.add(withRequired(asMap(o), headerCells(t[1])));
            List<Element> runs = objectRuns(block);
            String[] att = runs.isEmpty() ? null : readAttachment(s.d, runs.get(0));
            if (att != null) { samples = att[1]; notes.add("Samples read from the attachment " + att[0] + "."); }
            else notes.add("No samples attachment could be read, so the samples were built from the tables with the sample header templates.");
        }
        if (!duplicates(req).isEmpty() || !duplicates(res).isEmpty()) throw new IllegalArgumentException("Duplicate field(s) " + duplicates(req) + duplicates(res) + " in " + svc + ".");
        String base = sampleBase(svc);
        String clientReq = "", clientRes = "";
        for (int[] b : jsonBlocks(samples)) {
            Object o;
            try { o = AceGenerator.Json.parse(samples.substring(b[0], b[1])); } catch (Exception e) { continue; }
            if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1) continue;
            String root = ((Map<?, ?>) o).keySet().iterator().next().toString();
            Object body = ((Map<?, ?>) o).get(root);
            boolean fields = false;
            if (body instanceof Map) for (Object k : ((Map<?, ?>) body).keySet()) if (!k.toString().toLowerCase().endsWith("header")) fields = true;
            if (clientReq.isEmpty() && root.toLowerCase().endsWith("req")) clientReq = AceGenerator.Json.write(o);
            else if (clientRes.isEmpty() && root.toLowerCase().endsWith("res") && fields) clientRes = AceGenerator.Json.write(o);
        }
        if (clientReq.isEmpty() || clientRes.isEmpty()) {
            String built = newSamples(svc, str(in, "provider"), AceGenerator.map("rows", req), AceGenerator.map("rows", res), headerTemplates());
            List<int[]> bl = jsonBlocks(built);
            if (clientReq.isEmpty()) clientReq = built.substring(bl.get(0)[0], bl.get(0)[1]);
            if (clientRes.isEmpty()) clientRes = built.substring(bl.get(1)[0], bl.get(1)[1]);
        }
        List<Object> mandatory = new ArrayList<>();
        for (String[] p : paths(req, base + "Req")) {
            for (Object o : req) {
                Map<String, Object> r = asMap(o);
                if (!"group".equals(str(r, "kind")) && fieldName(asList(r.get("cells"))).replace('.', '/').endsWith(p[0].replace("[]", "")) && str(r, "required").trim().equalsIgnoreCase("M")) { mandatory.add(p[0]); break; }
            }
        }
        List<Object> reqFields = new ArrayList<>(), resFields = new ArrayList<>();
        for (String[] p : paths(req, base + "Req")) reqFields.add(p[0]);
        for (String[] p : paths(res, base + "Res")) resFields.add(p[0]);
        return AceGenerator.map("service", base, "clientReq", clientReq, "clientRes", clientRes, "mandatory", mandatory, "reqFields", reqFields, "resFields", resFields,
            "requestFields", countFields(AceGenerator.map("rows", req)), "responseFields", countFields(AceGenerator.map("rows", res)), "notes", notes);
    }

    /** Adds the Required value of a table row (read by column header). */
    static Map<String, Object> withRequired(Map<String, Object> r, List<Object> cols) {
        List<Object> cells = asList(r.get("cells"));
        for (int c = 0; c < cols.size() && c < cells.size(); c++) {
            String h = norm(String.valueOf(cols.get(c)));
            if (h.contains("required") || h.contains("mandatory")) r.put("required", String.valueOf(cells.get(c)));
        }
        return r;
    }

    static int countFields(Map<String, Object> t) {
        int n = 0;
        for (Object o : asList(t.get("rows"))) if (!"group".equals(str(asMap(o), "kind"))) n++;
        return n;
    }

    /** Removes what must stay unique in a Word document from copied XML: bookmarks, comment marks, paragraph ids. */
    static void clean(Element e) {
        for (String tag : Arrays.asList("bookmarkStart", "bookmarkEnd", "commentRangeStart", "commentRangeEnd", "commentReference", "proofErr"))
            for (Element x : all(e, tag)) x.getParentNode().removeChild(x);
        stripIds(e);
    }

    static void stripIds(Element e) {
        NamedNodeMap a = e.getAttributes();
        for (int i = a.getLength() - 1; i >= 0; i--) {
            Attr at = (Attr) a.item(i);
            if ("paraId".equals(at.getLocalName()) || "textId".equals(at.getLocalName())) e.removeAttributeNode(at);
        }
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element) stripIds((Element) n);
    }

    /** Fills a copied section for a new service: heading, URL, both tables, and a mark where the samples go. */
    static void newSection(Spec s, List<Element> copy, String oldName, String name, String sectionNo, Map<String, Object> reqT, Map<String, Object> resT, List<String> log, List<String> warn) {
        Element heading = copy.get(0);
        if (!replaceInParagraph(heading, oldName, name)) warn.add(name + ": could not set the heading text; check it in Word.");
        Matcher typed = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)+)").matcher(text(heading));
        if (typed.find() && !sectionNo.isEmpty()) replaceInParagraph(heading, typed.group(1), sectionNo);
        // service name in plain paragraphs (not inside the tables that are rebuilt)
        for (Element e : copy) if (is(e, "p") && e != heading) replaceInParagraph(e, oldName, name);
        // API URL: only the last part changes, to the service name in lower case
        Pattern url = Pattern.compile("https?://[^\\s\"<>]*<[^>]*>[^\\s\"]*|https?://\\S+");
        boolean urlDone = false;
        for (Element e : copy) {
            if (urlDone || !is(e, "p")) continue;
            String t = text(e);
            Matcher mm = url.matcher(t);
            if (!mm.find()) continue;
            String oldUrl = mm.group();
            String newUrl = oldUrl.replaceAll("/[^/]*$", "/" + name.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", "").toLowerCase());
            replaceInParagraph(e, oldUrl, newUrl);
            for (Element h : all(e, "hyperlink")) {
                String rid = h.getAttributeNS(R, "id");
                if (!rid.isEmpty() && s.d.rels != null) h.setAttributeNS(R, "r:id", s.d.addLink(newUrl));
            }
            log.add(name + ": API URL " + newUrl);
            urlDone = true;
        }
        if (!urlDone) warn.add(name + ": no API URL found in the copied section.");
        Element[] t = s.structureTables(copy);
        if (t[0] != null) writeTable(t[0], asList(reqT.get("rows"))); else warn.add(name + ": no request table in the copied section.");
        if (t[1] != null) writeTable(t[1], asList(resT.get("rows"))); else warn.add(name + ": no response table in the copied section.");
        int otherTables = 0;
        for (Element e : copy) if (is(e, "tbl") && e != t[0] && e != t[1]) otherTables++;
        if (otherTables > 0) warn.add(name + ": " + otherTables + " other table(s) were copied from " + oldName + " unchanged. Check them in Word.");
    }

    /** The copied section gets the new service's samples as its attachment, in place of the copied one. */
    static void newAttachment(Spec s, List<Element> copy, String oldName, String name, String samples, List<String> log, List<String> warn) throws Exception {
        List<Element> runs = objectRuns(copy);
        String oldBase = sampleBase(oldName), base = sampleBase(name);
        if (runs.isEmpty()) {
            Element p = s.d.doc.createElementNS(W, "w:p");
            Element r = s.d.doc.createElementNS(W, "w:r");
            Element tt = s.d.doc.createElementNS(W, "w:t");
            tt.setTextContent("[Attach the " + name + " samples file here: Insert > Object > Create from File, Display as icon]");
            r.appendChild(tt);
            p.appendChild(r);
            copy.add(p);
            warn.add(name + ": the section of " + oldName + " has no attachment to copy, so a marked line was added at the end of the section. Attach the samples file there.");
            return;
        }
        String[] old = readAttachment(s.d, runs.get(0));
        String label = old == null ? base + "_samples.txt" : old[0].contains(oldBase) ? old[0].replace(oldBase, base) : old[0];
        writeAttachment(s.d, runs.get(0), label, samples, true);
        for (int i = 1; i < runs.size(); i++) runs.get(i).getParentNode().removeChild(runs.get(i));
        if (runs.size() > 1) warn.add(name + ": the section of " + oldName + " had " + runs.size() + " attachments; the new section has one, with all sample messages.");
        log.add(name + ": samples attached as " + label + ".");
    }

    static String sampleBase(String svc) { return svc.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", ""); }

    /** Writes the rows to a fields table: kept rows keep their formatting, new rows copy a row of the same kind. */
    static void writeTable(Element tbl, List<Object> rows) {
        List<Element> trs = kids(tbl, "tr");
        Element header = trs.get(0);
        int cols = kids(header, "tc").size();
        Element fieldT = null, groupT = null;
        for (int i = 1; i < trs.size(); i++) {
            int n = kids(trs.get(i), "tc").size();
            boolean g = n == 1 || (n < cols && n <= 2);
            if (g && groupT == null) groupT = trs.get(i);
            if (!g && fieldT == null) fieldT = trs.get(i);
        }
        if (fieldT == null) fieldT = header;
        // S.No style of the first numbered row, e.g. "1." or "1"
        String noSuffix = "";
        int noCol = -1;
        List<Element> hc = kids(header, "tc");
        for (int c = 0; c < hc.size(); c++) if (norm(cellText(hc.get(c))).matches("s?no|slno|serialno|sno")) noCol = c;
        if (noCol >= 0) for (int i = 1; i < trs.size(); i++) {
            List<Element> c = kids(trs.get(i), "tc");
            if (c.size() > noCol) { Matcher mm = Pattern.compile("^\\d+(\\D*)$").matcher(cellText(c.get(noCol))); if (mm.find()) { noSuffix = mm.group(1); break; } }
        }
        Map<Integer, Element> byOrig = new HashMap<>();
        for (int i = 1; i < trs.size(); i++) byOrig.put(i, trs.get(i));
        for (int i = 1; i < trs.size(); i++) tbl.removeChild(trs.get(i));
        int no = 0;
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            boolean group = "group".equals(str(r, "kind"));
            List<Object> cells = asList(r.get("cells"));
            int orig = r.get("orig") instanceof Number ? ((Number) r.get("orig")).intValue() : -1;
            Element base = orig > 0 && byOrig.containsKey(orig) ? byOrig.get(orig) : null;
            Element tr;
            if (base != null) tr = (Element) base.cloneNode(true);
            else if (group && groupT != null) tr = (Element) groupT.cloneNode(true);
            else if (group) tr = groupFrom(fieldT, cols);
            else tr = (Element) fieldT.cloneNode(true);
            clean(tr);
            List<Element> tcs = kids(tr, "tc");
            if (group) {
                String v = cells.isEmpty() ? "" : String.valueOf(cells.get(0));
                if (base == null || !cellText(tcs.get(0)).equals(v)) setCellText(tcs.get(0), v);
            } else {
                no++;
                for (int c = 0; c < tcs.size() && c < cells.size(); c++) {
                    String v = c == noCol ? no + noSuffix : String.valueOf(cells.get(c));
                    if (base == null || !cellText(tcs.get(c)).equals(v)) setCellText(tcs.get(c), v);
                }
                if (base == null && noCol >= 0 && noCol < tcs.size()) setCellText(tcs.get(noCol), no + noSuffix);
            }
            tbl.appendChild(tr);
        }
    }

    /** A one-cell group row made from a field row (when the table has no group row to copy). */
    static Element groupFrom(Element fieldRow, int cols) {
        Element tr = (Element) fieldRow.cloneNode(true);
        List<Element> tcs = kids(tr, "tc");
        for (int i = 1; i < tcs.size(); i++) tr.removeChild(tcs.get(i));
        Element tc = tcs.get(0);
        Element tcPr = first(tc, "tcPr");
        Document d = tr.getOwnerDocument();
        if (tcPr == null) { tcPr = d.createElementNS(W, "w:tcPr"); tc.insertBefore(tcPr, tc.getFirstChild()); }
        Element tcW = first(tcPr, "tcW");
        if (tcW != null) tcPr.removeChild(tcW);
        Element span = first(tcPr, "gridSpan");
        if (span == null) { span = d.createElementNS(W, "w:gridSpan"); tcPr.appendChild(span); }
        span.setAttributeNS(W, "w:val", String.valueOf(cols));
        return tr;
    }

    // =====================================================================
    // Sample messages
    // =====================================================================

    static String newSamples(String svc, String provider, Map<String, Object> reqT, Map<String, Object> resT, Map<String, Object> hdr) {
        String base = svc.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", "");
        List<String> labels = cfgList("spec.samples.labels");
        Map<String, Object> req = new LinkedHashMap<>(), res = new LinkedHashMap<>(), err = new LinkedHashMap<>();
        Map<String, Object> reqBody = fill(hdr.get("request"), svc, provider);
        Map<String, Object> resBody = fill(hdr.get("response"), svc, provider);
        req.put(base + "Req", reqBody);
        addFields(reqBody, asList(reqT.get("rows")), base + "Req");
        res.put(base + "Res", resBody);
        addFields(resBody, asList(resT.get("rows")), base + "Res");
        err.put(base + "Res", fill(hdr.get("error"), svc, provider));
        return labels.get(0) + "\n" + AceGenerator.Json.write(req) + "\n\n" + labels.get(1) + "\n" + AceGenerator.Json.write(res) + "\n\n" + labels.get(2) + "\n" + AceGenerator.Json.write(err) + "\n";
    }

    static Map<String, Object> fill(Object template, String svc, String provider) {
        String t = AceGenerator.Json.write(template).replace("{SERVICE}", svc.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", "")).replace("{PROVIDER}", provider);
        return asMap(AceGenerator.Json.parse(t));
    }

    /** Field paths of the table rows; a path inside a repeating group gets [] after that group. */
    static List<String[]> paths(List<Object> rows, String root) {
        Set<String> arrays = new HashSet<>();
        String many = norm(cfg("spec.group.many"));
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if (!"group".equals(str(r, "kind"))) continue;
            String t = String.valueOf(asList(r.get("cells")).isEmpty() ? "" : asList(r.get("cells")).get(0));
            if (!norm(t).contains(many)) continue;
            String g = t.split("\\s*[\\u2013\\u2014]\\s*|\\s+-\\s+|\\s*" + Pattern.quote(cfg("spec.group.dash")) + "\\s*")[0].trim();
            if (!g.isEmpty()) arrays.add(g.replace('.', '/'));
        }
        List<String[]> out = new ArrayList<>();
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if ("group".equals(str(r, "kind"))) continue;
            String name = fieldName(asList(r.get("cells")));
            if (name.isEmpty()) continue;
            String p = name.replace('.', '/');
            String marked = p;
            for (String a : arrays) if (p.startsWith(a + "/")) marked = marked.replaceFirst(Pattern.quote(a + "/"), Matcher.quoteReplacement(a + "[]/"));
            if (marked.startsWith(root + "/")) marked = marked.substring(root.length() + 1);
            out.add(new String[]{marked, str(r, "value"), String.valueOf(r.getOrDefault("orig", -1)), str(r, "origName")});
        }
        return out;
    }

    /** The field name cell: the cell that looks like a path, or the second cell. */
    static String fieldName(List<Object> cells) {
        for (Object c : cells) if (String.valueOf(c).contains("/")) return String.valueOf(c).trim();
        return cells.size() > 1 ? String.valueOf(cells.get(1)).trim() : "";
    }

    static void addFields(Map<String, Object> body, List<Object> rows, String root) {
        for (String[] p : paths(rows, root)) put(body, p[0].split("/"), 0, p[1], null);
    }

    /** Puts a value at a path; [] segments are arrays (one element is created when empty). after = key to insert behind. */
    @SuppressWarnings("unchecked")
    static void put(Map<String, Object> m, String[] seg, int i, Object value, String after) {
        String s = seg[i];
        boolean arr = s.endsWith("[]");
        String k = arr ? s.substring(0, s.length() - 2) : s;
        if (i == seg.length - 1 && !arr) {
            if (!m.containsKey(k)) insert(m, k, value, after);
            return;
        }
        Object cur = m.get(k);
        if (arr) {
            if (!(cur instanceof List)) { cur = new ArrayList<>(); insert(m, k, cur, i == seg.length - 1 ? after : null); }
            List<Object> l = (List<Object>) cur;
            if (i == seg.length - 1) { if (l.isEmpty()) l.add(value); return; }
            if (l.isEmpty()) l.add(new LinkedHashMap<String, Object>());
            for (Object x : l) if (x instanceof Map) put((Map<String, Object>) x, seg, i + 1, value, after);
        } else {
            if (!(cur instanceof Map)) { cur = new LinkedHashMap<String, Object>(); insert(m, k, cur, null); }
            put((Map<String, Object>) cur, seg, i + 1, value, after);
        }
    }

    /** Inserts a key behind another key, keeping the order of the rest. */
    static void insert(Map<String, Object> m, String key, Object value, String after) {
        if (after == null || !m.containsKey(after)) { m.put(key, value); return; }
        Map<String, Object> copy = new LinkedHashMap<>(m);
        m.clear();
        for (Map.Entry<String, Object> e : copy.entrySet()) {
            m.put(e.getKey(), e.getValue());
            if (e.getKey().equals(after)) m.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    static Object get(Map<String, Object> m, String[] seg, int i) {
        String k = seg[i].replace("[]", "");
        Object v = m.get(k);
        if (i == seg.length - 1 || v == null) return v;
        if (v instanceof List) { for (Object x : (List<Object>) v) if (x instanceof Map) { Object r = get((Map<String, Object>) x, seg, i + 1); if (r != null) return r; } return null; }
        return v instanceof Map ? get((Map<String, Object>) v, seg, i + 1) : null;
    }

    @SuppressWarnings("unchecked")
    static Object remove(Map<String, Object> m, String[] seg, int i) {
        String k = seg[i].replace("[]", "");
        Object v = m.get(k);
        if (i == seg.length - 1) return m.remove(k);
        Object found = null;
        if (v instanceof List) { for (Object x : (List<Object>) v) if (x instanceof Map) { Object r = remove((Map<String, Object>) x, seg, i + 1); if (r != null) found = r; } }
        else if (v instanceof Map) found = remove((Map<String, Object>) v, seg, i + 1);
        return found;
    }

    /**
     * Applies the table changes to the pasted samples: renamed fields are renamed, new fields are added behind
     * the field above them in the table, deleted fields are removed. The text around the messages is kept.
     */
    static String updateSamples(String text, String svc, Map<String, Object> reqT, Map<String, Object> resT, List<String> warn) {
        StringBuilder out = new StringBuilder();
        int pos = 0;
        int changed = 0;
        for (int[] b : jsonBlocks(text)) {
            out.append(text, pos, b[0]);
            String block = text.substring(b[0], b[1]);
            pos = b[1];
            Object parsed;
            try { parsed = AceGenerator.Json.parse(block); } catch (Exception e) { out.append(block); continue; }
            if (!(parsed instanceof Map) || ((Map<?, ?>) parsed).size() != 1) { out.append(block); continue; }
            Map<String, Object> top = asMap(parsed);
            String root = top.keySet().iterator().next();
            Object bodyO = top.get(root);
            if (!(bodyO instanceof Map)) { out.append(block); continue; }
            Map<String, Object> body = asMap(bodyO);
            Map<String, Object> t = root.toLowerCase().endsWith("req") ? reqT : root.toLowerCase().endsWith("res") ? resT : null;
            boolean hasFields = false;
            for (String k : body.keySet()) if (!k.toLowerCase().endsWith("header")) hasFields = true;
            if (t == null || !t.containsKey("rows") || !hasFields) { out.append(block); continue; }
            changed += applyRows(body, asList(t.get("rows")), asList(t.get("origRows")), root);
            out.append(AceGenerator.Json.write(top));
        }
        out.append(text.substring(pos));
        if (changed == 0) warn.add(svc + ": no sample message changes were needed or the pasted samples did not match the tables.");
        return out.toString();
    }

    static int applyRows(Map<String, Object> body, List<Object> rows, List<Object> origRows, String root) {
        int n = 0;
        List<String[]> now = paths(rows, root);
        Map<String, String> origPath = new HashMap<>();
        for (String[] p : paths(withOrig(origRows), root)) origPath.put(p[2], p[0]);
        Set<String> kept = new HashSet<>();
        for (String[] p : now) if (!p[2].equals("-1")) kept.add(p[2]);
        // deleted rows
        for (Map.Entry<String, String> e : origPath.entrySet()) if (!kept.contains(e.getKey()) && remove(body, e.getValue().split("/"), 0) != null) n++;
        String prev = null;
        for (String[] p : now) {
            String[] seg = p[0].split("/");
            String parent = p[0].contains("/") ? p[0].substring(0, p[0].lastIndexOf('/')) : "";
            String after = prev != null && (prev.contains("/") ? prev.substring(0, prev.lastIndexOf('/')) : "").equals(parent) ? last(prev) : null;
            String was = origPath.get(p[2]);
            if (was != null && !was.equals(p[0])) {
                String wasParent = was.contains("/") ? was.substring(0, was.lastIndexOf('/')) : "";
                if (wasParent.equals(parent)) renameKey(body, was.split("/"), 0, last(p[0]));
                else { Object v = remove(body, was.split("/"), 0); put(body, seg, 0, v == null ? p[1] : v, after); }
                n++;
            } else if (was == null && get(body, seg, 0) == null) {
                put(body, seg, 0, p[1] == null ? "" : p[1], after);
                n++;
            }
            prev = p[0];
        }
        return n;
    }

    /** Renames the last key of a path in place, so the field keeps its position. */
    @SuppressWarnings("unchecked")
    static void renameKey(Map<String, Object> m, String[] seg, int i, String newKey) {
        String k = seg[i].replace("[]", "");
        if (i == seg.length - 1) {
            if (!m.containsKey(k)) return;
            Map<String, Object> copy = new LinkedHashMap<>(m);
            m.clear();
            for (Map.Entry<String, Object> e : copy.entrySet()) m.put(e.getKey().equals(k) ? newKey : e.getKey(), e.getValue());
            return;
        }
        Object v = m.get(k);
        if (v instanceof List) { for (Object x : (List<Object>) v) if (x instanceof Map) renameKey((Map<String, Object>) x, seg, i + 1, newKey); }
        else if (v instanceof Map) renameKey((Map<String, Object>) v, seg, i + 1, newKey);
    }

    static String last(String p) { String l = p.substring(p.lastIndexOf('/') + 1); return l.replace("[]", ""); }

    static List<Object> withOrig(List<Object> rows) {
        List<Object> l = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = new LinkedHashMap<>(asMap(rows.get(i)));
            if (!r.containsKey("orig")) r.put("orig", i + 1);
            l.add(r);
        }
        return l;
    }

    /** Start and end of each top-level JSON object in a text. */
    static List<int[]> jsonBlocks(String t) {
        List<int[]> out = new ArrayList<>();
        int depth = 0, start = -1;
        boolean str = false, esc = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (str) { if (esc) esc = false; else if (c == '\\') esc = true; else if (c == '"') str = false; continue; }
            if (c == '"' && depth > 0) str = true;
            else if (c == '{') { if (depth++ == 0) start = i; }
            else if (c == '}' && depth > 0 && --depth == 0) out.add(new int[]{start, i + 1});
        }
        return out;
    }

    /** Runs holding an embedded object (attachment) in a list of block elements. */
    static List<Element> objectRuns(List<Element> block) {
        List<Element> out = new ArrayList<>();
        for (Element e : block) for (Element r : all(e, "r")) if (first(r, "object") != null) out.add(r);
        return out;
    }

    static Element firstNs(Element p, String ns, String local) {
        NodeList l = p.getElementsByTagNameNS(ns, local);
        return l.getLength() == 0 ? null : (Element) l.item(0);
    }

    /** The file inside an attachment run: {label, text}; null when it is not a file attachment. */
    static String[] readAttachment(Docx d, Element run) {
        Element ole = firstNs(run, OFFICE, "OLEObject");
        if (ole == null) return null;
        byte[] bin = d.part(d.relTarget(ole.getAttributeNS(R, "id")));
        if (bin == null) return null;
        try {
            Object[] p = Ole.readPackage(bin);
            if (p == null) return null;
            byte[] data = (byte[]) p[1];
            String text = data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE ? new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE)
                : data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF ? new String(data, 3, data.length - 3, StandardCharsets.UTF_8)
                : new String(data, StandardCharsets.UTF_8);
            return new String[]{(String) p[0], text};
        } catch (Exception e) { return null; }
    }

    static int objectNo = 0;

    /** Puts a new file into an attachment run (copied from Word's own), with a new icon when the name changes. */
    static void writeAttachment(Docx d, Element run, String label, String text, boolean newIcon) throws Exception {
        String bin = d.addPart("embeddings", "oleObjectSpec", "bin", Ole.writePackage(label, text.replace("\r\n", "\n").replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8)),
            "application/vnd.openxmlformats-officedocument.oleObject");
        Element ole = firstNs(run, OFFICE, "OLEObject");
        Element shape = firstNs(run, VML, "shape");
        String shapeId = "_x0000_i" + (1900 + (++objectNo)) + "S";
        if (ole != null) {
            d.replaced.add(ole.getAttributeNS(R, "id"));
            ole.setAttributeNS(R, "r:id", d.addRel(OLE_REL, bin));
            ole.setAttribute("ProgID", "Package");
            ole.setAttribute("Type", "Embed");
            ole.setAttribute("DrawAspect", "Icon");
            ole.setAttribute("ObjectID", "_" + (1800000000L + System.nanoTime() % 100000000L + objectNo));
            if (shape != null) ole.setAttribute("ShapeID", shapeId);
        }
        if (shape != null) shape.setAttribute("id", shapeId);
        if (newIcon) {
            String png = d.addPart("media", "specIcon", "png", Ole.icon(label), "image/png");
            Element img = firstNs(run, VML, "imagedata");
            if (img != null) { d.replaced.add(img.getAttributeNS(R, "id")); img.setAttributeNS(R, "r:id", d.addRel(IMAGE_REL, png)); }
        }
    }

    // =====================================================================
    // Attachments: a file embedded as an icon (OLE "Package" object)
    // =====================================================================

    /** Reads and writes the compound file format Word uses for embedded objects, and the Package stream inside it. */
    static class Ole {
        static final int END = 0xFFFFFFFE, FREE = 0xFFFFFFFF, FATSECT = 0xFFFFFFFD, NOSTREAM = 0xFFFFFFFF;
        static final byte[] PACKAGE_CLSID = {0x0C, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46};

        /** The embedded file of a Package object: {label, bytes}; null when it is another kind of object. */
        static Object[] readPackage(byte[] cfb) {
            Map<String, byte[]> streams = readStreams(cfb);
            byte[] nat = streams.get("\u0001Ole10Native");
            if (nat == null) return null;
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(nat).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.getInt();
            b.getShort();
            String label = cstr(b);
            cstr(b);
            b.getInt();
            int tl = b.getInt();
            b.position(b.position() + tl);
            int n = b.getInt();
            byte[] data = new byte[Math.min(n, b.remaining())];
            b.get(data);
            return new Object[]{label, data};
        }

        static String cstr(java.nio.ByteBuffer b) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte c;
            while (b.hasRemaining() && (c = b.get()) != 0) o.write(c);
            return new String(o.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        static int u32(byte[] a, int o) { return (a[o] & 0xFF) | (a[o + 1] & 0xFF) << 8 | (a[o + 2] & 0xFF) << 16 | (a[o + 3] & 0xFF) << 24; }
        static int u16(byte[] a, int o) { return (a[o] & 0xFF) | (a[o + 1] & 0xFF) << 8; }

        /** All streams of a compound file, by name. */
        static Map<String, byte[]> readStreams(byte[] f) {
            if (f.length < 512 || u32(f, 0) != 0xE011CFD0) throw new IllegalArgumentException("Not an embedded object file.");
            int ss = 1 << u16(f, 30), mss = 1 << u16(f, 32);
            int nFat = u32(f, 44), dirStart = u32(f, 48), cutoff = u32(f, 56), miniFatStart = u32(f, 60), difatStart = u32(f, 68);
            List<Integer> fatSecs = new ArrayList<>();
            for (int i = 0; i < 109 && fatSecs.size() < nFat; i++) fatSecs.add(u32(f, 76 + i * 4));
            int d = difatStart;
            while (fatSecs.size() < nFat && d >= 0 && d != END) {
                int off = 512 + d * ss;
                for (int i = 0; i < ss / 4 - 1 && fatSecs.size() < nFat; i++) fatSecs.add(u32(f, off + i * 4));
                d = u32(f, off + ss - 4);
            }
            int[] fat = new int[fatSecs.size() * ss / 4];
            for (int i = 0; i < fatSecs.size(); i++) for (int k = 0; k < ss / 4; k++) fat[i * ss / 4 + k] = u32(f, 512 + fatSecs.get(i) * ss + k * 4);
            byte[] dir = chain(f, fat, dirStart, ss, -1);
            byte[] miniFat = miniFatStart == END || miniFatStart == FREE ? new byte[0] : chain(f, fat, miniFatStart, ss, -1);
            int[] mfat = new int[miniFat.length / 4];
            for (int i = 0; i < mfat.length; i++) mfat[i] = u32(miniFat, i * 4);
            byte[] ministream = new byte[0];
            Map<String, byte[]> out = new LinkedHashMap<>();
            for (int e = 0; e + 128 <= dir.length; e += 128) {
                int nl = u16(dir, e + 64), type = dir[e + 66];
                if (type == 0) continue;
                String name = new String(dir, e, Math.max(0, nl - 2), StandardCharsets.UTF_16LE);
                int start = u32(dir, e + 116);
                long size = u32(dir, e + 120) & 0xFFFFFFFFL;
                if (type == 5) { ministream = start == END ? new byte[0] : chain(f, fat, start, ss, (int) size); continue; }
                if (type != 2) continue;
                if (size < cutoff) out.put(name, miniChain(ministream, mfat, start, mss, (int) size));
                else out.put(name, chain(f, fat, start, ss, (int) size));
            }
            return out;
        }

        static byte[] chain(byte[] f, int[] fat, int start, int ss, int size) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            int s = start, guard = 0;
            while (s >= 0 && s < fat.length && guard++ < 1_000_000) {
                int off = 512 + s * ss;
                o.write(f, off, Math.min(ss, f.length - off));
                s = fat[s];
            }
            byte[] b = o.toByteArray();
            return size >= 0 && size <= b.length ? Arrays.copyOf(b, size) : b;
        }

        static byte[] miniChain(byte[] ms, int[] mfat, int start, int mss, int size) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            int s = start, guard = 0;
            while (s >= 0 && s < mfat.length && guard++ < 1_000_000) {
                int off = s * mss;
                if (off >= ms.length) break;
                o.write(ms, off, Math.min(mss, ms.length - off));
                s = mfat[s];
            }
            return Arrays.copyOf(o.toByteArray(), Math.min(size, o.size()));
        }

        /** A Package object holding one file, as Word writes it for Insert > Object > Create from File. */
        static byte[] writePackage(String label, byte[] data) throws IOException {
            ByteArrayOutputStream n = new ByteArrayOutputStream();
            le16(n, 2);
            cz(n, label);
            cz(n, label);
            le32(n, 0x00030000);
            byte[] tmp = (label + "\0").getBytes(StandardCharsets.ISO_8859_1);
            le32(n, tmp.length);
            n.write(tmp);
            le32(n, data.length);
            n.write(data);
            ByteArrayOutputStream nat = new ByteArrayOutputStream();
            le32(nat, n.size());
            nat.write(n.toByteArray());

            ByteArrayOutputStream c = new ByteArrayOutputStream();
            c.write(new byte[]{0x01, 0x00, (byte) 0xFE, (byte) 0xFF, 0x03, 0x0A, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
            c.write(PACKAGE_CLSID);
            lps(c, "OLE Package");
            le32(c, 0);
            lps(c, "Package");
            le32(c, 0x71B239F4);
            le32(c, 0); le32(c, 0); le32(c, 0);

            Map<String, byte[]> streams = new LinkedHashMap<>();
            streams.put("\u0001CompObj", c.toByteArray());
            streams.put("\u0001Ole10Native", nat.toByteArray());
            return writeCfb(streams, PACKAGE_CLSID);
        }

        static void le16(ByteArrayOutputStream o, int v) { o.write(v & 0xFF); o.write(v >> 8 & 0xFF); }
        static void le32(ByteArrayOutputStream o, int v) { le16(o, v & 0xFFFF); le16(o, v >>> 16); }
        static void cz(ByteArrayOutputStream o, String s) throws IOException { o.write(s.getBytes(StandardCharsets.ISO_8859_1)); o.write(0); }
        static void lps(ByteArrayOutputStream o, String s) throws IOException { byte[] b = (s + "\0").getBytes(StandardCharsets.ISO_8859_1); le32(o, b.length); o.write(b); }

        /** Writes a version 3 compound file (512-byte sectors) with streams under the root storage. */
        static byte[] writeCfb(Map<String, byte[]> streams, byte[] rootClsid) {
            final int SS = 512, MSS = 64, CUT = 4096;
            List<String> names = new ArrayList<>(streams.keySet());
            names.sort((a, b) -> a.length() != b.length() ? a.length() - b.length() : a.toUpperCase().compareTo(b.toUpperCase()));
            // mini stream for small streams
            ByteArrayOutputStream mini = new ByteArrayOutputStream();
            List<Integer> mfat = new ArrayList<>();
            Map<String, Integer> start = new HashMap<>();
            for (String nm : names) {
                byte[] b = streams.get(nm);
                if (b.length >= CUT) continue;
                int blocks = Math.max(1, (b.length + MSS - 1) / MSS);
                start.put(nm, b.length == 0 ? END : mfat.size());
                if (b.length == 0) continue;
                for (int i = 0; i < blocks; i++) mfat.add(i == blocks - 1 ? END : mfat.size() + 1);
                mini.write(b, 0, b.length);
                int pad = blocks * MSS - b.length;
                for (int i = 0; i < pad; i++) mini.write(0);
            }
            // sectors: big streams, mini stream, directory, mini FAT, then FAT
            List<byte[]> secs = new ArrayList<>();
            List<Integer> fat = new ArrayList<>();
            java.util.function.Function<byte[], Integer> put = bytes -> {
                if (bytes.length == 0) return END;
                int first = secs.size(), cnt = (bytes.length + SS - 1) / SS;
                for (int i = 0; i < cnt; i++) {
                    secs.add(Arrays.copyOfRange(bytes, i * SS, Math.min(bytes.length, (i + 1) * SS)));
                    fat.add(i == cnt - 1 ? END : secs.size());
                }
                return first;
            };
            for (String nm : names) if (streams.get(nm).length >= CUT) start.put(nm, put.apply(streams.get(nm)));
            byte[] miniBytes = mini.toByteArray();
            int miniStart = put.apply(miniBytes);
            // directory entries: root + streams, as a balanced tree under the root
            int count = names.size() + 1;
            byte[] dir = new byte[((count + 3) / 4) * 4 * 128];
            int[] left = new int[count], right = new int[count];
            Arrays.fill(left, NOSTREAM);
            Arrays.fill(right, NOSTREAM);
            int rootChild = tree(1, names.size(), left, right);
            entry(dir, 0, "Root Entry", 5, NOSTREAM, NOSTREAM, rootChild, rootClsid, miniStart, miniBytes.length);
            for (int i = 0; i < names.size(); i++) {
                String nm = names.get(i);
                entry(dir, i + 1, nm, 2, left[i + 1], right[i + 1], NOSTREAM, null, start.get(nm), streams.get(nm).length);
            }
            for (int i = count; i < dir.length / 128; i++) entry(dir, i, "", 0, NOSTREAM, NOSTREAM, NOSTREAM, null, 0, 0);
            int dirStart = put.apply(dir);
            ByteArrayOutputStream mf = new ByteArrayOutputStream();
            for (int v : mfat) le32(mf, v);
            int mfCount = (mf.size() + SS - 1) / SS;
            while (mf.size() < mfCount * SS) le32(mf, FREE);
            int mfStart = mfCount == 0 ? END : put.apply(mf.toByteArray());
            // FAT sectors at the end; enough of them to cover themselves
            int nFat = 1;
            while ((secs.size() + nFat) > nFat * (SS / 4)) nFat++;
            int fatStart = secs.size();
            for (int i = 0; i < nFat; i++) fat.add(FATSECT);
            ByteArrayOutputStream fb = new ByteArrayOutputStream();
            for (int v : fat) le32(fb, v);
            while (fb.size() < nFat * SS) le32(fb, FREE);
            byte[] fatBytes = fb.toByteArray();
            for (int i = 0; i < nFat; i++) secs.add(Arrays.copyOfRange(fatBytes, i * SS, (i + 1) * SS));

            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0xD0); o.write(0xCF); o.write(0x11); o.write(0xE0); o.write(0xA1); o.write(0xB1); o.write(0x1A); o.write(0xE1);
            for (int i = 0; i < 16; i++) o.write(0);
            le16(o, 0x003E); le16(o, 0x0003); le16(o, 0xFFFE); le16(o, 9); le16(o, 6);
            for (int i = 0; i < 6; i++) o.write(0);
            le32(o, 0); le32(o, nFat); le32(o, dirStart); le32(o, 0); le32(o, CUT);
            le32(o, mfStart); le32(o, mfCount); le32(o, END); le32(o, 0);
            for (int i = 0; i < 109; i++) le32(o, i < nFat ? fatStart + i : FREE);
            for (byte[] s : secs) { o.write(s, 0, s.length); for (int i = s.length; i < SS; i++) o.write(0); }
            return o.toByteArray();
        }

        /** Balanced binary tree over entries lo..hi (already in directory order); returns the subtree root. */
        static int tree(int lo, int hi, int[] left, int[] right) {
            if (lo > hi) return NOSTREAM;
            int mid = (lo + hi) / 2;
            left[mid] = tree(lo, mid - 1, left, right);
            right[mid] = tree(mid + 1, hi, left, right);
            return mid;
        }

        static void entry(byte[] dir, int i, String name, int type, int l, int r, int child, byte[] clsid, int start, int size) {
            int o = i * 128;
            byte[] nb = name.getBytes(StandardCharsets.UTF_16LE);
            System.arraycopy(nb, 0, dir, o, Math.min(nb.length, 62));
            int nl = name.isEmpty() ? 0 : nb.length + 2;
            dir[o + 64] = (byte) nl; dir[o + 65] = (byte) (nl >> 8);
            dir[o + 66] = (byte) type;
            dir[o + 67] = 1;
            put32(dir, o + 68, l); put32(dir, o + 72, r); put32(dir, o + 76, child);
            if (clsid != null) System.arraycopy(clsid, 0, dir, o + 80, 16);
            put32(dir, o + 116, type == 0 ? 0 : start);
            put32(dir, o + 120, size);
        }

        static void put32(byte[] a, int o, int v) { a[o] = (byte) v; a[o + 1] = (byte) (v >> 8); a[o + 2] = (byte) (v >> 16); a[o + 3] = (byte) (v >> 24); }

        /** Icon picture: a page symbol with the file name under it, like Word's own icon. */
        static byte[] icon(String label) throws IOException {
            int w = 160, h = 92;
            java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = im.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int px = w / 2 - 18, py = 4;
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(px, py, 36, 46);
            g.setColor(new java.awt.Color(0x55, 0x66, 0x88));
            g.drawRect(px, py, 36, 46);
            g.setColor(new java.awt.Color(0x9A, 0xA8, 0xC0));
            for (int y = py + 10; y < py + 42; y += 6) g.drawLine(px + 6, y, px + 30, y);
            g.setColor(java.awt.Color.BLACK);
            g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 11));
            java.awt.FontMetrics fm = g.getFontMetrics();
            String t = label;
            while (fm.stringWidth(t) > w - 4 && t.length() > 4) t = t.substring(0, t.length() - 4) + "...";
            g.drawString(t, (w - fm.stringWidth(t)) / 2, h - 22);
            g.dispose();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(im, "png", o);
            return o.toByteArray();
        }
    }
}
