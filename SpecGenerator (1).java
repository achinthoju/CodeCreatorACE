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
        {"spec.heading.prefix", "API Name:,Service Name:,Operation Name:,API:", "Text in front of the service name in a service heading; the first is accepted on any paragraph, the others only on heading paragraphs"},
        {"spec.req.title", "Request Message Structure", "Heading text above the request fields table"},
        {"spec.res.title", "Response Message Structure", "Heading text above the response fields table"},
        {"spec.group.once", "This group will occur only once", "Group row text for the request and response root"},
        {"spec.group.many", "This group may occur multiple times", "Group row text for a repeating group"},
        {"spec.group.dash", "\u2013", "Dash between the group path and the group text (a space is put on each side)"},
        {"spec.date.format", "dd-MMM-yyyy", "Date format in the version history"},
        {"spec.samples.labels", "Sample Request,Sample Response,Error Response", "Labels written above each message in the samples text file"},
        {"spec.samples.label.business", "Business Error Response", "Label above the business error sample"},
        {"spec.samples.label.technical", "Technical Error Response", "Label above the technical error sample"},
        {"spec.status.success", "0", "Status code of a success response (used when the document has no Status Codes table)"},
        {"spec.status.failure", "1", "Status code of an error response (used when the document has no Status Codes table)"},
        {"spec.error.businessSample", "", "Business error sample (an error from the backend): error code|description|host error code, {PROVIDER} = provider ID. Empty: made up per service, e.g. T24027315 | DEBIT ACCT NO MISSING | E-027315"},
        {"spec.error.technicalSample", "SYS_ERR_{PROVIDER}|Backend Error|", "Technical error sample: error code|description|host error code; {PROVIDER} = provider ID"},
        {"spec.required.default", "O", "Required value for new fields"},
        {"spec.font", "Arial", "Font for all text the generator writes into the document (empty = keep the copied formatting)"},
        {"spec.backend.esbType", "String", "ESB data type for fields taken from a backend sheet with a Type & Length column (e.g. Numeric 8 -> String, size 8)"},
        {"spec.names.properCase", "true", "Field names from samples and Excel in proper case without underscores or special characters (emp_name -> EmpName)"},
        {"spec.header.requesterId", "IB", "Default Requester ID for the sample headers of new services"},
        {"spec.header.apiVersion", "1.0", "Default API version for the sample headers and the header field population guidance"},
        {"spec.samples.file", "{SERVICE}_Samples.txt", "File name of the samples attachment of a new service ({SERVICE} = service name)"},
        {"spec.samples.heading", "Sample messages", "Heading text above the samples attachment, when sample text boxes are replaced by it"},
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
            case "/api/spec/backendSheet": return backendSheet(in);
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
            // a Default for the extension when there is none; an Override only when the Default has another type
            String have = null;
            NodeList defs = ct.getDocumentElement().getElementsByTagNameNS(CT, "Default");
            for (int i = 0; i < defs.getLength(); i++) if (((Element) defs.item(i)).getAttribute("Extension").equalsIgnoreCase(ext)) have = ((Element) defs.item(i)).getAttribute("ContentType");
            if (have == null) {
                Element o = ct.createElementNS(CT, "Default");
                o.setAttribute("Extension", ext);
                o.setAttribute("ContentType", contentType);
                ct.getDocumentElement().insertBefore(o, ct.getDocumentElement().getFirstChild());
            } else if (!have.equals(contentType)) {
                Element o = ct.createElementNS(CT, "Override");
                o.setAttribute("PartName", "/" + name);
                o.setAttribute("ContentType", contentType);
                ct.getDocumentElement().appendChild(o);
            }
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
            forceFont(r);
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

    // ---------------------------------------------------------------------
    // Tables are recognised by their header texts. Each role lists patterns (on the header text in lower case,
    // letters and digits only), tried in order; a column is used for the first role that matches it.
    // ---------------------------------------------------------------------

    static final String[][] HISTORY_ROLES = {
        {"reviewDate", ".*review.*date.*|.*date.*review.*|.*approv.*date.*"},
        {"reviewedBy", ".*review.*|.*approv.*|.*verified.*"},
        {"date", ".*date.*|when"},
        {"version", "v|ver|rev|revno|revision|versionno|.*version.*"},
        {"sections", ".*section.*|.*chapter.*"},
        {"by", ".*author.*|.*updatedby.*|.*preparedby.*|.*modifiedby.*|.*changedby.*|.*createdby.*|.*editor.*|.*owner.*|.*by|name"},
        {"services", ".*detailsofchange.*|.*service.*|.*apiname.*|.*interface.*|api|apis"},
        {"reason", ".*reason.*|.*changeref.*|.*change.*|.*description.*|.*remark.*|.*comment.*|.*summary.*|.*details.*|.*notes?"},
    };
    static final String[][] APILIST_ROLES = {
        {"sno", "s?no|slno|srno|serialno|sno|sl|sr|number|seq|seqno|"},
        {"desc", ".*description.*|.*purpose.*|.*details.*|.*desc.*|.*usage.*"},
        {"name", ".*apiname.*|.*servicename.*|.*operation.*|.*api.*|.*service.*|.*interface.*|name|method"},
    };
    static final String[][] FIELD_ROLES = {
        {"sno", "s?no|slno|srno|serialno|sno|sl|sr|seq|seqno|"},
        {"desc", ".*description.*|.*desc.*|.*meaning.*|.*definition.*"},
        {"req", ".*required.*|.*mandatory.*|mo|mc|mco|.*optional.*|.*usage.*|.*presence.*|.*occurrence.*|.*cardinality.*"},
        {"type", ".*datatype.*|.*type.*|.*format.*"},
        {"size", ".*size.*|.*length.*|len|maxlen|.*width.*|.*digits.*"},
        {"remarks", ".*remark.*|.*comment.*|.*note.*|.*additional.*|.*validation.*|.*rule.*|.*mapping.*"},
        {"name", ".*fieldname.*|.*field.*|.*element.*|.*parameter.*|.*param.*|.*tag.*|.*attribute.*|.*path.*|.*xpath.*|name|.*key.*"},
    };

    /** Column of each role, from header texts; roles without a column are left out. */
    static Map<String, Integer> roles(List<String> headers, String[][] defs) {
        Map<String, Integer> out = new LinkedHashMap<>();
        Set<Integer> used = new HashSet<>();
        for (String[] d : defs)
            for (int c = 0; c < headers.size(); c++) {
                if (used.contains(c)) continue;
                if (norm(headers.get(c)).matches(d[1])) { out.put(d[0], c); used.add(c); break; }
            }
        return out;
    }

    static List<String> rowTexts(Element tr) {
        List<String> l = new ArrayList<>();
        for (Element tc : kids(tr, "tc")) l.add(cellText(tc));
        return l;
    }

    /** Index of the header row: the first of the top three rows that has field table headers (a title row may sit above it), else 0. */
    static int headerRow(Element tbl) {
        List<Element> rows = kids(tbl, "tr");
        for (int i = 0; i < Math.min(3, rows.size()); i++) if (isFieldTable(roles(rowTexts(rows.get(i)), FIELD_ROLES))) return i;
        return 0;
    }

    static List<String> headerTexts(Element tbl) {
        List<Element> rows = kids(tbl, "tr");
        if (rows.isEmpty()) return new ArrayList<>();
        return rowTexts(rows.get(headerRow(tbl)));
    }

    static Map<String, Integer> roles(Element tbl, String[][] defs) { return roles(headerTexts(tbl), defs); }

    static boolean isFieldTable(Map<String, Integer> r) { return r.containsKey("name") && (r.containsKey("type") || r.containsKey("req") || r.containsKey("size")); }

    static boolean emptyRow(Element tr) { return text(tr).trim().isEmpty(); }

    /** Where a new row goes: the first empty row after the last filled one (kept as is), or a copy of the last filled row. */
    static Element newRow(Element tbl) {
        List<Element> rows = kids(tbl, "tr");
        int last = 0;
        for (int i = 1; i < rows.size(); i++) if (!emptyRow(rows.get(i))) last = i;
        if (last + 1 < rows.size()) return rows.get(last + 1);
        Element nr = (Element) rows.get(Math.max(last, rows.size() - 1)).cloneNode(true);
        clean(nr);
        Node ref = rows.get(last).getNextSibling();
        tbl.insertBefore(nr, ref);
        for (Element tc : kids(nr, "tc")) setCellText(tc, "");
        return nr;
    }

    /** Date format of the existing history rows (e.g. dd-MM-yy or dd-MMM-yyyy); a 4-digit year when any row has one. */
    static String dateFormat(List<String> dates) {
        boolean fourDigit = false;
        String last = "";
        for (String d : dates) { String t = d.trim(); if (t.isEmpty()) continue; last = t; if (t.matches(".*\\d{4}.*")) fourDigit = true; }
        Matcher m;
        if ((m = Pattern.compile("^(\\d{1,2})([-/. ])([A-Za-z]{3,})\\2(\\d{2,4})$").matcher(last)).matches())
            return "dd" + m.group(2) + (m.group(3).length() == 3 ? "MMM" : "MMMM") + m.group(2) + (fourDigit || m.group(4).length() == 4 ? "yyyy" : "yy");
        if ((m = Pattern.compile("^(\\d{1,2})([-/.])(\\d{1,2})\\2(\\d{2,4})$").matcher(last)).matches())
            return "dd" + m.group(2) + "MM" + m.group(2) + (fourDigit || m.group(4).length() == 4 ? "yyyy" : "yy");
        if ((m = Pattern.compile("^(\\d{4})([-/.])(\\d{1,2})\\2(\\d{1,2})$").matcher(last)).matches())
            return "yyyy" + m.group(2) + "MM" + m.group(2) + "dd";
        return cfg("spec.date.format");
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
        final Map<String, Integer> tocLevels = new HashMap<>();

        Spec(Path f) throws Exception {
            d = new Docx(f);
            readStyles();
            Matcher m = Pattern.compile("(?i)^(.*[_-]v)(\\d+(?:\\.\\d+)*)(\\.docx)$").matcher(f.getFileName().toString());
            if (m.matches()) { prefix = m.group(1); version = m.group(2); ext = m.group(3); }
            for (Element tbl : all(d.doc.getDocumentElement(), "tbl")) {
                List<String> h = headerTexts(tbl);
                Map<String, Integer> hr = roles(h, HISTORY_ROLES);
                if (history == null && hr.containsKey("version") && hr.containsKey("date") && (hr.containsKey("reason") || hr.containsKey("services"))) { history = tbl; continue; }
                if (apiList == null && !isFieldTable(roles(h, FIELD_ROLES)) && !hr.containsKey("version")) {
                    Map<String, Integer> ar = roles(h, APILIST_ROLES);
                    if (ar.containsKey("name") && ar.containsKey("desc") && norm(h.get(ar.get("name"))).matches(".*(api|service|operation|interface).*")) apiList = tbl;
                }
            }
            List<String> prefixes = new ArrayList<>();
            for (String x : cfgList("spec.heading.prefix")) if (!norm(x).isEmpty()) prefixes.add(norm(x));
            for (Element p : kids(d.body, "p")) {
                String t = text(p).trim();
                String bare = norm(t.replaceFirst("^[\\d.\\s]+", ""));
                boolean hit = false;
                for (int k = 0; k < prefixes.size() && !hit; k++) hit = bare.startsWith(prefixes.get(k)) && t.contains(":") && (k == 0 || level(p) > 0);
                if (hit) {
                    int c = t.indexOf(':');
                    String name = c >= 0 ? t.substring(c + 1).trim() : t;
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("el", p);
                    sections.add(s);
                }
            }
            if (sections.isEmpty()) findSectionsByApiList();
            if (sections.isEmpty()) findSectionsByTables();
        }

        String howFound = "heading prefix";

        /** Heading text without its number and without a "Something:" label in front. */
        String bareHeading(Element p) {
            String t = text(p).trim().replaceFirst("^[\\d.\\s]+", "");
            int c = t.indexOf(':');
            if (c >= 0 && c < 30) t = t.substring(c + 1).trim();
            return t.replaceFirst("^[-\\u2013\\u2014\\s]+", "").trim();
        }

        /** Service sections from the API list: a heading paragraph that names a listed API. */
        void findSectionsByApiList() {
            if (apiList == null) return;
            Integer nc = roles(apiList, APILIST_ROLES).get("name");
            if (nc == null) return;
            List<String> names = new ArrayList<>();
            List<Element> rows = kids(apiList, "tr");
            for (int r = 1; r < rows.size(); r++) {
                List<Element> c = kids(rows.get(r), "tc");
                if (nc < c.size() && !cellText(c.get(nc)).trim().isEmpty()) names.add(cellText(c.get(nc)).replace("\n", " ").trim());
            }
            names.sort((a, b) -> b.length() - a.length());
            Set<String> used = new HashSet<>();
            for (Element p : kids(d.body, "p")) {
                if (level(p) <= 0) continue;
                String bare = bareHeading(p), nb = norm(bare);
                if (nb.isEmpty()) continue;
                for (String n : names) {
                    String nn = norm(n);
                    if (nn.isEmpty() || used.contains(nn)) continue;
                    if (nb.equals(nn) || (nb.startsWith(nn) && nb.length() - nn.length() < 25)) {
                        Map<String, Object> sec = new LinkedHashMap<>();
                        sec.put("name", bare);
                        sec.put("el", p);
                        sections.add(sec);
                        used.add(nn);
                        break;
                    }
                }
            }
            if (!sections.isEmpty()) howFound = "API list names";
        }

        /** Service sections from the field tables: the heading above a request table's own heading. */
        void findSectionsByTables() {
            List<Element> body = kids(d.body, null);
            Set<Element> seen = new HashSet<>();
            for (int i = 0; i < body.size(); i++) {
                Element e = body.get(i);
                if (!is(e, "tbl") || !isFieldTable(roles(e, FIELD_ROLES))) continue;
                // the nearest heading above this table, then the nearest heading above that with a lower level
                int sub = -1;
                for (int j = i - 1; j >= 0; j--) if (is(body.get(j), "p") && level(body.get(j)) > 0) { sub = j; break; }
                if (sub < 0 || !norm(text(body.get(sub))).matches(".*(request|input).*")) continue;
                int lvl = level(body.get(sub));
                for (int j = sub - 1; j >= 0; j--) {
                    Element h = body.get(j);
                    if (!is(h, "p") || level(h) <= 0) continue;
                    if (level(h) < lvl) {
                        // the common header section (e.g. "Request & Response Headers") is not a service
                        if (norm(bareHeading(h)).matches(".*(header|common|general|introduction|standard|overview).*")) break;
                        if (seen.add(h)) {
                            Map<String, Object> sec = new LinkedHashMap<>();
                            sec.put("name", bareHeading(h));
                            sec.put("el", h);
                            sections.add(sec);
                        }
                        break;
                    }
                }
            }
            if (!sections.isEmpty()) {
                howFound = "headings above the request tables";
                // headings at the same level in the same chapter are services too (e.g. one without a request table)
                Map<Integer, Integer> lv = new HashMap<>();
                for (Map<String, Object> sec : sections) lv.merge(level((Element) sec.get("el")), 1, Integer::sum);
                int L = Collections.max(lv.entrySet(), Map.Entry.comparingByValue()).getKey();
                Element firstEl = (Element) sections.get(0).get("el");
                List<Map<String, Object>> all = new ArrayList<>();
                boolean in = false;
                for (Element e : body) {
                    if (e == firstEl) in = true;
                    if (!in || !is(e, "p")) continue;
                    int le = level(e);
                    if (le <= 0) continue;
                    if (le < L) break;
                    if (le != L || norm(bareHeading(e)).isEmpty() || norm(bareHeading(e)).matches(".*(header|common|general|introduction|standard|overview).*")) continue;
                    Map<String, Object> sec = new LinkedHashMap<>();
                    sec.put("name", bareHeading(e));
                    sec.put("el", e);
                    all.add(sec);
                }
                if (all.size() > sections.size()) { sections.clear(); sections.addAll(all); }
            }
        }

        String nextVersion() {
            if (version.isEmpty()) return "";
            String[] p = version.split("\\.");
            p[p.length - 1] = String.valueOf(Integer.parseInt(p[p.length - 1]) + 1);
            return String.join(".", p);
        }

        /** The service new sections are copied from: the last one with both a request and a response table, else the last one. */
        Map<String, Object> patternSection() {
            for (int i = sections.size() - 1; i >= 0; i--) {
                Element[] t = structureTables(block((Element) sections.get(i).get("el")));
                if (t[0] != null && t[1] != null) return sections.get(i);
            }
            return sections.isEmpty() ? null : sections.get(sections.size() - 1);
        }

        /** Table of contents level of a paragraph (TOC 1, TOC 2, ...), 0 when it is not a TOC entry. */
        int tocLevel(Element p) {
            Element pPr = first(p, "pPr");
            Element st = pPr == null ? null : first(pPr, "pStyle");
            if (st == null) return 0;
            String id = st.getAttributeNS(W, "val");
            Integer l = tocLevels.get(id);
            if (l != null) return l;
            Matcher m = Pattern.compile("(?i)^toc\\s*(\\d)$").matcher(id);
            return m.find() ? Integer.parseInt(m.group(1)) : 0;
        }

        Element headingOf(String service) {
            for (Map<String, Object> s : sections) if (norm((String) s.get("name")).equals(norm(service))) return (Element) s.get("el");
            return null;
        }

        /**
         * Filled rows of the version history: {version, date, services, reason, sections, by}. When the table has
         * no services column, the services are looked for in the change text.
         */
        List<String[]> historyRows() {
            List<String[]> out = new ArrayList<>();
            if (history == null) return out;
            Map<String, Integer> r = roles(history, HISTORY_ROLES);
            String[] keys = {"version", "date", "services", "reason", "sections", "by"};
            List<Element> rows = kids(history, "tr");
            for (int i = 1; i < rows.size(); i++) {
                if (emptyRow(rows.get(i))) continue;
                List<Element> cells = kids(rows.get(i), "tc");
                String[] v = new String[keys.length];
                for (int k = 0; k < keys.length; k++) { Integer c = r.get(keys[k]); v[k] = c != null && c < cells.size() ? cellText(cells.get(c)) : ""; }
                if (!r.containsKey("services")) v[2] = v[3];
                out.add(v);
            }
            return out;
        }

        /** Filled rows as all their cell texts (for showing them). */
        List<List<String>> historyCells() {
            List<List<String>> out = new ArrayList<>();
            if (history == null) return out;
            List<Element> rows = kids(history, "tr");
            for (int i = 1; i < rows.size(); i++) {
                if (emptyRow(rows.get(i))) continue;
                List<String> l = new ArrayList<>();
                for (Element tc : kids(rows.get(i), "tc")) l.add(cellText(tc));
                out.add(l);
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
                // the name inside a change text, e.g. "Added new service X"
                if (at < 0) for (int k = 0; k < names.size(); k++)
                    if (Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(service) + "(?![A-Za-z0-9]|\\s*\\()").matcher(names.get(k)).find()) at = k;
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
                Element nm = first(e, "name");
                Matcher tm = Pattern.compile("(?i)^toc\\s*(\\d)$").matcher(nm == null ? id : nm.getAttributeNS(W, "val"));
                if (tm.find() || (tm = Pattern.compile("(?i)^toc(\\d)$").matcher(id)).find()) tocLevels.put(id, Integer.parseInt(tm.group(1)));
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
            List<Element> unnamed = new ArrayList<>();
            String last = "";
            for (Element e : block) {
                if (is(e, "p")) { String t = text(e).trim(); if (!t.isEmpty()) last = t; continue; }
                if (!is(e, "tbl") || !isFieldTable(roles(e, FIELD_ROLES))) continue;
                String n = norm(last);
                boolean isReq = n.contains(norm(cfg("spec.req.title"))) || n.matches(".*(request|input|req\\b).*") && !n.matches(".*(response|output).*");
                boolean isRes = n.contains(norm(cfg("spec.res.title"))) || n.matches(".*(response|output|reply).*");
                if (isReq && req == null) req = e;
                else if (isRes && res == null) res = e;
                else unnamed.add(e);
                last = "";
            }
            for (Element e : unnamed) { if (req == null) req = e; else if (res == null) res = e; }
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
        if (s.history == null) notes.add("No version history table found (a table with Version and Date columns).");
        else {
            Map<String, Integer> hr = roles(s.history, HISTORY_ROLES);
            List<String> h = headerTexts(s.history);
            List<String> found = new ArrayList<>();
            for (Map.Entry<String, Integer> e : hr.entrySet()) found.add(e.getKey() + " = " + h.get(e.getValue()));
            notes.add("Version history columns: " + String.join(", ", found) + ".");
        }
        if (s.apiList == null) notes.add("No API list table found (a table with API/service name and description columns).");
        int[] max = s.maxSection();
        r.put("maxSection", max == null ? "" : max[0] + "." + max[1]);
        List<Object> list = new ArrayList<>();
        for (Map<String, Object> sec : s.sections) {
            String name = (String) sec.get("name");
            list.add(AceGenerator.map("name", name, "section", s.sectionOf(name)));
        }
        r.put("services", list);
        if (s.sections.isEmpty()) {
            r.put("noSections", true);
            notes.add("NO SERVICE SECTIONS FOUND. New services cannot be added until they are found. Service headings are recognised by 'API Name:' (setting spec.heading.prefix), "
                + "by a heading with a name from the API list, or as the heading above a 'Request ... structure' table. Send a photo of one service heading if none of these fits.");
        } else {
            notes.add(s.sections.size() + " service sections found (by " + s.howFound + ").");
            // the last section is the pattern for new services: give its table columns
            Map<String, Object> lastSec = s.patternSection();
            Map<String, Object> realLast = s.sections.get(s.sections.size() - 1);
            if (lastSec != realLast) notes.add("The last service (" + realLast.get("name") + ") has no request or no response field table, so new services are copied from " + lastSec.get("name") + " (they are still placed after the last service).");
            Element[] t = s.structureTables(s.block((Element) lastSec.get("el")));
            r.put("patternService", lastSec.get("name"));
            Map<String, String> conv = conventions(t, sampleBase((String) lastSec.get("name")));
            r.put("patternType", conv.get("type"));
            r.put("sizeStyle", conv.get("sizeStyle"));
            // a "Format (Length)" column holding type and length together: the page can offer a separate Data Type column
            Element ct = t[0] != null ? t[0] : t[1];
            if (ct != null) {
                List<String> hs = headerTexts(ct);
                Map<String, Integer> rl = roles(hs, FIELD_ROLES);
                if (rl.containsKey("type") && !rl.containsKey("size") && norm(hs.get(rl.get("type"))).matches(".*(length|size|len).*")) r.put("combinedTypeCol", hs.get(rl.get("type")));
            }
            r.put("groupOnce", conv.get("groupOnce"));
            r.put("reqCols", t[0] == null ? new ArrayList<>() : headerCells(t[0]));
            r.put("resCols", t[1] == null ? new ArrayList<>() : headerCells(t[1]));
            r.put("reqRoles", t[0] == null ? new LinkedHashMap<>() : roles(t[0], FIELD_ROLES));
            r.put("resRoles", t[1] == null ? new LinkedHashMap<>() : roles(t[1], FIELD_ROLES));
            if (t[0] == null || t[1] == null) { r.put("noTables", true); notes.add("No service section has both a request and a response field table (" + (t[0] == null ? "request" : "response") + " table not found in " + lastSec.get("name") + "). The page uses the other table's columns for it. Send a photo of that service's request table if this looks wrong."); }
        }
        r.put("notes", notes);
        return r;
    }

    /** How the pattern service writes things: the most used data type value, and the root group row text after the root name. */
    static Map<String, String> conventions(Element[] tables, String base) {
        Map<String, Integer> types = new HashMap<>();
        int spaced = 0, tight = 0;
        String groupOnce = "";
        for (Element t : tables) {
            if (t == null) continue;
            Map<String, Object> rt = readTable(t);
            Map<String, Object> ro = asMap(rt.get("roles"));
            Integer tc = ro.get("type") instanceof Number ? ((Number) ro.get("type")).intValue() : null;
            for (Object o : asList(rt.get("rows"))) {
                Map<String, Object> r = asMap(o);
                List<Object> cells = asList(r.get("cells"));
                if ("group".equals(str(r, "kind"))) {
                    String g = cells.isEmpty() ? "" : String.valueOf(cells.get(0));
                    if (groupOnce.isEmpty() && g.startsWith(base)) {
                        String rest = g.substring(base.length());
                        rest = rest.matches("(?s)^(Req|Res|Request|Response)\\b.*") ? rest.replaceFirst("^(Request|Response|Req|Res)", "") : rest;
                        if (!rest.startsWith("/") && !rest.startsWith(".")) groupOnce = rest;   // "Req/Details - Group Starts" is not the root row
                    }
                } else if (tc != null && tc < cells.size()) {
                    String raw = String.valueOf(cells.get(tc)).trim();
                    if (raw.matches(".*\\S \\(\\d+\\)$")) spaced++; else if (raw.matches(".*\\S\\(\\d+\\)$")) tight++;
                    String v = raw.replaceAll("\\s*\\(.*\\)\\s*$", "");
                    if (!v.isEmpty()) types.merge(v, 1, Integer::sum);
                }
            }
        }
        String type = types.isEmpty() ? cfg("spec.type.default") : Collections.max(types.entrySet(), Map.Entry.comparingByValue()).getKey();
        if (groupOnce.isEmpty()) groupOnce = " " + cfg("spec.group.dash") + " " + cfg("spec.group.once");
        Map<String, String> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("groupOnce", groupOnce);
        out.put("sizeStyle", spaced > tight ? " (" : "(");   // "String (34)" or "String(34)", like the pattern
        return out;
    }

    static List<Object> headerCells(Element tbl) {
        List<Object> l = new ArrayList<>();
        for (Element tc : kids(kids(tbl, "tr").get(headerRow(tbl)), "tc")) l.add(cellText(tc));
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
        int h0 = headerRow(tbl);
        int cols = kids(rows.get(h0), "tc").size();
        for (int i = h0 + 1; i < rows.size(); i++) {
            List<Element> cells = kids(rows.get(i), "tc");
            List<Object> v = new ArrayList<>();
            for (Element c : cells) v.add(cellText(c));
            boolean group = cells.size() == 1 || (cells.size() < cols && cells.size() <= 2);
            if (group) { String all = String.join(" ", v.stream().map(String::valueOf).toArray(String[]::new)).trim(); v = new ArrayList<>(); v.add(all); }
            out.add(AceGenerator.map("kind", group ? "group" : "field", "cells", v, "orig", i));
        }
        return AceGenerator.map("cols", headerCells(tbl), "rows", out, "roles", roles(tbl, FIELD_ROLES));
    }

    // =====================================================================
    // API: fields from a pasted sample message or pasted Excel rows
    // =====================================================================

    static Map<String, Object> fields(Map<String, Object> in) throws Exception {
        String text = str(in, "text");
        String root = str(in, "root").trim();
        List<Object> cols = asList(in.get("cols"));
        String kind = str(in, "kind"), side = str(in, "side");
        CONV.set(new String[]{str(in, "typeDefault"), str(in, "groupOnce"), str(in, "sizeStyle").isEmpty() ? "(" : str(in, "sizeStyle")});
        if (kind.equals("xlsx")) {
            byte[] xb = Base64.getDecoder().decode(str(in, "data"));
            if (xb.length > 4 && (xb[0] & 0xFF) == 0xD0 && (xb[1] & 0xFF) == 0xCF) throw new IllegalArgumentException("This is an old Excel (.xls) file. In Excel use File > Save As > Excel Workbook (.xlsx), then upload that.");
            Map<String, List<List<String>>> sheets = readXlsxSheets(xb);
            String chosen = pickSheet(sheets, side);
            List<Map<String, String>> fl = fromGrid(sheets.get(chosen), side);
            if (fl.isEmpty()) throw new IllegalArgumentException("No field rows found in sheet '" + chosen + "'. The sheet needs a Field name column (or field paths).");
            return AceGenerator.map("rows", toRows(fl, root, cols, false), "note", fl.size() + " fields from sheet '" + chosen + "'" + (sheets.size() > 1 ? " (of " + sheets.size() + " sheets)" : "") + ".");
        }
        if (kind.equals("excel")) return AceGenerator.map("rows", toRows(fromExcel(text, side), root, cols, false));
        return AceGenerator.map("rows", toRows(fromSample(text, root), root, cols, true));
    }

    static final String[][] SHEET_ROLES;
    static {
        List<String[]> l = new ArrayList<>();
        l.add(new String[]{"side", "side"});
        l.add(new String[]{"kind", "kind|rowtype"});
        l.add(new String[]{"service", "service|servicename|api|apiname"});
        l.add(new String[]{"value", ".*sample.*|.*example.*|value"});
        l.addAll(Arrays.asList(FIELD_ROLES));
        SHEET_ROLES = l.toArray(new String[0][]);
    }

    /**
     * Field rows from a sheet (pasted Excel cells, CSV, or .xlsx): columns by the header row when there is one,
     * otherwise in the order Field path, Description, Required, Data type, Size, Remarks. Empty cells stay empty.
     */
    static List<Map<String, String>> fromGrid(List<List<String>> grid, String side) {
        List<Map<String, String>> out = new ArrayList<>();
        // one sheet with REQUEST ... and RESPONSE ... title rows (e.g. a backend sheet): only the block of this side
        if (!side.isEmpty()) {
            int from = -1, to = grid.size();
            for (int i = 0; i < grid.size(); i++) {
                List<String> filled = new ArrayList<>();
                for (String c : grid.get(i)) if (!c.trim().isEmpty()) filled.add(c.trim());
                if (filled.size() != 1) continue;
                String n = norm(filled.get(0));
                boolean isReq = n.matches("(request|req|input)(?!.*response).*"), isRes = n.matches("(response|res|output|reply).*");
                if (!isReq && !isRes) continue;
                boolean mine = side.startsWith("req") ? isReq : isRes;
                if (mine && from < 0) from = i + 1;
                else if (!mine && from >= 0) { to = i; break; }
            }
            if (from >= 0) grid = new ArrayList<>(grid.subList(from, to));
        }
        int start = 0;
        while (start < grid.size() && String.join("", grid.get(start)).trim().isEmpty()) start++;
        if (start >= grid.size()) return out;
        // the header row can be below a title: look in the first rows
        for (int h = start; h < Math.min(grid.size(), start + 15); h++) {
            Map<String, Integer> hr = roles(grid.get(h), SHEET_ROLES);
            if (hr.containsKey("name") && hr.size() >= 3 && !grid.get(h).get(hr.get("name")).contains("/")) { start = h; break; }
        }
        Map<String, Integer> r = roles(grid.get(start), SHEET_ROLES);
        if (r.containsKey("name") && r.size() >= 2) {
            start++;
            // Data type and Size swapped by the header names? Then go by the content.
            Integer tc = r.get("type"), sc = r.get("size");
            if (tc != null && sc != null && share(grid, start, tc, NUM) > 0.5 && share(grid, start, sc, TYPE) > 0.5) { r.put("type", sc); r.put("size", tc); }
        } else r = guessColumns(grid, start);
        // a dot is a level only when the part before it is a row of its own (party, party.name);
        // otherwise it is part of the name, like an underscore (ORDERING.NAME -> OrderingName)
        Set<String> names = new HashSet<>();
        Integer nc0 = r.get("name");
        if (nc0 != null) for (int i = start; i < grid.size(); i++) if (nc0 < grid.get(i).size()) names.add(grid.get(i).get(nc0).replaceAll("\\s+", "").toLowerCase());
        Integer sc0 = r.get("size");
        // a backend sheet with "Numeric 8" / "Alphanumeric 140" in one Type & Length cell: ESB type String, size = the number
        boolean backendTypes = false;
        Integer tc0 = r.get("type");
        if (tc0 != null) for (int i = start; i < grid.size(); i++) {
            String tv = tc0 < grid.get(i).size() ? grid.get(i).get(tc0).replaceAll("\\s+", " ").trim() : "";
            // "Numeric(8)", "Numeric 8", "Alpha Numeric", "Alphanumeric 140": types of a backend sheet
            if (tv.matches("(?i)^(alpha ?num\\w*|numeric|number|amount|date|time|timestamp|date timestamp|text|char|an|n)\\b.*\\d+.*") || tv.matches("(?i)^alpha ?num.*")) { backendTypes = true; break; }
        }
        for (int i = start; i < grid.size(); i++) {
            List<String> row = grid.get(i);
            if (String.join("", row).trim().isEmpty()) continue;
            Map<String, String> f = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> e : r.entrySet()) f.put(e.getKey(), e.getValue() < row.size() ? row.get(e.getValue()).trim() : "");
            if (!side.isEmpty() && !f.getOrDefault("side", "").isEmpty() && !f.get("side").toLowerCase().startsWith(side.substring(0, 3).toLowerCase())) continue;
            String path = f.getOrDefault("name", "").replaceAll("\\s+", "");
            if (path.isEmpty()) continue;
            // a section row such as "Header" or "Details" (only one cell filled) is not a field
            int filled = 0;
            for (String c : row) if (!c.trim().isEmpty()) filled++;
            if (filled == 1 && !f.containsKey("kind") && path.matches("[A-Za-z ]+") && r.size() >= 3) continue;
            // "Alphanumeric 140" in one Type & Length cell: type and size
            if (sc0 == null || backendTypes) {
                String tcell = f.getOrDefault("type", "").replaceAll("\\s+", " ").trim();
                Matcher tl = Pattern.compile("^(.*?[A-Za-z])\\s*(\\d+)\\s*(\\(.*\\))?$").matcher(tcell);
                if (backendTypes) {
                    Matcher num = Pattern.compile("(\\d+)").matcher(tcell);
                    String own = f.getOrDefault("size", "").trim();
                    Matcher ownNum = Pattern.compile("(\\d+)").matcher(own);
                    f.put("size", ownNum.find() ? ownNum.group(1) : num.find() ? num.group(1) : "");
                    if (!norm(tcell).matches("object|group|array|list")) f.put("type", cfg("spec.backend.esbType"));
                } else if (tl.matches()) { f.put("type", tl.group(1).trim()); f.put("size", tl.group(2)); }
            }
            String rq = norm(f.getOrDefault("req", ""));
            if (rq.matches("y|yes")) f.put("req", "M"); else if (rq.matches("n|no")) f.put("req", "O");
            boolean levels = false;
            String low = path.toLowerCase();
            for (int k = low.indexOf('.'); k > 0; k = low.indexOf('.', k + 1)) if (names.contains(low.substring(0, k))) { levels = true; break; }
            String esb = levels ? path.replace('.', '/') : path;
            f.put("backend", levels ? path.replace('.', '/') : path);
            f.put("path", "group".equalsIgnoreCase(f.getOrDefault("kind", "")) ? path : properPath(esb));
            if ("group".equalsIgnoreCase(f.getOrDefault("kind", ""))) f.put("kind", "group");
            out.add(f);
        }
        return out;
    }

    // =====================================================================
    // API: backend field sheet (e.g. a T24 Excel sheet from the backend team) -> backend samples 2 and 3
    // =====================================================================

    static class BField { String name, section = "", type = "", len = "", req = "", multi = "", desc = "", valid = ""; }

    static Map<String, Object> backendSheet(Map<String, Object> in) throws Exception {
        byte[] xb = Base64.getDecoder().decode(str(in, "data"));
        if (xb.length > 4 && (xb[0] & 0xFF) == 0xD0 && (xb[1] & 0xFF) == 0xCF) throw new IllegalArgumentException("This is an old Excel (.xls) file. In Excel use File > Save As > Excel Workbook (.xlsx), then upload that.");
        Map<String, List<List<String>>> sheets = readXlsxSheets(xb);
        Map<String, List<BField>> sides = new LinkedHashMap<>();
        sides.put("request", new ArrayList<>()); sides.put("response", new ArrayList<>());
        List<String> notes = new ArrayList<>();
        for (Map.Entry<String, List<List<String>>> sh : sheets.entrySet()) {
            String sn = norm(sh.getKey());
            String side = sn.matches(".*(response|resp|res|output|reply).*") ? "response" : sn.matches(".*(request|req|input).*") ? "request" : "";
            Map<String, Integer> cols = null;
            String section = "";
            for (List<String> row : sh.getValue()) {
                List<String> filled = new ArrayList<>();
                for (String c : row) if (!c.trim().isEmpty()) filled.add(c.trim());
                if (filled.isEmpty()) continue;
                String one = filled.size() == 1 ? norm(filled.get(0)) : "";
                // a title row such as "RESPONSE - PAYMENT POSTING" starts a table of that side
                if (filled.size() == 1 && one.matches("(request|response|req|res|input|output).*")) {
                    side = one.matches("(response|res|output).*") ? "response" : "request"; cols = null; section = ""; continue;
                }
                Map<String, Integer> hr = new LinkedHashMap<>();
                for (int c = 0; c < row.size(); c++) {
                    String h = norm(row.get(c));
                    if (h.isEmpty()) continue;
                    if (h.matches("fieldname|name|tag|tagname|field|t24field|t24fieldname") && !hr.containsKey("name")) hr.put("name", c);
                    else if (h.matches(".*(label).*") && !hr.containsKey("label")) hr.put("label", c);
                    else if (h.matches(".*(type|format).*") && !hr.containsKey("type")) hr.put("type", c);
                    else if (h.matches(".*(length|size).*") && !hr.containsKey("len")) hr.put("len", c);
                    else if (h.matches(".*(mand|required|optional|mo).*") && !hr.containsKey("req")) hr.put("req", c);
                    else if (h.matches(".*(multi|subvalue|classification).*") && !hr.containsKey("multi")) hr.put("multi", c);
                    else if (h.matches(".*(validation|rule|remark|comment).*") && !hr.containsKey("valid")) hr.put("valid", c);
                    else if (h.matches(".*(desc|meaning).*") && !hr.containsKey("desc")) hr.put("desc", c);
                }
                if (hr.containsKey("name") && hr.size() >= 3) { cols = hr; section = ""; if (side.isEmpty()) side = sides.get("request").isEmpty() ? "request" : "response"; continue; }
                if (cols == null) continue;
                if (filled.size() == 1 && (cols.get("name") >= row.size() || !row.get(cols.get("name")).trim().equals(filled.get(0)) || !filled.get(0).matches("[A-Z0-9_.]+"))) { section = filled.get(0); continue; }
                BField f = new BField();
                f.name = cell(row, cols.get("name")).replaceAll("\\s+", "");
                if (f.name.isEmpty()) continue;
                f.section = section;
                String ty = cell(row, cols.get("type")).replaceAll("\\s+", " ").trim();
                Matcher tl = Pattern.compile("^(.*?)\\s*(\\d+)\\s*(\\(.*\\))?$").matcher(ty);
                if (tl.matches() && !tl.group(1).isEmpty()) { f.type = tl.group(1).trim(); f.len = tl.group(2); } else f.type = ty;
                if (!cell(row, cols.get("len")).isEmpty()) f.len = cell(row, cols.get("len"));
                String rq = norm(cell(row, cols.get("req")));
                f.req = rq.matches("y|yes|m|mandatory|required") ? "M" : rq.isEmpty() ? "" : "O";
                f.multi = cell(row, cols.get("multi"));
                f.desc = cell(row, cols.get("desc")).replaceAll("\\s+", " ");
                f.valid = cell(row, cols.get("valid")).replaceAll("\\s+", " ");
                sides.get(side.isEmpty() ? "request" : side).add(f);
            }
        }
        if (sides.get("request").isEmpty() && sides.get("response").isEmpty())
            throw new IllegalArgumentException("No backend fields found. The sheet needs a header row with Field Name (and Type, Mandatory or Description), and REQUEST / RESPONSE title rows or sheets named Request and Response.");
        boolean groups = AceGenerator.bool(in, "groups");
        Map<String, String> clientVals = new HashMap<>();
        for (String k : Arrays.asList("clientReq", "clientRes")) {
            String t = str(in, k).trim();
            if (t.startsWith("{")) try { collectValuesKeyed(AceGenerator.Json.parse(t), clientVals); } catch (Exception ignore) { }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        int[] counter = {1};
        Map<String, String> echo = new HashMap<>();   // request values, for response fields that echo them back
        for (String side : Arrays.asList("request", "response")) {
            List<BField> fl = sides.get(side);
            if (fl.isEmpty()) continue;
            String root = str(in, side.equals("request") ? "reqRoot" : "resRoot").trim();
            if (root.isEmpty()) root = side.equals("request") ? "Request" : "Response";
            int matched = 0;
            StringBuilder x = new StringBuilder("<" + root + ">\n");
            String open = null;
            List<String> mand = new ArrayList<>(), multi = new ArrayList<>();
            for (BField f : fl) {
                if (groups && !f.section.isEmpty() && !f.section.equals(open)) {
                    if (open != null) x.append("  </").append(xmlName(open)).append(">\n");
                    open = f.section;
                    x.append("  <").append(xmlName(open)).append(">\n");
                }
                String ind = groups && open != null ? "    " : "  ";
                String v = clientVals.get(norm(f.name));
                if (v == null) v = clientVals.get(norm(f.name) + "s");   // ReplyCodes for REPLY.CODE
                if (v == null && norm(f.name).endsWith("s")) v = clientVals.get(norm(f.name).replaceFirst("s$", ""));
                if (v != null) matched++;
                else if (side.equals("response") && norm(f.valid + f.desc).contains("echo") && echo.containsKey(f.name)) v = echo.get(f.name);
                else v = dummy(f, counter);
                if (side.equals("request")) echo.putIfAbsent(f.name, v);
                int times = norm(f.multi).startsWith("multi") ? 2 : 1;
                for (int k = 0; k < times; k++) x.append(ind).append("<").append(xmlName(f.name)).append(">").append(xmlText(k == 0 ? v : clientVals.getOrDefault(norm(f.name) + "#2", clientVals.getOrDefault(norm(f.name) + "s#2", v + "2")))).append("</").append(xmlName(f.name)).append(">\n");
                if (f.req.equals("M")) mand.add(f.name);
                if (times > 1) multi.add(f.name);
            }
            if (open != null) x.append("  </").append(xmlName(open)).append(">\n");
            x.append("</").append(root).append(">");
            String xml = x.toString();
            // fields go in place of <!--FIELDS--> when the current sample has one (e.g. a SOAP envelope)
            String cur = str(in, side.equals("request") ? "reqText" : "resText");
            if (cur.contains("<!--FIELDS-->")) {
                String inner = xml.substring(xml.indexOf('>') + 2, xml.lastIndexOf("</"));
                xml = cur.replace("<!--FIELDS-->", inner.trim());
            }
            out.put(side.equals("request") ? "backendReq" : "backendRes", xml);
            notes.add((side.equals("request") ? "Backend request" : "Backend response") + ": " + fl.size() + " fields" + (matched > 0 ? ", " + matched + " with the same value as the client sample (so Build draft mapping can match them)" : "")
                + (multi.isEmpty() ? "" : ", multi value written twice: " + String.join(", ", multi)) + ".");
            if (side.equals("request")) out.put("mandatory", mand);
            if (side.equals("response")) {
                for (BField f : fl) {
                    Matcher sm = Pattern.compile("(?i)(\\w+)\\s*[-=:]\\s*success").matcher(f.valid + " " + f.desc);
                    if (sm.find() && !out.containsKey("statusField")) { out.put("statusField", f.name); out.put("successValue", sm.group(1)); }
                    if (!out.containsKey("replyField") && (norm(f.desc).contains("errorcode") || norm(f.name).contains("replycode"))) out.put("replyField", f.name);
                }
                if (out.containsKey("statusField")) notes.add("Status field " + out.get("statusField") + ", success value " + out.get("successValue") + " (from its validation text).");
            }
        }
        out.put("notes", notes);
        return out;
    }

    static String cell(List<String> row, Integer c) { return c == null || c >= row.size() ? "" : row.get(c).trim(); }

    static String xmlName(String n) { String x = n.replaceAll("[^A-Za-z0-9_.\\-]", "_"); return x.matches("^[A-Za-z_].*") ? x : "_" + x; }

    static String xmlText(String v) { return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    static void collectValues(Object o, Map<String, String> out) {
        if (o instanceof Map) for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map || v instanceof List) collectValues(v, out);
            else if (v != null) out.putIfAbsent(norm(String.valueOf(e.getKey())), String.valueOf(v));
        }
        else if (o instanceof List) for (Object v : (List<?>) o) collectValues(v, out);
    }

    static void collectValuesKeyed(Object o, Map<String, String> out) {
        if (!(o instanceof Map)) { collectValues(o, out); return; }
        for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
            Object v = e.getValue();
            if (v instanceof List && !((List<?>) v).isEmpty() && !(((List<?>) v).get(0) instanceof Map) && !(((List<?>) v).get(0) instanceof List))
{ out.putIfAbsent(norm(String.valueOf(e.getKey())), String.valueOf(((List<?>) v).get(0)));   // a list of plain values: its first two values
                  if (((List<?>) v).size() > 1) out.putIfAbsent(norm(String.valueOf(e.getKey())) + "#2", String.valueOf(((List<?>) v).get(1))); }
            else if (v instanceof Map || v instanceof List) collectValuesKeyed(v, out);
            else if (v != null) out.putIfAbsent(norm(String.valueOf(e.getKey())), String.valueOf(v));
        }
    }

    /** A different dummy value for each field, by its type and length (dates as today, timestamps in the format its validation gives). */
    static String dummy(BField f, int[] counter) {
        int n = counter[0]++;
        String t = norm(f.type);
        int len = 0;
        try { len = Integer.parseInt(f.len.trim()); } catch (Exception ignore) { }
        Matcher sv = Pattern.compile("(?i)(\\w+)\\s*[-=:]\\s*success").matcher(f.valid + " " + f.desc);
        if (sv.find()) return sv.group(1);
        if (t.contains("time")) {
            Matcher fm = Pattern.compile("([MDYHS]{2}[/\\-.: ]?)+[A-Za-z]*").matcher(f.valid.toUpperCase(Locale.ROOT));
            String jf = "yyyyMMddHHmmss";
            if (fm.find()) {
                String g = f.valid.substring(fm.start(), fm.end());
                jf = g.replaceFirst("(?i)HH:MM", "HH:mm").replaceAll("(?i)DD", "dd").replaceAll("(?i)YYYY", "yyyy").replaceAll("(?i)YY", "yy").replaceAll("SS", "ss").replaceAll("(?i)mmm$", "SSS");
            }
            try { return new SimpleDateFormat(jf, Locale.ENGLISH).format(new Date()); } catch (Exception e) { return new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()); }
        }
        if (t.contains("date")) return new SimpleDateFormat("yyyyMMdd").format(new Date());
        if (t.startsWith("num") || t.equals("n") || t.contains("int") || t.contains("amount") || t.contains("decimal")) {
            String d = String.valueOf(n);
            return len > 0 && d.length() > len ? d.substring(d.length() - len) : d;
        }
        String v = "T" + String.format("%03d", n);
        if (len > 0 && v.length() > len) v = len >= 2 ? v.substring(0, 1) + v.substring(v.length() - len + 1) : String.valueOf(n % 10);
        return v;
    }

    static final Pattern NUM = Pattern.compile("^\\d+([.,]\\d+)?$");
    static final Pattern MO = Pattern.compile("(?i)^(m|o|c|mandatory|optional|conditional|y|n|yes|no|required)$");
    static final Pattern TYPE = Pattern.compile("(?i)^(string|str|text|number|numeric|num|integer|int|long|short|decimal|double|float|amount|boolean|bool|date|datetime|time|timestamp|object|array|list|alphanumeric|an|n|a|char|character|varchar|varchar2|byte|binary|base64)$");
    static final Pattern PATH = Pattern.compile("^[A-Za-z_][A-Za-z0-9_\\-]*([/.][A-Za-z_][A-Za-z0-9_\\-]*(\\[\\])?)*(\\[\\])?$");

    /** Share of the non-empty cells of a column that match a pattern. */
    static double share(List<List<String>> grid, int from, int col, Pattern p) {
        int n = 0, hit = 0;
        for (int i = from; i < grid.size(); i++) {
            List<String> row = grid.get(i);
            if (col >= row.size() || row.get(col).trim().isEmpty()) continue;
            n++;
            if (p.matcher(row.get(col).trim()).matches()) hit++;
        }
        return n == 0 ? 0 : (double) hit / n;
    }

    /** Without a header row: which column is which, from what the cells hold. */
    static Map<String, Integer> guessColumns(List<List<String>> grid, int from) {
        int cols = 0;
        for (int i = from; i < grid.size(); i++) cols = Math.max(cols, grid.get(i).size());
        Map<String, Integer> r = new LinkedHashMap<>();
        Set<Integer> used = new HashSet<>();
        Object[][] wanted = {{"name", PATH}, {"req", MO}, {"type", TYPE}, {"size", NUM}};
        for (Object[] w : wanted) {
            int best = -1;
            double bestShare = 0.5;
            for (int c = 0; c < cols; c++) {
                if (used.contains(c)) continue;
                double sh = share(grid, from, c, (Pattern) w[1]);
                if (sh > bestShare || (w[0].equals("name") && best < 0 && sh >= bestShare)) { bestShare = sh; best = c; }
            }
            if (best >= 0) { r.put((String) w[0], best); used.add(best); }
        }
        // the longest texts are the description, the next text column the remarks
        List<int[]> text = new ArrayList<>();
        for (int c = 0; c < cols; c++) {
            if (used.contains(c)) continue;
            int len = 0, n = 0;
            for (int i = from; i < grid.size(); i++) { List<String> row = grid.get(i); if (c < row.size() && !row.get(c).trim().isEmpty()) { len += row.get(c).trim().length(); n++; } }
            if (n > 0) text.add(new int[]{c, len / n, n});
        }
        text.sort((a, b) -> b[2] != a[2] ? b[2] - a[2] : b[1] - a[1]);
        if (!text.isEmpty()) r.put("desc", text.get(0)[0]);
        if (text.size() > 1) r.put("remarks", text.get(1)[0]);
        if (!r.containsKey("name")) {
            String[] order = {"name", "desc", "req", "type", "size", "remarks"};
            r = new LinkedHashMap<>();
            for (int i = 0; i < order.length; i++) r.put(order[i], i);
        }
        return r;
    }

    /** The sheet to use: one named for the side (Request/Response) that has field rows, else the first with field rows. */
    static String pickSheet(Map<String, List<List<String>>> sheets, String side) {
        String sideWord = side.toLowerCase().startsWith("res") ? "res|response|output" : "req|request|input";
        String first = null;
        for (Map.Entry<String, List<List<String>>> e : sheets.entrySet()) {
            boolean has = !fromGrid(e.getValue(), "").isEmpty();
            if (!has) continue;
            if (first == null) first = e.getKey();
            if (e.getKey().toLowerCase().matches(".*\\b?(" + sideWord + ").*")) return e.getKey();
        }
        return first != null ? first : sheets.keySet().iterator().next();
    }

    /** First sheet of an .xlsx file as rows of cell texts. */
    static List<List<String>> readXlsx(byte[] bytes) throws Exception {
        return readXlsxSheets(bytes).values().iterator().next();
    }

    /** Every sheet of an .xlsx file, by name, in workbook order. */
    static Map<String, List<List<String>>> readXlsxSheets(byte[] bytes) throws Exception {
        Map<String, byte[]> parts = new HashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) if (!e.isDirectory()) parts.put(e.getName(), z.readAllBytes());
        }
        if (!parts.containsKey("xl/workbook.xml")) throw new IllegalArgumentException("Not an Excel (.xlsx) file.");
        final String S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
        List<String> shared = new ArrayList<>();
        if (parts.containsKey("xl/sharedStrings.xml")) {
            Document ss = Docx.parse(parts.get("xl/sharedStrings.xml"));
            NodeList sis = ss.getElementsByTagNameNS(S, "si");
            for (int i = 0; i < sis.getLength(); i++) {
                StringBuilder b = new StringBuilder();
                NodeList ts = ((Element) sis.item(i)).getElementsByTagNameNS(S, "t");
                for (int k = 0; k < ts.getLength(); k++) b.append(ts.item(k).getTextContent());
                shared.add(b.toString());
            }
        }
        Document wb = Docx.parse(parts.get("xl/workbook.xml"));
        NodeList rl = parts.containsKey("xl/_rels/workbook.xml.rels") ? Docx.parse(parts.get("xl/_rels/workbook.xml.rels")).getElementsByTagNameNS(PR, "Relationship") : null;
        Map<String, List<List<String>>> out = new LinkedHashMap<>();
        NodeList sheetEls = wb.getElementsByTagNameNS(S, "sheet");
        for (int si = 0; si < sheetEls.getLength(); si++) {
        Element sheet = (Element) sheetEls.item(si);
        String rid = sheet.getAttributeNS(R, "id"), target = "worksheets/sheet" + (si + 1) + ".xml";
        if (rl != null) for (int i = 0; i < rl.getLength(); i++) if (((Element) rl.item(i)).getAttribute("Id").equals(rid)) target = ((Element) rl.item(i)).getAttribute("Target");
        String path = target.startsWith("/") ? target.substring(1) : "xl/" + target;
        byte[] wsBytes = parts.get(Paths.get(path).normalize().toString().replace('\\', '/'));
        if (wsBytes == null) continue;
        Document ws = Docx.parse(wsBytes);
        List<List<String>> grid = new ArrayList<>();
        NodeList rows = ws.getElementsByTagNameNS(S, "row");
        for (int i = 0; i < rows.getLength(); i++) {
            Element row = (Element) rows.item(i);
            List<String> cells = new ArrayList<>();
            NodeList cs = row.getElementsByTagNameNS(S, "c");
            for (int k = 0; k < cs.getLength(); k++) {
                Element c = (Element) cs.item(k);
                String ref = c.getAttribute("r").replaceAll("\\d", "");
                int col = 0;
                for (char ch : ref.toCharArray()) col = col * 26 + (Character.toUpperCase(ch) - 'A' + 1);
                col = Math.max(0, col - 1);
                String t = c.getAttribute("t"), v = "";
                NodeList vs = c.getElementsByTagNameNS(S, "v");
                if ("s".equals(t) && vs.getLength() > 0) { int ix = Integer.parseInt(vs.item(0).getTextContent().trim()); v = ix < shared.size() ? shared.get(ix) : ""; }
                else if ("inlineStr".equals(t)) { NodeList ts = c.getElementsByTagNameNS(S, "t"); StringBuilder b = new StringBuilder(); for (int q = 0; q < ts.getLength(); q++) b.append(ts.item(q).getTextContent()); v = b.toString(); }
                else if (vs.getLength() > 0) { v = vs.item(0).getTextContent(); if (v.matches("-?\\d+\\.0")) v = v.substring(0, v.length() - 2); }
                while (cells.size() < col) cells.add("");
                cells.add(v);
            }
            grid.add(cells);
        }
        out.put(sheet.getAttribute("name"), grid);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("No sheets found in the Excel file.");
        return out;
    }

    /** Pasted Excel cells (tab separated; cells with line breaks come in quotes) or CSV text. */
    static List<Map<String, String>> fromExcel(String text, String side) {
        String first = text.split("\\r?\\n", 2)[0];
        char sep = first.indexOf('\t') >= 0 ? '\t' : first.indexOf(';') >= 0 && first.indexOf(',') < 0 ? ';' : ',';
        return fromGrid(parseDelimited(text, sep), side);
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
        f.put("path", properPath(path));
        f.put("backend", path);
        f.put("value", value);
        return f;
    }

    /** Field list to table rows: root group row, a group row before each repeating group, then the fields. */
    static List<Object> toRows(List<Map<String, String>> fl, String root, List<Object> cols) { return toRows(fl, root, cols, true); }

    /** defaults: fill an empty Required / Data type with the default (for fields from a sample message, which has none). */
    /** Conventions of the pattern service for this request: {data type default, root group text}; empty = settings. */
    static final ThreadLocal<String[]> CONV = ThreadLocal.withInitial(() -> new String[]{"", ""});

    static List<Object> toRows(List<Map<String, String>> fl, String root, List<Object> cols, boolean defaults) {
        String dash = " " + cfg("spec.group.dash") + " ";
        String[] conv = CONV.get();
        String typeDefault = conv[0].isEmpty() ? cfg("spec.type.default") : conv[0];
        String groupOnce = conv[1].isEmpty() ? dash + cfg("spec.group.once") : conv[1];
        List<Object> rows = new ArrayList<>();
        rows.add(AceGenerator.map("kind", "group", "cells", new ArrayList<>(Collections.singletonList(root + groupOnce))));
        Set<String> groups = new HashSet<>();
        for (Map<String, String> f : fl) {
            if ("group".equals(f.get("kind"))) {
                String gt = f.get("path").trim();
                if (gt.isEmpty() || norm(gt).startsWith(norm(root + cfg("spec.group.once"))) || norm(gt).equals(norm(root + groupOnce))) continue;
                groups.add(gt.split("\\s*[\\u2013\\u2014]\\s*|\\s+-\\s+")[0].trim());
                rows.add(AceGenerator.map("kind", "group", "cells", new ArrayList<>(Collections.singletonList(gt))));
                continue;
            }
            String p = f.get("path").replaceAll("^/+", "");
            // a path under another root (e.g. from another service's sheet) gets this service's root
            if (!root.isEmpty() && !p.startsWith(root + "/") && p.contains("/")) {
                String firstSeg = p.substring(0, p.indexOf('/'));
                if (firstSeg.matches("(?i).*(req|res|request|response)") && !firstSeg.equals(root)) p = root + p.substring(firstSeg.length());
            }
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
            List<String> hs = new ArrayList<>();
            for (Object c : cols) { hs.add(String.valueOf(c)); cells.add(""); }
            Map<String, Integer> rl = roles(hs, FIELD_ROLES);
            boolean typeWithSize = rl.containsKey("type") && !rl.containsKey("size") && norm(hs.get(rl.get("type"))).matches(".*(length|size|len).*");
            for (Map.Entry<String, Integer> e : rl.entrySet()) {
                String role = e.getKey(), v = "";
                if (role.equals("name")) v = name;
                else if (role.equals("req")) v = f.getOrDefault("req", "").isEmpty() && defaults ? cfg("spec.required.default") : f.getOrDefault("req", "");
                else if (role.equals("type")) {
                    v = f.getOrDefault("type", "").isEmpty() && defaults ? typeDefault : f.getOrDefault("type", "");
                    String sz = f.getOrDefault("size", "").trim();
                    String st = conv.length > 2 && conv[2] != null && !conv[2].isEmpty() ? conv[2] : "(";
                    if (typeWithSize && !sz.isEmpty() && !v.contains("(")) v = v.isEmpty() ? sz : v + st + sz + ")";
                }
                else if (!role.equals("sno")) v = f.getOrDefault(role, "");
                cells.set(e.getValue(), v);
            }
            rows.add(AceGenerator.map("kind", "field", "cells", cells, "value", f.getOrDefault("value", ""), "backend", f.getOrDefault("backend", "")));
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
        if (in.containsKey("fromRequest")) return headersFromMessages(str(in, "fromRequest"), str(in, "fromResponse"), str(in, "fromError"));
        if (in.containsKey("text")) {
            String t = str(in, "text");
            Map<String, Object> m = asMap(AceGenerator.Json.parse(t));
            for (String k : Arrays.asList("request", "response", "error")) if (!(m.get(k) instanceof Map)) throw new IllegalArgumentException("The header templates need request, response and error objects.");
            Files.write(headersFile(), t.getBytes(StandardCharsets.UTF_8));
            return AceGenerator.map("ok", true, "text", t);
        }
        return AceGenerator.map("text", Files.exists(headersFile()) ? new String(Files.readAllBytes(headersFile()), StandardCharsets.UTF_8) : DEFAULT_HEADERS);
    }

    /**
     * Header templates from real messages: the first object whose name ends in "header" in each message is kept as
     * it is, with the service name and provider ID turned into {SERVICE} and {PROVIDER}. Not saved until you save.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> headersFromMessages(String req, String res, String err) {
        Map<String, Object> out = new LinkedHashMap<>();
        String[][] parts = {{"request", req}, {"response", res}, {"error", err}};
        List<String> notes = new ArrayList<>();
        for (String[] p : parts) {
            if (p[1].trim().isEmpty()) continue;
            Object o;
            try { o = AceGenerator.Json.parse(p[1].trim()); } catch (Exception e) { throw new IllegalArgumentException("The " + p[0] + " message is not valid JSON: " + e.getMessage()); }
            Map<String, Object> top = asMap(o);
            if (top.size() == 1 && top.values().iterator().next() instanceof Map) top = asMap(top.values().iterator().next());
            String svc = "";
            Map<String, Object> header = null;
            String hk = null;
            for (Map.Entry<String, Object> e : top.entrySet()) if (e.getKey().toLowerCase().endsWith("header") && e.getValue() instanceof Map) { hk = e.getKey(); header = asMap(e.getValue()); break; }
            if (header == null) throw new IllegalArgumentException("No ...Header object found in the " + p[0] + " message.");
            Object templ = placeholders(header, asMap(o).keySet().iterator().next().replaceAll("(?i)(Req|Res|Request|Response)$", ""));
            Map<String, Object> wrap = new LinkedHashMap<>();
            wrap.put(hk, templ);
            out.put(p[0], wrap);
            notes.add(p[0] + ": " + hk);
        }
        if (!out.containsKey("request") || !out.containsKey("response")) throw new IllegalArgumentException("Paste at least a request and a success response.");
        if (!out.containsKey("error")) {
            out.put("error", out.get("response"));
            notes.add("error: same as the response header (paste an error response to have its ErrorDetails)");
        }
        return AceGenerator.map("text", AceGenerator.Json.write(out), "notes", notes);
    }

    @SuppressWarnings("unchecked")
    static Object placeholders(Object v, String service) {
        if (v instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) {
                Object x = placeholders(e.getValue(), service);
                String k = norm(e.getKey());
                if (!(x instanceof Map) && !(x instanceof List)) {
                    if (k.contains("providerid")) x = "{PROVIDER}";
                    else if (x instanceof String && !service.isEmpty() && ((String) x).equals(service)) x = "{SERVICE}";
                }
                m.put(e.getKey(), x);
            }
            return m;
        }
        if (v instanceof List) { List<Object> l = new ArrayList<>(); for (Object x : (List<Object>) v) l.add(placeholders(x, service)); return l; }
        return v;
    }

    static Map<String, Object> headerTemplates() throws Exception {
        String t = Files.exists(headersFile()) ? new String(Files.readAllBytes(headersFile()), StandardCharsets.UTF_8) : DEFAULT_HEADERS;
        return asMap(AceGenerator.Json.parse(t));
    }

    // =====================================================================
    // API: generate the next version
    // =====================================================================

    static Map<String, Object> generate(Map<String, Object> in) throws Exception {
        NOW.set(new Date());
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
        for (Map<String, Object> m : svcs) {
            if (str(m, "mode").equals("update")) continue;
            for (String side : Arrays.asList("request", "response")) {
                Map<String, Object> t = asMap(m.get(side));
                if (asList(t.get("cols")).isEmpty() && !asList(t.get("rows")).isEmpty())
                    throw new IllegalArgumentException(str(m, "name") + ": the " + side + " table has no columns, because no " + side + " table was found in the service section to copy. Nothing was written. Check 1. Document.");
            }
        }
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
            // an empty change description is written like the earlier history rows, e.g. "Added new API <name>"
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
                else if (max == null) {
                    sectionNos.add("");
                    if (s.history != null && roles(s.history, HISTORY_ROLES).containsKey("sections")) warn.add("No section numbers in the version history, so Affected Sections for " + str(m, "name") + " is empty.");
                }
                else { max = new int[]{max[0], max[1] + 1}; sectionNos.add(max[0] + "." + max[1]); }
            } else sectionNos.add(given.isEmpty() ? s.sectionOf(str(m, "name").trim()) : given);
        }

        CODES.set(docCodes(s, log));
        // 0. cover page: "Version: 1.2" -> the new version
        coverVersion(s, version, log);
        // 1. version history row
        if (s.history == null) warn.add("No version history table found: the history row was not added.");
        else {
            Map<String, Integer> hr = roles(s.history, HISTORY_ROLES);
            List<String> dates = new ArrayList<>();
            for (String[] r : s.historyRows()) dates.add(r[1]);
            String fmt = dateFormat(dates);
            Element nr = newRow(s.history);
            List<Element> cells = kids(nr, "tc");
            boolean svcCol = hr.containsKey("services");
            List<String> names = new ArrayList<>(), reasons = new ArrayList<>();
            // how earlier rows name a service in the change text, e.g. "Added new API GetPayorderDetails"
            String newPrefix = "";
            if (!svcCol) {
                Set<String> known = new HashSet<>();
                for (Map<String, Object> sec : s.sections) known.add(norm((String) sec.get("name")));
                for (String[] r : s.historyRows()) {
                    Matcher pm = Pattern.compile("^(.*?\\s)([A-Za-z][A-Za-z0-9_]+)\\.?$").matcher(r[3].trim());
                    if (pm.matches() && (known.contains(norm(pm.group(2))) || pm.group(2).matches(".*[a-z].*[A-Z].*")) && norm(pm.group(1)).matches(".*(new|add).*")) newPrefix = pm.group(1);
                }
            }
            for (Map<String, Object> m : svcs) {
                String n = str(m, "name").trim(), ch = str(m, "change").trim();
                boolean isNew = !str(m, "mode").equals("update");
                if (!svcCol && !ch.toLowerCase().contains(n.toLowerCase()) && (ch.isEmpty() || norm(ch).matches("(new|added?|newly)?(service|api)?(added|new|created)?(service|api)?")))
                    ch = isNew ? (newPrefix.isEmpty() ? "Added new API " : newPrefix) + n : (ch.isEmpty() ? "Updated API " + n : ch);
                if (ch.isEmpty()) ch = isNew ? "Added new API" : "Updated";
                names.add(n);
                if (svcCol) reasons.add(svcs.size() == 1 ? ch : n + ": " + ch);
                else reasons.add(ch.toLowerCase().contains(n.toLowerCase()) ? ch : n + " - " + ch);
            }
            List<String> secs = new ArrayList<>();
            for (String x : sectionNos) if (!x.isEmpty()) secs.add(x);
            String date = new SimpleDateFormat(fmt, Locale.ENGLISH).format(new Date());
            Map<String, String> values = new LinkedHashMap<>();
            values.put("version", version); values.put("date", date); values.put("services", String.join("\n", names));
            values.put("reason", String.join("\n", reasons)); values.put("sections", String.join(", ", secs)); values.put("by", by);
            values.put("reviewedBy", ""); values.put("reviewDate", "");
            Set<Integer> filled = new HashSet<>();
            for (Map.Entry<String, Integer> e : hr.entrySet())
                if (e.getValue() < cells.size()) { setCellText(cells.get(e.getValue()), values.getOrDefault(e.getKey(), "")); filled.add(e.getValue()); }
            for (int c = 0; c < cells.size(); c++) if (!filled.contains(c) && !cellText(cells.get(c)).isEmpty()) setCellText(cells.get(c), "");
            log.add("Version history: added " + version + ", " + date + " (format " + fmt + "), " + String.join(" / ", names)
                + (hr.containsKey("sections") ? ", sections " + String.join(", ", secs) : "") + ", by " + by + ".");
        }

        // 2. API list: one row per new service
        Map<String, Object> hdr = headerTemplates();
        Element lastHeading = s.sections.isEmpty() ? null : (Element) s.sections.get(s.sections.size() - 1).get("el");
        List<Element> insertAfter = lastHeading == null ? null : s.block(lastHeading);
        final List<Element> lastBlock = insertAfter;
        final String tocAnchor = lastHeading == null ? "" : (String) s.sections.get(s.sections.size() - 1).get("name");
        List<List<Element>> newBlocks = new ArrayList<>();
        List<Map<String, Object>> samplesOut = new ArrayList<>();
        for (int i = 0; i < svcs.size(); i++) {
            Map<String, Object> m = svcs.get(i);
            String name = str(m, "name").trim();
            if (str(m, "mode").equals("update")) continue;
            if (s.apiList == null) warn.add("No API list table found: " + name + " was not added to it.");
            else {
                List<Element> rows = kids(s.apiList, "tr");
                int maxNo = 0;
                String suffix = "";
                Map<String, Integer> ar = roles(s.apiList, APILIST_ROLES);
                Integer noC = ar.get("sno");
                for (int r = 1; r < rows.size(); r++) {
                    List<Element> c = kids(rows.get(r), "tc");
                    if (noC != null && noC < c.size()) { Matcher mm = Pattern.compile("^(\\d+)(\\D*)$").matcher(cellText(c.get(noC))); if (mm.find()) { maxNo = Math.max(maxNo, Integer.parseInt(mm.group(1))); suffix = mm.group(2); } }
                }
                Element nr = newRow(s.apiList);
                List<Element> c = kids(nr, "tc");
                Map<String, String> v = new HashMap<>();
                boolean autoNo = maxNo == 0 && rows.size() > 2;   // S.No cells without typed numbers: Word numbers them (1., 2., ...)
                v.put("sno", autoNo ? "" : (maxNo + 1) + suffix); v.put("name", name); v.put("desc", str(m, "apiDesc").trim());
                for (Map.Entry<String, Integer> e : ar.entrySet()) if (e.getValue() < c.size()) setCellText(c.get(e.getValue()), v.getOrDefault(e.getKey(), ""));
                log.add("API list: added " + (noC == null || autoNo ? "" : (maxNo + 1) + suffix + " ") + name + (autoNo ? " (S.No numbered by Word)" : "") + ".");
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
                List<Box> boxes = att == null ? sampleBoxes(s, block) : new ArrayList<>();
                if (att == null && !boxes.isEmpty() && str(m, "samplesText").trim().isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    for (Box b : boxes) parts.add(b.title + "\n" + updateSamples(boxText(b), name, reqT, resT, new ArrayList<>()));
                    String all = String.join("\n\n", parts);
                    samplesOut.add(AceGenerator.map("service", name, "text", all));
                    boxesToAttachment(s.d, block, boxes, samplesFileName(name), all);
                    log.add(name + ": sample messages updated and attached as one file " + samplesFileName(name) + " (replacing its " + boxes.size() + " sample text box(es)).");
                    continue;
                }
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
                if (insertAfter == null) throw new IllegalArgumentException("No service sections were found in the document, so the section for " + name
                    + " cannot be made. Nothing was written. Check 1. Document: service headings like '4.21 API Name: ServiceName' (or headings with the names in the API list) are needed.");
                // the pattern: the service chosen in "Copy layout from", else the last service
                Map<String, Object> ps = s.patternSection();
                List<Element> patternBlock = ps == null ? lastBlock : s.block((Element) ps.get("el"));
                String from = str(m, "copyFrom").trim();
                if (!from.isEmpty()) {
                    Element ph = s.headingOf(from);
                    if (ph != null) patternBlock = s.block(ph);
                    else warn.add(name + ": " + from + " was not found, so the layout was copied from the last service.");
                }
                Element pattern = patternBlock.get(0);
                String oldName = "";
                for (Map<String, Object> sec : s.sections) if (sec.get("el") == pattern) oldName = (String) sec.get("name");
                String[] patAtt = sectionSamples(s, patternBlock);
                List<Element> copy = new ArrayList<>();
                for (Element e : patternBlock) { Element c = (Element) e.cloneNode(true); clean(c); copy.add(c); }
                newSection(s, copy, oldName, name, sectionNos.get(i), reqT, resT, log, warn, str(m, "apiDesc").trim());
                String provider = str(m, "provider").trim().isEmpty() ? str(in, "provider").trim() : str(m, "provider").trim();
                HV.set(new String[]{provider, str(m, "requesterId").trim().isEmpty() ? cfg("spec.header.requesterId") : str(m, "requesterId").trim(),
                    str(m, "apiVersion").trim().isEmpty() ? cfg("spec.header.apiVersion") : str(m, "apiVersion").trim()});
                String smp = patAtt == null ? null : samplesFromPattern(patAtt[1], oldName, name, provider, reqT, resT);
                if (smp != null) log.add(name + ": sample messages laid out like those of " + oldName + " (same headers and error response; new fields).");
                else {
                    // another service's attachment, if the chosen one cannot be read
                    List<String> unreadable = new ArrayList<>();
                    unreadable.add(oldName);
                    for (int k = s.sections.size() - 1; k >= 0 && smp == null; k--) {
                        String other = (String) s.sections.get(k).get("name");
                        if (other.equals(oldName)) continue;
                        String[] oa = sectionSamples(s, s.block((Element) s.sections.get(k).get("el")));
                        if (oa != null) smp = samplesFromPattern(oa[1], other, name, provider, reqT, resT);
                        if (smp != null) log.add(name + ": sample messages laid out like those of " + other + " (" + oldName + " has no readable samples attachment).");
                        else unreadable.add(other);
                    }
                    if (smp == null) {
                        smp = newSamples(name, provider, reqT, resT, hdr);
                        boolean custom = Files.exists(headersFile());
                        warn.add(name + ": no service in the document has a samples attachment that could be read (" + String.join(", ", unreadable) + "), so the sample headers come from the "
                            + (custom ? "header templates saved on this PC." : "PLACEHOLDER header templates, which are not your real headers. On 4. Generate, open 'Sample header templates' and use 'Take headers from a real message' once."));
                    }
                }
                List<Box> boxes = sampleBoxes(s, copy);
                if (!boxes.isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    String patName = oldName;
                    for (Box b : boxes) {
                        String bt = boxText(b);
                        String nt = samplesFromPattern(bt, oldName, name, provider, reqT, resT, false);
                        if (nt == null) nt = bt;
                        parts.add(b.title + "\n" + nt);
                    }
                    smp = String.join("\n\n", parts);
                    smp = completeSamples(smp, name, provider, resT, hdr, reqT);
                    String scen = scenarioSamples(m, smp, patAtt == null ? null : patAtt[1], oldName, name, provider, reqT, resT, hdr, log);
                    if (scen != null) smp = scen;
                    boxesToAttachment(s.d, copy, boxes, samplesFileName(name), smp);
                    log.add(name + ": sample messages (same headers as " + oldName + ", new root, service name and fields) attached as one file "
                        + samplesFileName(name) + "; the " + boxes.size() + " sample text box(es) copied from " + oldName + " were replaced by it.");
                } else {
                    smp = completeSamples(smp, name, provider, resT, hdr, reqT);
                    String scen = scenarioSamples(m, smp, patAtt == null ? null : patAtt[1], oldName, name, provider, reqT, resT, hdr, log);
                    if (scen != null) smp = scen;
                    newAttachment(s, copy, oldName, name, smp, log, warn);
                }
                if (copy.size() > 80) warn.add(name + ": the copied section of " + oldName + " is long (" + copy.size() + " paragraphs and tables). Check in Word that it ends where the service ends.");
                Node ref = insertAfter.get(insertAfter.size() - 1).getNextSibling();
                for (Element c : copy) s.d.body.insertBefore(c, ref);
                insertAfter = copy;
                newBlocks.add(copy);
                samplesOut.add(AceGenerator.map("service", name, "text", smp));
                log.add(name + ": new section " + (sectionNos.get(i).isEmpty() ? "" : sectionNos.get(i) + " ") + "added at the end of the services, laid out like " + oldName + ".");
            }
        }

        // 4. header field population guidance: one row per new service
        Element guide = null;
        for (Element tbl : all(s.d.doc.getDocumentElement(), "tbl")) {
            String h = norm(String.join(" ", headerTexts(tbl)));
            if (h.contains("providerid") && (h.contains("apiname") || h.contains("servicename"))) { guide = tbl; break; }
        }
        for (Map<String, Object> m : svcs) {
            if (str(m, "mode").equals("update")) continue;
            String name = str(m, "name").trim();
            if (guide == null) { warn.add(name + ": no header field population table (columns APIName and ProviderID) found, so it was not added there."); continue; }
            String provider = str(m, "provider").trim().isEmpty() ? str(in, "provider").trim() : str(m, "provider").trim();
            String apiVer = str(m, "apiVersion").trim().isEmpty() ? cfg("spec.header.apiVersion") : str(m, "apiVersion").trim();
            if (apiVer.isEmpty()) for (Map<String, Object> so : samplesOut) if (str(so, "service").equals(name)) {
                Matcher vm = Pattern.compile("\"APIVersion\"\\s*:\\s*\"([^\"]*)\"").matcher(str(so, "text"));
                if (vm.find()) apiVer = vm.group(1);
            }
            if (apiVer.isEmpty()) apiVer = "1.0";
            String reqType = str(m, "requestType").trim().isEmpty() ? "NA" : str(m, "requestType").trim();
            List<String> h = headerTexts(guide);
            int maxNo = 0;
            String suffix = "";
            Integer noC = roles(h, APILIST_ROLES).get("sno");
            List<Element> rows = kids(guide, "tr");
            for (int r = 1; r < rows.size(); r++) {
                List<Element> c = kids(rows.get(r), "tc");
                if (noC != null && noC < c.size()) { Matcher mm = Pattern.compile("^(\\d+)(\\D*)$").matcher(cellText(c.get(noC))); if (mm.find()) { maxNo = Math.max(maxNo, Integer.parseInt(mm.group(1))); suffix = mm.group(2); } }
            }
            Element nr = newRow(guide);
            List<Element> cells = kids(nr, "tc");
            for (int c = 0; c < h.size() && c < cells.size(); c++) {
                String hn = norm(h.get(c));
                String v = "";
                if (noC != null && c == noC) v = (maxNo + 1) + suffix;
                else if (hn.contains("apiname") || hn.contains("servicename") || hn.equals("name") || hn.equals("api") || hn.equals("service")) v = name;
                else if (hn.contains("version")) v = apiVer;
                else if (hn.contains("provider")) v = provider;
                else if (hn.contains("requesttype") || hn.equals("type")) v = reqType;
                setCellText(cells.get(c), v);
            }
            if (provider.isEmpty()) warn.add(name + ": the header field population row has no ProviderID; give the Provider ID on 1. Document or 2. Services.");
            log.add("Header field population guidance: added " + (maxNo + 1) + suffix + " " + name + ", version " + apiVer + ", provider " + (provider.isEmpty() ? "(empty)" : provider) + ", request type " + reqType + ".");
        }

        Map<String, String> smpBy = new HashMap<>();
        for (Map<String, Object> so : samplesOut) smpBy.put(str(so, "service"), str(so, "text"));
        List<String> checkList = new ArrayList<>(vChecks);
        checkList.addAll(checks(s, version, svcs, smpBy));
        if (!newBlocks.isEmpty()) tocEntries(s, tocAnchor, newBlocks, log, warn);
        s.d.updateFieldsOnOpen();
        log.add("Page numbers in the table of contents are refreshed by Word when the file is opened (answer Yes to update fields), or right-click the table of contents > Update Field > Update page numbers only.");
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
            int reqNo = 0;
            for (int[] b : jsonBlocks(t)) {
                String block = t.substring(b[0], b[1]);
                Object o;
                try { o = AceGenerator.Json.parse(block); } catch (Exception e) { continue; }
                if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1 || !((Map<?, ?>) o).keySet().iterator().next().toString().toLowerCase().endsWith("req")) continue;
                Files.createDirectories(tm);
                reqNo++;
                Path p = tm.resolve(sampleBase(str(so, "service")) + "_request" + (reqNo > 1 ? "_" + reqNo : "") + "_v" + version + ".json");
                Files.write(p, AceGenerator.Json.write(o).getBytes(StandardCharsets.UTF_8));
                files.add(p.toString());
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
            Map<String, Integer> ar = roles(s.apiList, APILIST_ROLES);
            Integer nc = ar.get("name"), dc = ar.get("desc");
            List<Element> rows = kids(s.apiList, "tr");
            for (int r = 1; r < rows.size(); r++) {
                List<Element> cells = kids(rows.get(r), "tc");
                if (nc != null && dc != null && nc < cells.size() && dc < cells.size()) apiDesc.put(norm(cellText(cells.get(nc))), cellText(cells.get(dc)));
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
            String[] smp = sectionSamples(s, block);
            String where = smp == null ? (runs.isEmpty() ? "" : "(not readable)") : smp[0].startsWith("attachment ") ? smp[0].substring(11) : smp[0];
            services.add(AceGenerator.map("name", name, "section", s.sectionOf(name), "apiDesc", apiDesc.getOrDefault(norm(name), ""), "url", u,
                "request", req, "response", res, "attachment", where, "attachments", runs.size(), "samples", smp == null ? "" : smp[1]));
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
        for (List<String> r : s.historyCells()) hist.add(r);
        Map<String, Object> out = AceGenerator.map("file", key, "version", s.version, "services", services, "fields", fields, "history", hist);
        INDEX_CACHE.put(key, new Object[]{mod, out});
        return out;
    }

    /** Cell values by meaning (name, desc, req, type, size, remarks), using the table's header texts. */
    static Map<String, String> cellsByRole(List<Object> cols, List<Object> cells) {
        Map<String, String> v = new HashMap<>();
        for (String k : Arrays.asList("name", "desc", "req", "type", "size", "remarks")) v.put(k, "");
        List<String> hs = new ArrayList<>();
        for (Object c : cols) hs.add(String.valueOf(c));
        for (Map.Entry<String, Integer> e : roles(hs, FIELD_ROLES).entrySet())
            if (!e.getKey().equals("sno") && e.getValue() < cells.size()) v.put(e.getKey(), String.valueOf(cells.get(e.getValue())));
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
            if (str(sv, "attachment").isEmpty()) bad.add(n + ": no sample messages (no attachment and no sample message boxes).");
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
                    else if (NUM.matcher(v.get("type").trim()).matches()) w.add(at + "Data type is '" + v.get("type").trim() + "', a number: Data type and Size may be swapped.");
                    if (v.get("name").contains(" ")) w.add(at + "the field name has a space; is a description in the Field Name column?");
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
        String firstLine = text.split("\\r?\\n", 2)[0];
        return parseDelimited(text, firstLine.indexOf(';') >= 0 && firstLine.indexOf(',') < 0 ? ';' : ',');
    }

    /** Rows of a delimited text; a cell in quotes may hold the separator, line breaks and "" for a quote. */
    static List<List<String>> parseDelimited(String text, char sep) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (q) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else if (c == '"') q = false;
                else cell.append(c);
            } else if (c == '"' && cell.length() == 0 && quotedCell(text, i, sep)) q = true;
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

    /**
     * Whether a quote at the start of a cell really opens a quoted cell: its first unescaped quote after it must be
     * followed by the separator, a line break or the end. A description that merely starts with a quote is text.
     */
    static boolean quotedCell(String t, int at, char sep) {
        for (int i = at + 1; i < t.length(); i++) {
            if (t.charAt(i) != '"') continue;
            if (i + 1 < t.length() && t.charAt(i + 1) == '"') { i++; continue; }
            if (i + 1 >= t.length()) return true;
            char n = t.charAt(i + 1);
            return n == sep || n == '\n' || n == '\r';
        }
        return false;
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
                    Map<String, String> byRole = cellsByRole(cols, cells);
                    v[3] = byRole.get("name"); v[4] = byRole.get("desc"); v[5] = byRole.get("req"); v[6] = byRole.get("type"); v[7] = byRole.get("size"); v[8] = byRole.get("remarks");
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
            String[] att = sectionSamples(s, block);
            if (att != null) { samples = att[1]; notes.add("Samples read from the " + att[0] + "."); }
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
        r.put("required", cellsByRole(cols, asList(r.get("cells"))).get("req"));
        return r;
    }

    static int countFields(Map<String, Object> t) {
        int n = 0;
        for (Object o : asList(t.get("rows"))) if (!"group".equals(str(asMap(o), "kind"))) n++;
        return n;
    }

    /**
     * Samples per scenario: for each backend sample, the channel request (and response) with only the fields that
     * are in it, with its values; the error response once at the end. Null when the service has no scenarios.
     */
    static String scenarioSamples(Map<String, Object> m, String fullSamples, String patternText, String oldName, String name, String provider,
                                  Map<String, Object> reqT, Map<String, Object> resT, Map<String, Object> hdr, List<String> log) throws Exception {
        List<Object> scen = new ArrayList<>();
        for (Object o : asList(m.get("scenarios"))) if (!str(asMap(o), "req").trim().isEmpty() || !str(asMap(o), "res").trim().isEmpty()) scen.add(o);
        if (scen.isEmpty()) return null;
        List<String> labels = cfgList("spec.samples.labels");
        String base = sampleBase(name);
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (Object o : scen) {
            Map<String, Object> sc = asMap(o);
            n++;
            String title = str(sc, "name").trim().isEmpty() ? "Scenario " + n : str(sc, "name").trim();
            Map<String, Object> fReq = str(sc, "req").trim().isEmpty() ? reqT : AceGenerator.map("rows", filterRows(asList(reqT.get("rows")), str(sc, "req"), base + "Req"));
            Map<String, Object> fRes = str(sc, "res").trim().isEmpty() ? resT : AceGenerator.map("rows", filterRows(asList(resT.get("rows")), str(sc, "res"), base + "Res"));
            String t = patternText == null ? null : samplesFromPattern(patternText, oldName, name, provider, fReq, fRes, false);
            if (t == null) t = newSamples(name, provider, fReq, fRes, hdr);
            t = completeSamples(t, name, provider, fRes, hdr, reqT);
            String[] blocks = messageBlocks(t);
            b.append(title).append("\n");
            if (blocks[0] != null) b.append(labels.get(0)).append("\n").append(blocks[0]).append("\n\n");
            if (blocks[1] != null) b.append(labels.get(1)).append("\n").append(blocks[1]).append("\n\n");
        }
        String[] pair = errorPair(fullSamples, name, provider, hdr, reqT);
        b.append(cfg("spec.samples.label.business")).append("\n").append(pair[0]).append("\n\n");
        b.append(cfg("spec.samples.label.technical")).append("\n").append(pair[1]).append("\n");
        log.add(name + ": sample messages written for " + scen.size() + " scenario(s), each with only the fields of its backend sample.");
        return b.toString();
    }

    /** The request, success response and error response messages of a samples text (null when missing). */
    /** The error responses of a samples text (a ...Res message with only its header), in order. */
    static List<String> errorBlocks(String text) {
        List<String> out = new ArrayList<>();
        for (int[] bl : jsonBlocks(text)) {
            String block = text.substring(bl[0], bl[1]);
            Object o;
            try { o = AceGenerator.Json.parse(block); } catch (Exception e) { continue; }
            if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1) continue;
            String root = ((Map<?, ?>) o).keySet().iterator().next().toString().toLowerCase();
            Object body = ((Map<?, ?>) o).values().iterator().next();
            boolean fields = false;
            if (body instanceof Map) for (Object k : ((Map<?, ?>) body).keySet()) if (!k.toString().toLowerCase().endsWith("header")) fields = true;
            if (root.endsWith("res") && isError(block, fields)) out.add(block);
        }
        return out;
    }

    /**
     * Makes sure the samples have a success response (from the response table, with the success status) and two
     * error responses: business and technical, with the codes of the document's error code tables.
     */
    @SuppressWarnings("unchecked")
    static String completeSamples(String text, String name, String provider, Map<String, Object> resT, Map<String, Object> hdr) {
        return completeSamples(text, name, provider, resT, hdr, null);
    }

    static String completeSamples(String text, String name, String provider, Map<String, Object> resT, Map<String, Object> hdr, Map<String, Object> reqT) {
        if (text == null) return null;
        String base = sampleBase(name);
        String[] pair = errorPair(text, name, provider, hdr, reqT);
        // the copied service's error responses (and the label line above each) are taken out
        String txt = text;
        for (String e : errorBlocks(text)) {
            int at = txt.indexOf(e);
            if (at < 0) continue;
            int ls = txt.lastIndexOf('\n', Math.max(0, at - 2)) + 1;
            String labelLine = txt.substring(ls, at).trim();
            int from = !labelLine.isEmpty() && !labelLine.contains("}") && !labelLine.contains("{") ? ls : at;
            txt = txt.substring(0, from) + txt.substring(at + e.length());
        }
        txt = txt.replaceAll("\\n{3,}", "\n\n").replaceAll("\\s+$", "");
        // success response after the request, when missing
        String[] bl = messageBlocks(txt);
        if (bl[1] == null && bl[0] != null && !paths(asList(resT.get("rows")), base + "Res").isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put(pair[2], status(asMapCopy(pair[3]), true, null));
            addFields(body, asList(resT.get("rows")), base + "Res");
            int at = txt.indexOf(bl[0]) + bl[0].length();
            txt = txt.substring(0, at) + "\n\n" + cfgList("spec.samples.labels").get(1) + "\n" + AceGenerator.Json.write(AceGenerator.map(base + "Res", body)) + txt.substring(at);
        }
        // the two error responses, built fresh, at the end
        return txt + "\n\n" + cfg("spec.samples.label.business") + "\n" + pair[0] + "\n\n" + cfg("spec.samples.label.technical") + "\n" + pair[1] + "\n";
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMapCopy(String json) { return (Map<String, Object>) AceGenerator.Json.parse(json); }

    /**
     * The business and technical error responses for a service: [business, technical, header key, header JSON].
     * The header is the copied service's error header (or the template), with the service name already changed.
     */
    @SuppressWarnings("unchecked")
    static String[] errorPair(String text, String name, String provider, Map<String, Object> hdr, Map<String, Object> reqT) {
        String base = sampleBase(name);
        List<String> errs = errorBlocks(text);
        Map<String, Object> resHeader = null;
        String headerKey = "ResponseHeader";
        try {
            String pick = null;
            for (String e : errs) if (e.toLowerCase().contains("\"errorcode\"")) { pick = e; break; }   // the one with the error details
            if (pick == null && !errs.isEmpty()) pick = errs.get(0);
            if (pick != null) {
                Map<String, Object> eb = (Map<String, Object>) ((Map<String, Object>) AceGenerator.Json.parse(pick)).values().iterator().next();
                for (Map.Entry<String, Object> e : eb.entrySet()) if (e.getKey().toLowerCase().endsWith("header")) { headerKey = e.getKey(); resHeader = (Map<String, Object>) e.getValue(); }
            }
            if (resHeader == null) {
                // no error response to copy: the header of a success response, else the template
                for (int[] b : jsonBlocks(text)) {
                    Object o = AceGenerator.Json.parse(text.substring(b[0], b[1]));
                    if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1) continue;
                    String root = ((Map<?, ?>) o).keySet().iterator().next().toString();
                    Object body = ((Map<?, ?>) o).values().iterator().next();
                    if (!root.toLowerCase().endsWith("res") || !(body instanceof Map)) continue;
                    for (Map.Entry<String, Object> e : ((Map<String, Object>) body).entrySet()) if (e.getKey().toLowerCase().endsWith("header") && e.getValue() instanceof Map) { headerKey = e.getKey(); resHeader = (Map<String, Object>) e.getValue(); }
                    if (resHeader != null) break;
                }
            }
        } catch (Exception ignore) { }
        if (resHeader == null) {
            Map<String, Object> f = fill(hdr.get("error"), name, provider);
            for (Map.Entry<String, Object> e : f.entrySet()) if (e.getKey().toLowerCase().endsWith("header") && e.getValue() instanceof Map) { headerKey = e.getKey(); resHeader = (Map<String, Object>) e.getValue(); }
            if (resHeader == null) resHeader = new LinkedHashMap<>();
        }
        String hj = AceGenerator.Json.write(resHeader);
        // the provider (e.g. the backend system) is the error source; both errors name it
        String prov = provider;
        if (prov.isEmpty()) { Map<String, Object> pm = findWith(resHeader, "providerid"); if (pm != null) for (Map.Entry<String, Object> e : pm.entrySet()) if (norm(e.getKey()).equals("providerid")) prov = String.valueOf(e.getValue()); }
        if (prov.isEmpty()) prov = "PROVIDER";
        String bs = cfg("spec.error.businessSample").trim();
        if (bs.equals("{PROVIDER}000001|NO RECORDS FOUND|E-000001")) bs = "";   // the 2.26 default, saved in older settings
        if (bs.isEmpty()) {
            // made up, like a backend error: provider + 6 digits (the same for the same service), host code E-<digits>,
            // "<first mandatory request field> MISSING"
            String num = String.format("%06d", Math.abs(base.hashCode() % 1000000));
            String fieldWords = "";
            if (reqT != null) for (Object o : asList(reqT.get("rows"))) {
                Map<String, Object> r = asMap(o);
                if ("group".equals(str(r, "kind"))) continue;
                boolean mand = false;
                for (Object c : asList(r.get("cells"))) if (String.valueOf(c).trim().matches("(?i)m|y|yes|mandatory")) mand = true;
                if (!mand) continue;
                String fn = fieldName(asList(r.get("cells")));
                fn = fn.substring(fn.lastIndexOf('/') + 1);
                fieldWords = fn.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2").replaceAll("[_.]+", " ").toUpperCase(Locale.ROOT).trim();
                if (!fieldWords.isEmpty()) break;
            }
            bs = prov + num + "|" + (fieldWords.isEmpty() ? "MANDATORY INPUT MISSING" : fieldWords + " MISSING") + "|E-" + num;
        }
        String[] bc = (bs.replace("{PROVIDER}", prov) + "||").split("\\|", -1), tc = (cfg("spec.error.technicalSample").replace("{PROVIDER}", prov) + "||").split("\\|", -1);
        Map<String, Object> b = new LinkedHashMap<>(), t = new LinkedHashMap<>();
        b.put(headerKey, status(asMapCopy(hj), false, new String[]{bc[0], bc[1], bc[2], prov}));
        t.put(headerKey, status(asMapCopy(hj), false, new String[]{tc[0], tc[1], tc[2], prov}));
        Map<String, Object> tInfo = findWith((Map<String, Object>) t.get(headerKey), "errorcode");
        if (tInfo != null) for (String k : new ArrayList<>(tInfo.keySet())) if (norm(k).equals("errorshortdesc")) tInfo.remove(k);   // the technical error has only the long description
        return new String[]{AceGenerator.Json.write(AceGenerator.map(base + "Res", b)), AceGenerator.Json.write(AceGenerator.map(base + "Res", t)), headerKey, hj};
    }

    /** Sets the status (and for errors the error code and description) in a response header, where its APIResponse part is. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> status(Map<String, Object> h, boolean success, String[] err) {
        String code = err == null ? "" : err[0], desc = err == null ? "" : err[1], host = err == null ? "" : err[2], src = err == null ? "" : err[3];
        Map<String, String> codes = CODES.get();
        Map<String, Object> holder = findWith(h, "statuscode");
        if (holder == null) {
            holder = null;
            for (Map.Entry<String, Object> e : h.entrySet()) if (norm(e.getKey()).matches(".*(apiresponse|status|result).*") && e.getValue() instanceof Map) holder = (Map<String, Object>) e.getValue();
            if (holder == null) { holder = new LinkedHashMap<>(); h.put("APIResponse", holder); }
        }
        String sk = null, ek = null, dk = null;
        for (String k : holder.keySet()) {
            String n = norm(k);
            if (n.equals("statuscode") || n.equals("status")) sk = k;
            else if (n.matches("(error|reason|return|response)code")) ek = k;
            else if (n.matches("(error|reason|return|status|response)(desc|description|message|msg|text)")) dk = k;
        }
        holder.put(sk == null ? "StatusCode" : sk, success ? codes.getOrDefault("success", cfg("spec.status.success")) : codes.getOrDefault("failure", cfg("spec.status.failure")));
        // a separate error part (e.g. ErrorDetails / ErrorInfo with ErrorCode, ErrorLongDesc, ErrorType)
        Map<String, Object> eh = findWith(h, "errorcode");
        if (success) {
            if (ek != null) holder.remove(ek);
            if (dk != null) holder.remove(dk);
            if (eh != null && eh != holder) removeHolder(h, eh);
            return h;
        }
        if (eh != null && eh != holder) {
            for (String k : new ArrayList<>(eh.keySet())) {
                String n = norm(k);
                if (n.equals("errorcode")) eh.put(k, code);
                else if (n.matches("error(long|short)?(desc|description|message|msg|text)")) eh.put(k, desc);
                else if (n.matches("errorsrc|errorsource|source")) eh.put(k, src);
                else if (n.equals("errortype")) eh.put(k, "");
                else if (n.matches("host(error)?code")) eh.put(k, host);
                else if (n.matches("host(error)?(desc|description|message)")) eh.put(k, "");
            }
            if (ek != null) holder.remove(ek);
            if (dk != null) holder.remove(dk);
        } else { holder.put(ek == null ? "ErrorCode" : ek, code); holder.put(dk == null ? "ErrorDesc" : dk, desc); }
        return h;
    }

    /** Removes the map target from inside m, and its parents that become empty. */
    @SuppressWarnings("unchecked")
    static boolean removeHolder(Map<String, Object> m, Map<String, Object> target) {
        for (Map.Entry<String, Object> e : new ArrayList<>(m.entrySet())) {
            if (e.getValue() == target) { m.remove(e.getKey()); return true; }
            if (e.getValue() instanceof Map && removeHolder((Map<String, Object>) e.getValue(), target)) {
                if (((Map<String, Object>) e.getValue()).isEmpty()) m.remove(e.getKey());
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> findWith(Map<String, Object> m, String key) {
        for (Map.Entry<String, Object> e : m.entrySet()) if (norm(e.getKey()).equals(key)) return m;
        for (Object v : m.values()) if (v instanceof Map) { Map<String, Object> f = findWith((Map<String, Object>) v, key); if (f != null) return f; }
        return null;
    }

    /** Codes from the document: Status Codes (success / failure) and the first row of Technical / Business Error Codes. */
    static Map<String, String> docCodes(Spec s, List<String> log) {
        Map<String, String> out = new HashMap<>();
        String head = "";
        for (Element e : s.d.body.getChildNodes().getLength() > 0 ? kids(s.d.body, null) : new ArrayList<Element>()) {
            if (is(e, "p") && s.level(e) > 0) { head = norm(text(e)); continue; }
            if (!is(e, "tbl") || head.isEmpty()) continue;
            List<Element> trs = kids(e, "tr");
            if (trs.size() < 2) continue;
            List<String> hs = rowTexts(trs.get(0));
            int cc = -1, dc = -1;
            for (int i = 0; i < hs.size(); i++) {
                String h = norm(hs.get(i));
                if (cc < 0 && h.contains("code")) cc = i;
                else if (dc < 0 && h.matches(".*(desc|message|meaning|reason|text).*")) dc = i;
            }
            if (cc < 0) continue;
            if (dc < 0) dc = cc + 1;
            String kind = head.contains("status") && !head.contains("error") ? "status" : "";
            if (kind.isEmpty()) continue;
            for (int r = 1; r < trs.size(); r++) {
                List<String> c = rowTexts(trs.get(r));
                String code = cc < c.size() ? c.get(cc).trim() : "", desc = dc < c.size() ? c.get(dc).trim().replaceAll("\\s+", " ") : "";
                if (code.isEmpty()) continue;
                if (kind.equals("status")) {
                    if (norm(desc).startsWith("success") && !out.containsKey("success")) out.put("success", code);
                    else if (norm(desc).matches("(fail|error|failure).*") && !out.containsKey("failure")) out.put("failure", code);
                } else if (!out.containsKey(kind)) { out.put(kind, code + "|" + desc); break; }
            }
        }
        if (!out.isEmpty()) log.add("Sample responses use the document's codes: " + out.toString().replace("|", " ") + ".");
        return out;
    }

    /** An error response: it has an error code or description key, or no fields and no success status. */
    static boolean isError(String block, boolean fields) {
        // by the values: a status other than success, or a filled-in error code
        String ok = CODES.get().getOrDefault("success", cfg("spec.status.success"));
        Matcher st = Pattern.compile("(?i)\"statuscode\"\\s*:\\s*\"([^\"]*)\"").matcher(block);
        if (st.find()) return !st.group(1).trim().equals(ok);
        Matcher ec = Pattern.compile("(?i)\"errorcode\"\\s*:\\s*\"([^\"]*)\"").matcher(block);
        while (ec.find()) if (!ec.group(1).trim().isEmpty()) return true;
        return !fields;
    }

    static String[] messageBlocks(String text) {
        String[] out = new String[3];
        for (int[] bl : jsonBlocks(text)) {
            String block = text.substring(bl[0], bl[1]);
            Object o;
            try { o = AceGenerator.Json.parse(block); } catch (Exception e) { continue; }
            if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1) continue;
            String root = ((Map<?, ?>) o).keySet().iterator().next().toString().toLowerCase();
            Object body = ((Map<?, ?>) o).values().iterator().next();
            boolean fields = false;
            if (body instanceof Map) for (Object k : ((Map<?, ?>) body).keySet()) if (!k.toString().toLowerCase().endsWith("header")) fields = true;
            if (root.endsWith("req") && out[0] == null) out[0] = block;
            else if (root.endsWith("res") && !isError(block, fields) && out[1] == null) out[1] = block;
            else if (root.endsWith("res") && isError(block, fields) && out[2] == null) out[2] = block;
        }
        return out;
    }

    /** The table rows whose field is in the backend sample, with the sample's values. */
    static List<Object> filterRows(List<Object> rows, String backendSample, String root) throws Exception {
        Map<String, String> values = new HashMap<>(), leaves = new HashMap<>();
        Set<String> twice = new HashSet<>();
        for (Map<String, String> f : fromSample(backendSample, root)) {
            String pth = f.get("path").replace("[]", "");
            values.put(norm(pth), f.get("value"));
            String leaf = norm(pth.substring(pth.lastIndexOf('/') + 1));
            if (leaves.containsKey(leaf)) twice.add(leaf); else leaves.put(leaf, f.get("value"));
            String raw = f.getOrDefault("backend", "");   // the backend name as written, e.g. DEBITACCTNO or DEBIT.ACCT.NO
            if (!raw.isEmpty()) { String rl = norm(raw.substring(raw.lastIndexOf('/') + 1)); if (!leaves.containsKey(rl)) leaves.put(rl, f.get("value")); }
        }
        for (String t : twice) leaves.remove(t);
        List<Object> out = new ArrayList<>();
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if ("group".equals(str(r, "kind"))) { out.add(r); continue; }
            String n = fieldName(asList(r.get("cells"))).replace('.', '/').replace("[]", "");
            if (n.startsWith(root + "/")) n = n.substring(root.length() + 1);
            String k = norm(n), leaf = norm(n.substring(n.lastIndexOf('/') + 1));
            String bk = norm(str(r, "backend"));
            String v = values.containsKey(k) ? values.get(k) : leaves.containsKey(leaf) ? leaves.get(leaf) : !bk.isEmpty() && leaves.containsKey(bk) ? leaves.get(bk) : null;
            if (v == null) continue;
            Map<String, Object> c = new LinkedHashMap<>(r);
            c.put("value", v);
            out.add(c);
        }
        boolean anyField = false;
        for (Object o : out) if (!"group".equals(str(asMap(o), "kind"))) anyField = true;
        return anyField ? out : rows;   // nothing matched: all fields of the table, rather than a message with only the header
    }

    // =====================================================================
    // Table of contents: entries for the new sections, with page number fields
    // =====================================================================

    static void tocEntries(Spec s, String anchor, List<List<Element>> blocks, List<String> log, List<String> warn) {
        List<Element> toc = new ArrayList<>();
        for (Element p : all(s.d.body, "p")) if (s.tocLevel(p) > 0) toc.add(p);
        if (toc.isEmpty()) return;   // no table of contents in the document
        int i0 = -1;
        for (int i = 0; i < toc.size(); i++) if (norm(tocTitle(toc.get(i))).equals(norm(anchor)) || norm(text(toc.get(i))).contains(norm(anchor))) i0 = i;
        if (i0 < 0) { warn.add("Table of contents: no entry for " + anchor + " found, so the new services were not added to it. Right-click it in Word > Update Field > Update entire table."); return; }
        int l0 = s.tocLevel(toc.get(i0)), end = i0;
        while (end + 1 < toc.size() && s.tocLevel(toc.get(end + 1)) > l0) end++;
        Map<Integer, Element> tpl = new HashMap<>();
        for (int i = i0; i <= end; i++) tpl.putIfAbsent(s.tocLevel(toc.get(i)), toc.get(i));
        Matcher nm = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)*)").matcher(text(toc.get(i0)));
        int[] no = null;
        if (nm.find()) { String[] p = nm.group(1).split("\\."); no = new int[p.length]; for (int k = 0; k < p.length; k++) no[k] = Integer.parseInt(p[k]); }
        Matcher pm = Pattern.compile("(\\d+)\\s*$").matcher(text(toc.get(end)));
        String page = pm.find() ? pm.group(1) : "";
        int bmId = 900000;
        for (Element b : all(s.d.body, "bookmarkStart")) try { bmId = Math.max(bmId, Integer.parseInt(b.getAttributeNS(W, "id")) + 1); } catch (Exception ignore) { }
        Element after = toc.get(end);
        Random rnd = new Random();
        for (List<Element> block : blocks) {
            if (no != null) no[no.length - 1]++;
            int ls = -1;
            int[] sub = new int[10];
            for (Element h : block) {
                if (!is(h, "p")) continue;
                int lv = s.level(h);
                if (lv <= 0 || text(h).trim().isEmpty()) continue;
                if (ls < 0) ls = lv;
                int depth = lv - ls;
                if (depth < 0) break;
                String num = "";
                if (no != null) {
                    if (depth > 0) { sub[depth]++; for (int k = depth + 1; k < 10; k++) sub[k] = 0; }
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < no.length; k++) sb.append(k == 0 ? "" : ".").append(no[k]);
                    for (int k = 1; k <= depth; k++) sb.append(".").append(sub[k]);
                    num = sb.toString();
                }
                // bookmark on the heading, for the hyperlink and the page number field
                String bm = "_Toc" + (100000000 + rnd.nextInt(800000000));
                Document doc = h.getOwnerDocument();
                Element bs = doc.createElementNS(W, "w:bookmarkStart");
                bs.setAttributeNS(W, "w:id", String.valueOf(bmId)); bs.setAttributeNS(W, "w:name", bm);
                Element be = doc.createElementNS(W, "w:bookmarkEnd");
                be.setAttributeNS(W, "w:id", String.valueOf(bmId));
                bmId++;
                Element pPr = first(h, "pPr");
                h.insertBefore(bs, pPr == null ? h.getFirstChild() : pPr.getNextSibling());
                h.appendChild(be);
                Element t = tpl.get(l0 + depth);
                if (t == null) t = tpl.get(l0);
                Element e = (Element) t.cloneNode(true);
                clean(e);
                fillTocEntry(e, num, s.bareHeading(h).isEmpty() ? text(h).trim() : (depth == 0 ? s.bareHeading(h) : text(h).trim().replaceFirst("^[\\d.\\s]+", "")), bm, page);
                after.getParentNode().insertBefore(e, after.getNextSibling());
                after = e;
            }
        }
        log.add("Table of contents: entries added for the new service(s) after " + anchor + ", linked to their headings.");
    }

    /** Title text of a TOC entry, without its number and page number. */
    static String tocTitle(Element p) {
        return text(p).replaceFirst("^\\s*\\d+(?:\\.\\d+)*\\s*", "").replaceFirst("\\s*\\d+\\s*$", "").trim();
    }

    static void fillTocEntry(Element e, String num, String title, String bm, String page) {
        for (Element hl : all(e, "hyperlink")) if (hl.hasAttributeNS(W, "anchor")) hl.setAttributeNS(W, "w:anchor", bm);
        for (Element it : all(e, "instrText")) {
            String v = it.getTextContent();
            if (v.contains("PAGEREF")) it.setTextContent(v.replaceFirst("PAGEREF\\s+\\S+", "PAGEREF " + bm));
        }
        // texts before the page number field result are the title; the field result is the page
        List<Element> titleT = new ArrayList<>(), pageT = new ArrayList<>();
        boolean inRef = false, inResult = false;
        for (Element r : all(e, "r")) {
            for (Element c : kids(r, null)) {
                String ln = c.getLocalName();
                if (ln.equals("fldChar")) {
                    String ty = c.getAttributeNS(W, "fldCharType");
                    if (ty.equals("separate") && inRef) inResult = true;
                    if (ty.equals("end")) { inRef = false; inResult = false; }
                } else if (ln.equals("instrText") && c.getTextContent().contains("PAGEREF")) inRef = true;
                else if (ln.equals("t")) (inResult ? pageT : titleT).add(c);
            }
        }
        for (int k = 0; k < pageT.size(); k++) pageT.get(k).setTextContent(k == 0 ? page : "");
        if (titleT.isEmpty()) return;
        int start = 0;
        if (!num.isEmpty() && titleT.get(0).getTextContent().trim().matches("\\d+(\\.\\d+)*\\.?")) { titleT.get(0).setTextContent(num); start = 1; }
        else if (!num.isEmpty() && titleT.get(0).getTextContent().matches("^\\s*\\d+(\\.\\d+)*\\s.*")) { titleT.get(0).setTextContent(num + " " + title); start = titleT.size(); }
        if (start < titleT.size()) {
            titleT.get(start).setTextContent(title);
            titleT.get(start).setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
            for (int k = start + 1; k < titleT.size(); k++) titleT.get(k).setTextContent("");
        }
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
    static void newSection(Spec s, List<Element> copy, String oldName, String name, String sectionNo, Map<String, Object> reqT, Map<String, Object> resT, List<String> log, List<String> warn, String apiDesc) {
        Element heading = copy.get(0);
        if (!replaceInParagraph(heading, oldName, name)) warn.add(name + ": could not set the heading text; check it in Word.");
        Matcher typed = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)+)").matcher(text(heading));
        if (typed.find() && !sectionNo.isEmpty()) replaceInParagraph(heading, typed.group(1), sectionNo);
        // service name in plain paragraphs (not inside the tables that are rebuilt)
        for (Element e : copy) if (is(e, "p") && e != heading) replaceInParagraph(e, oldName, name);
        // description: the first plain paragraph under the service heading (before any sub-heading or table)
        Pattern url0 = Pattern.compile("https?://");
        if (!apiDesc.isEmpty()) {
            boolean descDone = false;
            for (int k = 1; k < copy.size() && !descDone; k++) {
                Element e = copy.get(k);
                if (!is(e, "p") || s.level(e) > 0) break;
                String t = text(e).trim();
                if (t.isEmpty() || url0.matcher(t).find() || !all(e, "object").isEmpty() || !all(e, "drawing").isEmpty()) continue;
                if (norm(t).matches("(apiname|apiurl|url|endpoint|method|httpmethod).*")) continue;
                StringBuilder wt = new StringBuilder(); for (Element x : all(e, "t")) wt.append(x.getTextContent());
                if (replaceInParagraph(e, wt.toString(), apiDesc)) { log.add(name + ": description set to \"" + apiDesc + "\"."); descDone = true; }
            }
            if (!descDone) warn.add(name + ": no description paragraph under the heading of " + oldName + " to copy, so the API description was not written in the section.");
        }
        // API URL: only the last part changes, to the service name in lower case (also when it sits in a table row)
        Pattern url = Pattern.compile("https?://[^\\s\"<>]*<[^>]*>[^\\s\"]*|https?://\\S+");
        boolean urlDone = false;
        List<Element> paras = new ArrayList<>();
        for (Element c : copy) { if (is(c, "p")) paras.add(c); else paras.addAll(all(c, "p")); }
        for (Element e : paras) {
            if (urlDone) continue;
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
        if (!urlDone) warn.add(name + ": the copied section has no API URL line, so none was written (normal for documents without one).");
        Element[] t = s.structureTables(copy);
        for (Element e : copy) forceFont(e);
        // columns the page added (e.g. a separate Data Type column): added to the copied tables too
        for (int k = 0; k < 2; k++) {
            if (t[k] == null) continue;
            List<Object> want = asList((k == 0 ? reqT : resT).get("cols"));
            for (int c = 0; c < want.size(); c++) {
                List<Object> have = headerCells(t[k]);
                String w = String.valueOf(want.get(c));
                boolean present = false;
                for (Object h : have) if (norm(String.valueOf(h)).equals(norm(w))) present = true;
                if (!present && c < have.size()) { addColumn(t[k], c, w); log.add(name + ": column \"" + w + "\" added to the " + (k == 0 ? "request" : "response") + " table."); }
            }
        }
        List<Object> reqRows = asList(reqT.get("rows")), resRows = asList(resT.get("rows"));
        if (t[0] != null) reqRows = rootGroupLikePattern(t[0], reqRows, name, "request", log);
        if (t[1] != null) resRows = rootGroupLikePattern(t[1], resRows, name, "response", log);
        if (t[0] != null) writeTable(t[0], reqRows); else warn.add(name + ": no request table in the copied section.");
        if (t[1] != null) writeTable(t[1], resRows); else warn.add(name + ": no response table in the copied section.");
        if (t[0] != null && t[1] != null && alignLike(t[1], t[0])) log.add(name + ": response table columns aligned with the request table.");
        int otherTables = 0;
        for (Element e : copy) if (is(e, "tbl") && e != t[0] && e != t[1] && !text(e).contains("{") && !text(e).trim().startsWith("<")) otherTables++;
        if (otherTables > 0) warn.add(name + ": " + otherTables + " other table(s) were copied from " + oldName + " unchanged. Check them in Word.");
    }

    /**
     * Group rows of a new service: a group row with no field under it (e.g. "XReq/Details - Group Starts" taken over
     * from another service) is left out; the root row ("XReq") keeps the copied service's wording, or is just the root
     * name when the copied service has no root row.
     */
    static List<Object> rootGroupLikePattern(Element tbl, List<Object> rows, String name, String side, List<String> log) {
        boolean patternHasRoot = false;
        for (Object o : asList(readTable(tbl).get("rows"))) {
            Map<String, Object> r = asMap(o);
            if ("group".equals(str(r, "kind")) && !groupPath(r).contains("/")) patternHasRoot = true;
        }
        List<String> fieldPaths = new ArrayList<>();
        for (Object o : rows) { Map<String, Object> r = asMap(o); if (!"group".equals(str(r, "kind"))) fieldPaths.add(fieldName(asList(r.get("cells"))).replace('.', '/').toLowerCase()); }
        List<Object> out = new ArrayList<>();
        int dropped = 0;
        for (Object o : rows) {
            Map<String, Object> r = asMap(o);
            if (!"group".equals(str(r, "kind"))) { out.add(o); continue; }
            String gp = groupPath(r);
            if (gp.contains("/")) {
                String pre = gp.replace('.', '/').toLowerCase() + "/";
                boolean used = false;
                for (String f : fieldPaths) if (f.startsWith(pre)) used = true;
                if (!used) { dropped++; continue; }
                out.add(o);
            } else if (!patternHasRoot) {
                Map<String, Object> c = new LinkedHashMap<>(r);
                List<Object> cells = new ArrayList<>(asList(r.get("cells")));
                if (!cells.isEmpty()) cells.set(0, gp);
                c.put("cells", cells);
                out.add(c);
            } else out.add(o);
        }
        if (dropped > 0) log.add(name + ": " + dropped + " group row(s) without fields left out of the " + side + " table.");
        // the root row (e.g. "ServiceNameReq") is always there
        boolean hasRoot = false;
        for (Object o : out) { Map<String, Object> r = asMap(o); if ("group".equals(str(r, "kind")) && !groupPath(r).contains("/")) hasRoot = true; }
        if (!hasRoot) {
            List<Object> cells = new ArrayList<>();
            cells.add(sampleBase(name) + (side.equals("request") ? "Req" : "Res"));
            out.add(0, AceGenerator.map("kind", "group", "cells", cells));
        }
        return out;
    }

    static String groupPath(Map<String, Object> r) {
        List<Object> c = asList(r.get("cells"));
        String t = c.isEmpty() ? "" : String.valueOf(c.get(0));
        return t.split("\\s*[\\u2013\\u2014]\\s*|\\s+-\\s*|\\s*-\\s+")[0].trim();
    }

    /** "Version: 1.2" outside the history table (cover page, also in text boxes) and a Version document property get the new version. */
    static void coverVersion(Spec s, String version, List<String> log) {
        String old = s.version;
        if (old == null || old.isEmpty() || old.equals(version)) return;
        Pattern vp = Pattern.compile("(?i)\\bversion\\b\\s*(no\\.?|number)?\\s*[:\\-]?\\s*v?(\\d+(?:\\.\\d+)+)");
        int n = 0;
        for (Element p : all(s.d.body, "p")) {
            if (s.history != null && isInside(p, s.history)) continue;
            String t = text(p);
            Matcher m = vp.matcher(t);
            if (m.find() && m.group(2).equals(old)) {
                if (replaceInParagraph(p, old, version)) n++;
            } else if (n == 0 && t.trim().equals(old)) {
                // the number alone right after a "Version:" label in the same table row or the paragraph before
                Node prev = p.getPreviousSibling();
                while (prev != null && !(prev instanceof Element)) prev = prev.getPreviousSibling();
                Element tc = parentOf(p, "tc");
                String before = prev instanceof Element ? text((Element) prev) : "";
                if (tc != null) { Node pc = tc.getPreviousSibling(); while (pc != null && !(pc instanceof Element)) pc = pc.getPreviousSibling(); if (pc instanceof Element) before = text((Element) pc); }
                if (norm(before).matches(".*version(no|number)?") && replaceInParagraph(p, old, version)) n++;
            }
        }
        // docProps/custom.xml: a property named Version (shown on the cover by a DOCPROPERTY field)
        try {
            byte[] cx = s.d.parts.get("docProps/custom.xml");
            if (cx != null) {
                String x = new String(cx, StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("(?is)(<property[^>]*name=\"[^\"]*version[^\"]*\"[^>]*>\\s*<vt:lpwstr>)" + Pattern.quote(old) + "(</vt:lpwstr>)").matcher(x);
                if (m.find()) { s.d.parts.put("docProps/custom.xml", (x.substring(0, m.start()) + m.group(1) + version + m.group(2) + x.substring(m.end())).getBytes(StandardCharsets.UTF_8)); n++; }
            }
        } catch (Exception ignore) { }
        if (n > 0) log.add("Cover page: version " + old + " changed to " + version + (n > 1 ? " (" + n + " places)" : "") + ".");
    }

    static boolean isInside(Node n, Element anc) { for (Node x = n; x != null; x = x.getParentNode()) if (x == anc) return true; return false; }

    static Element parentOf(Node n, String local) {
        for (Node x = n.getParentNode(); x != null; x = x.getParentNode()) if (x instanceof Element && local.equals(x.getLocalName())) return (Element) x;
        return null;
    }

    /** The copied section gets the new service's samples as its attachment, in place of the copied one. */
    static void newAttachment(Spec s, List<Element> copy, String oldName, String name, String samples, List<String> log, List<String> warn) throws Exception {
        List<Element> runs = objectRuns(copy);
        String oldBase = sampleBase(oldName), base = sampleBase(name);
        if (runs.isEmpty()) {
            Element head = s.d.doc.createElementNS(W, "w:p");
            setParagraphText(head, cfg("spec.samples.heading"));
            copy.add(head);
            copy.add(attachmentParagraph(s.d, samplesFileName(name), samples));
            log.add(name + ": samples attached as " + samplesFileName(name) + " at the end of the section (" + oldName + " has no attachment to copy the place from).");
            return;
        }
        String[] old = readAttachment(s.d, runs.get(0));
        String label;
        if (old == null || old[0].trim().isEmpty()) label = samplesFileName(name);
        else {
            String o = old[0].trim();
            int at = o.toLowerCase().indexOf(oldBase.toLowerCase());
            if (!oldBase.isEmpty() && at >= 0) label = o.substring(0, at) + base + o.substring(at + oldBase.length());
            else if (o.indexOf('_') > 0) label = base + o.substring(o.indexOf('_'));   // e.g. OtherName_API_Req_Resp.txt -> NewName_API_Req_Resp.txt
            else label = samplesFileName(name);
        }
        writeAttachment(s.d, runs.get(0), label, samples, true);
        for (int i = 1; i < runs.size(); i++) runs.get(i).getParentNode().removeChild(runs.get(i));
        if (runs.size() > 1) warn.add(name + ": the section of " + oldName + " had " + runs.size() + " attachments; the new section has one, with all sample messages.");
        log.add(name + ": samples attached as " + label + ".");
    }

    static String sampleBase(String svc) { return svc.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", ""); }

    /** Writes the rows to a fields table: kept rows keep their formatting, new rows copy a row of the same kind. */
    static void writeTable(Element tbl, List<Object> rows) {
        List<Element> trs = kids(tbl, "tr");
        int h0 = headerRow(tbl);
        Element header = trs.get(h0);
        int cols = kids(header, "tc").size();
        Element fieldT = null, groupT = null;
        for (int i = h0 + 1; i < trs.size(); i++) {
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
        Integer snoRole = roles(tbl, FIELD_ROLES).get("sno");
        if (snoRole != null) noCol = snoRole;
        if (noCol >= 0) for (int i = h0 + 1; i < trs.size(); i++) {
            List<Element> c = kids(trs.get(i), "tc");
            if (c.size() > noCol) { Matcher mm = Pattern.compile("^\\d+(\\D*)$").matcher(cellText(c.get(noCol))); if (mm.find()) { noSuffix = mm.group(1); break; } }
        }
        Map<Integer, Element> byOrig = new HashMap<>();
        for (int i = h0 + 1; i < trs.size(); i++) byOrig.put(i, trs.get(i));
        for (int i = h0 + 1; i < trs.size(); i++) tbl.removeChild(trs.get(i));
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

    /** Inserts a column before header cell number col: the cell there is split in two; cells that span it get one more column. */
    static void addColumn(Element tbl, int col, String header) {
        List<Element> trs = kids(tbl, "tr");
        int h0 = headerRow(tbl);
        List<Element> hc = kids(trs.get(h0), "tc");
        int g = 0;
        for (int i = 0; i < col && i < hc.size(); i++) g += span(hc.get(i));
        // grid: the column there is halved
        Element grid = first(tbl, "tblGrid");
        int half = 0;
        if (grid != null) {
            List<Element> gc = kids(grid, "gridCol");
            if (g < gc.size()) {
                Element old = gc.get(g);
                int w = 0;
                try { w = Integer.parseInt(old.getAttributeNS(W, "w")); } catch (Exception ignore) { }
                half = w / 2;
                Element nw = (Element) old.cloneNode(true);
                if (w > 0) { nw.setAttributeNS(W, "w:w", String.valueOf(half)); old.setAttributeNS(W, "w:w", String.valueOf(w - half)); }
                grid.insertBefore(nw, old);
            }
        }
        for (int r = 0; r < trs.size(); r++) {
            int pos = 0;
            for (Element tc : kids(trs.get(r), "tc")) {
                int sp = span(tc);
                if (pos == g && sp == 1 && r >= h0) {
                    Element nc = (Element) tc.cloneNode(true);
                    clean(nc);
                    Element pPr = first(nc, "tcPr"), tw = pPr == null ? null : first(pPr, "tcW");
                    Element ow = first(tc, "tcPr") == null ? null : first(first(tc, "tcPr"), "tcW");
                    if (tw != null && half > 0 && "dxa".equals(tw.getAttributeNS(W, "type"))) {
                        tw.setAttributeNS(W, "w:w", String.valueOf(half));
                        try { ow.setAttributeNS(W, "w:w", String.valueOf(Integer.parseInt(ow.getAttributeNS(W, "w")) - half)); } catch (Exception ignore) { }
                    }
                    setCellText(nc, r == h0 ? header : "");
                    trs.get(r).insertBefore(nc, tc);
                    break;
                }
                if (pos <= g && g < pos + sp) {   // a cell spanning this column (group row, title row)
                    Element pr = first(tc, "tcPr");
                    Document d = tc.getOwnerDocument();
                    if (pr == null) { pr = d.createElementNS(W, "w:tcPr"); tc.insertBefore(pr, tc.getFirstChild()); }
                    Element gs = first(pr, "gridSpan");
                    if (gs == null) { gs = d.createElementNS(W, "w:gridSpan"); Element tw = first(pr, "tcW"); pr.insertBefore(gs, tw == null ? pr.getFirstChild() : tw.getNextSibling()); }
                    gs.setAttributeNS(W, "w:val", String.valueOf(sp + 1));
                    break;
                }
                pos += sp;
            }
        }
    }

    /**
     * Gives tbl the same column widths, table width and indent as ref (when both have the same columns), so the
     * response table lines up with the request table.
     */
    static boolean alignLike(Element tbl, Element ref) {
        List<Object> a = headerCells(tbl), b = headerCells(ref);
        if (a.size() != b.size()) return false;
        Element rg = first(ref, "tblGrid"), tg = first(tbl, "tblGrid");
        if (rg == null) return false;
        List<Element> rcols = kids(rg, "gridCol");
        int[] w = new int[rcols.size()];
        for (int i = 0; i < w.length; i++) try { w[i] = Integer.parseInt(rcols.get(i).getAttributeNS(W, "w")); } catch (Exception e) { return false; }
        // the grid must have the same number of columns, counted through the header rows
        int gridOf = 0;
        for (Element tc : kids(kids(tbl, "tr").get(headerRow(tbl)), "tc")) gridOf += span(tc);
        if (gridOf != w.length) return false;
        Element ng = (Element) rg.cloneNode(true);
        if (tg != null) tbl.replaceChild(ng, tg); else { Element pr = first(tbl, "tblPr"); tbl.insertBefore(ng, pr == null ? tbl.getFirstChild() : pr.getNextSibling()); }
        // table width, indent and alignment as the request table
        Element rp = first(ref, "tblPr"), tp = first(tbl, "tblPr");
        if (rp != null && tp != null) for (String k : new String[]{"tblW", "tblInd", "jc", "tblLayout"}) {
            Element re = first(rp, k), te = first(tp, k);
            if (re == null) continue;
            Element c = (Element) re.cloneNode(true);
            if (te != null) { tp.replaceChild(c, te); continue; }
            // keep the schema order of tblPr children
            List<String> order = Arrays.asList("tblStyle", "tblpPr", "tblOverlap", "bidiVisual", "tblStyleRowBandSize", "tblStyleColBandSize", "tblW", "jc", "tblCellSpacing", "tblInd", "tblBorders", "shd", "tblLayout", "tblCellMar", "tblLook", "tblCaption", "tblDescription", "tblPrChange");
            int mine = order.indexOf(k);
            Node before = null;
            for (Element x : kids(tp, null)) { int o = order.indexOf(x.getLocalName()); if (o > mine) { before = x; break; } }
            tp.insertBefore(c, before);
        }
        // each cell as wide as the grid columns it spans
        for (Element tr : kids(tbl, "tr")) {
            int pos = 0;
            for (Element tc : kids(tr, "tc")) {
                int sp = span(tc), sum = 0;
                for (int i = pos; i < pos + sp && i < w.length; i++) sum += w[i];
                pos += sp;
                Element pr = first(tc, "tcPr");
                Element tw = pr == null ? null : first(pr, "tcW");
                if (tw == null) {
                    Document d = tc.getOwnerDocument();
                    if (pr == null) { pr = d.createElementNS(W, "w:tcPr"); tc.insertBefore(pr, tc.getFirstChild()); }
                    tw = d.createElementNS(W, "w:tcW");
                    Element cs = first(pr, "cnfStyle");
                    pr.insertBefore(tw, cs == null ? pr.getFirstChild() : cs.getNextSibling());
                }
                tw.setAttributeNS(W, "w:w", String.valueOf(sum));
                tw.setAttributeNS(W, "w:type", "dxa");
            }
        }
        return true;
    }

    static int span(Element tc) {
        Element pr = first(tc, "tcPr"), gs = pr == null ? null : first(pr, "gridSpan");
        try { return gs == null ? 1 : Integer.parseInt(gs.getAttributeNS(W, "val")); } catch (Exception e) { return 1; }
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

    /**
     * New samples in the same layout as an existing service's samples: the text around the messages, the headers
     * and the error response are kept, with the service name changed; the body fields are the new service's.
     * Returns null when the pattern text has no request message.
     */
    @SuppressWarnings("unchecked")
    static String samplesFromPattern(String text, String oldName, String newName, String provider, Map<String, Object> reqT, Map<String, Object> resT) {
        return samplesFromPattern(text, oldName, newName, provider, reqT, resT, true);
    }

    static String samplesFromPattern(String text, String oldName, String newName, String provider, Map<String, Object> reqT, Map<String, Object> resT, boolean needRequest) {
        String oldBase = sampleBase(oldName), newBase = sampleBase(newName);
        StringBuilder out = new StringBuilder();
        int pos = 0;
        boolean sawReq = false;
        for (int[] b : jsonBlocks(text)) {
            out.append(rename(text.substring(pos, b[0]), oldName, newName, oldBase, newBase));
            pos = b[1];
            String block = text.substring(b[0], b[1]);
            Object o;
            try { o = AceGenerator.Json.parse(block); } catch (Exception e) { out.append(rename(block, oldName, newName, oldBase, newBase)); continue; }
            if (!(o instanceof Map) || ((Map<?, ?>) o).size() != 1 || !(((Map<?, ?>) o).values().iterator().next() instanceof Map)) { out.append(rename(block, oldName, newName, oldBase, newBase)); continue; }
            String root = ((Map<String, Object>) o).keySet().iterator().next();
            Map<String, Object> body = (Map<String, Object>) ((Map<String, Object>) o).get(root);
            boolean isReq = root.toLowerCase().endsWith("req"), isRes = root.toLowerCase().endsWith("res");
            boolean hasFields = false;
            Map<String, Object> nb = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : body.entrySet()) {
                if (e.getKey().toLowerCase().endsWith("header")) nb.put(e.getKey(), headerCopy(e.getValue(), oldBase, newBase, provider));
                else hasFields = true;
            }
            String newRoot = root.startsWith(oldBase) ? newBase + root.substring(oldBase.length()) : newBase + (isReq ? "Req" : isRes ? "Res" : "");
            if (isReq) { addFields(nb, asList(reqT.get("rows")), newBase + "Req"); sawReq = true; }
            else if (isRes && !isError(block, hasFields)) addFields(nb, asList(resT.get("rows")), newBase + "Res");
            Map<String, Object> top = new LinkedHashMap<>();
            top.put(newRoot, nb);
            out.append(AceGenerator.Json.write(top));
        }
        out.append(rename(text.substring(pos), oldName, newName, oldBase, newBase));
        return sawReq || !needRequest ? out.toString() : null;
    }

    static String rename(String t, String oldName, String newName, String oldBase, String newBase) {
        return t.replace(oldName, newName).replace(oldBase, newBase);
    }

    /** A header copied from the pattern: the service name and (when given) the provider ID are the new ones. */
    @SuppressWarnings("unchecked")
    static Object headerCopy(Object v, String oldBase, String newBase, String provider) {
        if (v instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) {
                Object x = headerCopy(e.getValue(), oldBase, newBase, provider);
                if (!provider.isEmpty() && norm(e.getKey()).contains("providerid") && !(x instanceof Map)) x = provider;
                if (norm(e.getKey()).matches("servicename|apiname|operationname") && x instanceof String && !newBase.isEmpty()) x = newBase;   // always the new service
                m.put(e.getKey(), headerValue(e.getKey(), x));
            }
            return m;
        }
        if (v instanceof List) { List<Object> l = new ArrayList<>(); for (Object x : (List<Object>) v) l.add(headerCopy(x, oldBase, newBase, provider)); return l; }
        return v instanceof String ? ((String) v).replace(oldBase, newBase) : v;
    }

    static Map<String, Object> fill(Object template, String svc, String provider) {
        String t = AceGenerator.Json.write(template).replace("{SERVICE}", svc.replaceAll("\\s*\\(.*\\)\\s*", "").replaceAll("\\s+", "")).replace("{PROVIDER}", provider);
        return asMap(headerValues(AceGenerator.Json.parse(t)));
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
        for (Object c : cells) { String v = String.valueOf(c).trim(); if (v.contains("/") && !v.contains(" ")) return v; }
        for (Object c : cells) if (String.valueOf(c).contains("/")) return String.valueOf(c).trim();
        for (int i = 0; i < Math.min(3, cells.size()); i++) {
            String v = String.valueOf(cells.get(i)).trim();
            if (v.matches("[A-Za-z_][A-Za-z0-9_.\\-]*") && !v.matches("(?i)m|o|c|string|number|integer|boolean|date")) return v;
        }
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

    // =====================================================================
    // Sample messages written in the document itself: a box (one-cell table) or paragraphs under a
    // "Sample request / response / error ... message" heading
    // =====================================================================

    static class Box {
        String kind;              // request, response, error
        String title;
        List<Element> paras;      // the paragraphs holding the message
        Element cell;             // the table cell, when the box is a table
        Element head;             // the "Sample ... message" heading paragraph
    }

    static final Pattern SAMPLE_HEAD = Pattern.compile("(?i).*\\b(sample|example)s?\\b.*\\b(request|response|error|fault|failure|reply|input|output)\\b.*|.*\\b(request|response|error|reply)\\b.*\\b(sample|example)s?\\b.*");

    static List<Box> sampleBoxes(Spec s, List<Element> block) {
        List<Box> out = new ArrayList<>();
        for (int i = 0; i < block.size(); i++) {
            Element e = block.get(i);
            if (!is(e, "p")) continue;
            String t = text(e).trim();
            if (t.isEmpty() || t.length() > 120 || !SAMPLE_HEAD.matcher(t).matches() || t.contains("{")) continue;
            String n = t.toLowerCase();
            Box b = new Box();
            b.title = t;
            b.head = e;
            b.kind = n.matches(".*(error|fault|failure|exception).*") ? "error" : n.matches(".*(response|reply|output).*") ? "response" : "request";
            b.paras = new ArrayList<>();
            for (int j = i + 1; j < block.size(); j++) {
                Element x = block.get(j);
                if (is(x, "tbl")) {
                    if (!b.paras.isEmpty() || isFieldTable(roles(x, FIELD_ROLES))) break;
                    Element best = null;
                    for (Element tc : all(x, "tc")) if (text(tc).contains("{") || text(tc).contains("<")) { best = tc; break; }
                    if (best == null) { List<Element> tcs = all(x, "tc"); if (!tcs.isEmpty()) best = tcs.get(0); }
                    if (best != null) { b.cell = best; b.paras = kids(best, "p"); }
                    break;
                }
                if (!is(x, "p")) break;
                String xt = text(x).trim();
                if (s.level(x) > 0 || (SAMPLE_HEAD.matcher(xt).matches() && !xt.contains("{") && xt.length() < 120)) break;
                if (b.paras.isEmpty() && xt.isEmpty()) continue;
                b.paras.add(x);
            }
            while (!b.paras.isEmpty() && text(b.paras.get(b.paras.size() - 1)).trim().isEmpty() && b.cell == null) b.paras.remove(b.paras.size() - 1);
            String bt = boxText(b);
            if (bt.contains("{") || bt.contains("<")) out.add(b);
        }
        return out;
    }

    static String boxText(Box b) {
        List<String> l = new ArrayList<>();
        for (Element p : b.paras) l.add(text(p));
        return String.join("\n", l);
    }

    /**
     * Replaces the message in a box: the lines before the message (e.g. "TI Request:") stay, with the service name
     * changed; the message lines are written with the formatting of the first message line.
     */
    static void writeBox(Box b, String newText, String oldName, String newName) {
        int idx = -1;
        for (int i = 0; i < b.paras.size(); i++) { String t = text(b.paras.get(i)).trim(); if (t.startsWith("{") || t.startsWith("<")) { idx = i; break; } }
        if (idx < 0) idx = b.paras.size();
        for (int i = 0; i < idx; i++) { replaceInParagraph(b.paras.get(i), oldName, newName); replaceInParagraph(b.paras.get(i), sampleBase(oldName), sampleBase(newName)); }
        int at = -1;
        for (int i = 0; i < newText.length(); i++) { char c = newText.charAt(i); if (c == '{' || c == '<') { at = i; break; } }
        String msgText = at < 0 ? newText : newText.substring(at);
        int end = msgText.length();
        // keep only the message part (up to the end of its last line)
        msgText = msgText.substring(0, end).replaceAll("\\s+$", "");
        Element template = idx < b.paras.size() ? b.paras.get(idx) : b.paras.isEmpty() ? null : b.paras.get(b.paras.size() - 1);
        if (template == null) return;
        Document d = template.getOwnerDocument();
        Element pPr = first(template, "pPr");
        Element rPr = null;
        for (Element r : all(template, "r")) { if (first(r, "t") != null) { rPr = first(r, "rPr"); break; } }
        Node parent = template.getParentNode();
        Node ref = idx < b.paras.size() ? b.paras.get(idx) : template.getNextSibling();
        List<Element> created = new ArrayList<>();
        for (String line : msgText.replace("\r", "").split("\n", -1)) {
            Element p = d.createElementNS(W, "w:p");
            if (pPr != null) p.appendChild(pPr.cloneNode(true));
            Element r = d.createElementNS(W, "w:r");
            if (rPr != null) r.appendChild(rPr.cloneNode(true));
            Element t = d.createElementNS(W, "w:t");
            t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
            t.setTextContent(line);
            r.appendChild(t);
            p.appendChild(r);
            parent.insertBefore(p, ref);
            created.add(p);
        }
        for (int i = idx; i < b.paras.size(); i++) b.paras.get(i).getParentNode().removeChild(b.paras.get(i));
        List<Element> keep = new ArrayList<>(b.paras.subList(0, Math.min(idx, b.paras.size())));
        keep.addAll(created);
        b.paras = keep;
    }

    /** An attachment run made from scratch (Word's own layout for a file shown as an icon); its file is set by writeAttachment. */
    static Element newObjectRun(Document d) {
        Element r = d.createElementNS(W, "w:r");
        Element obj = d.createElementNS(W, "w:object");
        obj.setAttributeNS(W, "w:dxaOrig", "1600");
        obj.setAttributeNS(W, "w:dyaOrig", "920");
        Element st = d.createElementNS(VML, "v:shapetype");
        st.setAttribute("id", "_x0000_t75");
        st.setAttribute("coordsize", "21600,21600");
        st.setAttributeNS(OFFICE, "o:spt", "75");
        st.setAttributeNS(OFFICE, "o:preferrelative", "t");
        st.setAttribute("path", "m@4@5l@4@11@9@11@9@5xe");
        st.setAttribute("filled", "f");
        st.setAttribute("stroked", "f");
        Element stroke = d.createElementNS(VML, "v:stroke");
        stroke.setAttribute("joinstyle", "miter");
        st.appendChild(stroke);
        Element fs = d.createElementNS(VML, "v:formulas");
        for (String eq : new String[]{"if lineDrawn pixelLineWidth 0", "sum @0 1 0", "sum 0 0 @1", "prod @2 1 2", "prod @3 21600 pixelWidth", "prod @3 21600 pixelHeight",
            "sum @0 0 1", "prod @6 1 2", "prod @7 21600 pixelWidth", "sum @8 21600 0", "prod @7 21600 pixelHeight", "sum @10 21600 0"}) {
            Element f = d.createElementNS(VML, "v:f");
            f.setAttribute("eqn", eq);
            fs.appendChild(f);
        }
        st.appendChild(fs);
        Element path = d.createElementNS(VML, "v:path");
        path.setAttributeNS(OFFICE, "o:extrusionok", "f");
        path.setAttribute("gradientshapeok", "t");
        path.setAttributeNS(OFFICE, "o:connecttype", "rect");
        st.appendChild(path);
        Element lock = d.createElementNS(OFFICE, "o:lock");
        lock.setAttributeNS(VML, "v:ext", "edit");
        lock.setAttribute("aspectratio", "t");
        st.appendChild(lock);
        obj.appendChild(st);
        Element shape = d.createElementNS(VML, "v:shape");
        shape.setAttribute("id", "_x0000_i1900S");
        shape.setAttribute("type", "#_x0000_t75");
        shape.setAttribute("style", "width:80pt;height:46pt");
        shape.setAttributeNS(OFFICE, "o:ole", "");
        Element img = d.createElementNS(VML, "v:imagedata");
        img.setAttributeNS(OFFICE, "o:title", "");
        shape.appendChild(img);
        obj.appendChild(shape);
        Element ole = d.createElementNS(OFFICE, "o:OLEObject");
        ole.setAttribute("Type", "Embed");
        ole.setAttribute("ProgID", "Package");
        ole.setAttribute("ShapeID", "_x0000_i1900S");
        ole.setAttribute("DrawAspect", "Icon");
        ole.setAttribute("ObjectID", "_1800000000");
        obj.appendChild(ole);
        r.appendChild(obj);
        return r;
    }

    /** A new paragraph holding one samples attachment. */
    static Element attachmentParagraph(Docx d, String label, String text) throws Exception {
        Element p = d.doc.createElementNS(W, "w:p");
        Element run = newObjectRun(d.doc);
        p.appendChild(run);
        writeAttachment(d, run, label, text, true);
        return p;
    }

    /** Sets the text of a paragraph (keeping its style and the first run's formatting). */
    static void setParagraphText(Element p, String value) {
        Element rPr = null;
        for (Element r : all(p, "r")) { if (first(r, "t") != null) { rPr = first(r, "rPr"); break; } }
        for (Element x : kids(p, null)) if (!is(x, "pPr")) p.removeChild(x);
        Element r = p.getOwnerDocument().createElementNS(W, "w:r");
        if (rPr != null) r.appendChild(rPr.cloneNode(true));
        Element t = p.getOwnerDocument().createElementNS(W, "w:t");
        t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
        t.setTextContent(value);
        r.appendChild(t);
        p.appendChild(r);
        forceFont(r);
    }

    /**
     * Replaces the sample text boxes of a section with one samples attachment: the first sample heading stays (as
     * "Sample messages"), the attachment goes under it, the other sample headings and all boxes are removed.
     * blockList is the section's list of elements, kept in step (for a section that is not in the document yet).
     */
    static void boxesToAttachment(Docx d, List<Element> blockList, List<Box> boxes, String label, String text) throws Exception {
        Box firstBox = boxes.get(0);
        setParagraphText(firstBox.head, cfg("spec.samples.heading"));
        Element att = attachmentParagraph(d, label, text);
        Set<Element> remove = new LinkedHashSet<>();
        for (int i = 0; i < boxes.size(); i++) {
            Box b = boxes.get(i);
            if (i > 0) remove.add(b.head);
            if (b.cell != null) { Node t = b.cell; while (t != null && !is(t, "tbl")) t = t.getParentNode(); if (t != null) remove.add((Element) t); }
            else remove.addAll(b.paras);
        }
        int at = blockList.indexOf(firstBox.head);
        blockList.add(at + 1, att);
        Node parent = firstBox.head.getParentNode();
        if (parent != null) parent.insertBefore(att, firstBox.head.getNextSibling());
        for (Element e : remove) {
            blockList.remove(e);
            if (e.getParentNode() != null) e.getParentNode().removeChild(e);
        }
    }

    static String samplesFileName(String service) { return cfg("spec.samples.file").replace("{SERVICE}", sampleBase(service)); }

    /** The sample messages of a section: {where, text} from its attachment, else from its sample boxes; null when none. */
    static String[] sectionSamples(Spec s, List<Element> block) {
        List<Element> runs = objectRuns(block);
        String[] att = runs.isEmpty() ? null : readAttachment(s.d, runs.get(0));
        if (att != null) return new String[]{"attachment " + att[0], att[1]};
        List<Box> boxes = sampleBoxes(s, block);
        if (boxes.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        for (Box b : boxes) parts.add(b.title + "\n" + boxText(b));
        return new String[]{boxes.size() + " sample message box(es)", String.join("\n\n", parts)};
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
    // Field names in proper case, Arial, header values of a new service
    // =====================================================================

    /** emp_name -> EmpName, party name-match -> PartyNameMatch, VersionTag stays; a [] at the end is kept. */
    static String properSegment(String seg) {
        String arr = seg.endsWith("[]") ? "[]" : "";
        String w = arr.isEmpty() ? seg : seg.substring(0, seg.length() - 2);
        StringBuilder b = new StringBuilder();
        if (w.matches("[A-Za-z0-9]+")) {
            String rest = w.substring(1);
            if (w.length() > 1 && w.equals(w.toUpperCase()) && w.matches(".*[A-Z].*")) rest = rest.toLowerCase();   // ORDERING -> Ordering
            b.append(Character.toUpperCase(w.charAt(0))).append(rest);
        } else {
            for (String part : w.split("[^A-Za-z0-9]+")) {
                if (part.isEmpty()) continue;
                String rest = part.substring(1);
                if (part.length() > 1 && part.equals(part.toUpperCase()) && part.matches(".*[A-Z].*")) rest = rest.toLowerCase();
                b.append(Character.toUpperCase(part.charAt(0))).append(rest);
            }
        }
        return (b.length() == 0 ? w : b.toString()) + arr;
    }

    static String properPath(String path) {
        if (!"true".equalsIgnoreCase(cfg("spec.names.properCase"))) return path;
        String[] segs = path.split("/");
        for (int i = 0; i < segs.length; i++) segs[i] = properSegment(segs[i]);
        return String.join("/", segs);
    }

    /** Sets the configured font (Arial) on every run inside an element. */
    static void forceFont(Element e) {
        String font = cfg("spec.font").trim();
        if (font.isEmpty()) return;
        List<Element> runs = is(e, "r") ? Collections.singletonList(e) : all(e, "r");
        for (Element r : runs) {
            Element rPr = first(r, "rPr");
            if (rPr == null) { rPr = r.getOwnerDocument().createElementNS(W, "w:rPr"); r.insertBefore(rPr, r.getFirstChild()); }
            Element f = first(rPr, "rFonts");
            if (f == null) { f = r.getOwnerDocument().createElementNS(W, "w:rFonts"); rPr.insertBefore(f, rPr.getFirstChild()); }
            for (String a : new String[]{"ascii", "hAnsi", "cs", "eastAsia"}) f.setAttributeNS(W, "w:" + a, font);
            for (String a : new String[]{"asciiTheme", "hAnsiTheme", "cstheme", "eastAsiaTheme"}) f.removeAttributeNS(W, a);
        }
    }

    /** Header values of the new service being written: {provider, requester ID, API version}. */
    static final ThreadLocal<String[]> HV = ThreadLocal.withInitial(() -> new String[]{"", "", ""});

    /** The moment of this run, so every sample message carries the same timestamp. */
    static final ThreadLocal<Date> NOW = ThreadLocal.withInitial(Date::new);
    static final ThreadLocal<Map<String, String>> CODES = ThreadLocal.withInitial(HashMap::new);

    /** Now, in the same format as an existing timestamp (e.g. 2026-12-24T15:10:00.123); the old value when unknown. */
    static String nowLike(String old) {
        String o = old == null ? "" : old.trim();
        Matcher m = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})([T ])(\\d{2}):(\\d{2}):(\\d{2})(\\.(\\d{1,9}))?(Z|[+-]\\d{2}:?\\d{2})?$").matcher(o);
        String fmt;
        if (o.isEmpty()) fmt = "yyyy-MM-dd'T'HH:mm:ss.SSS";
        else if (m.matches()) {
            fmt = "yyyy-MM-dd" + (m.group(4).equals("T") ? "'T'" : " ") + "HH:mm:ss";
            if (m.group(9) != null) fmt += "." + "SSS".substring(0, Math.min(3, m.group(9).length()));
            if (m.group(10) != null) fmt += m.group(10).equals("Z") ? "'Z'" : m.group(10).contains(":") ? "XXX" : "XX";
        } else if (o.matches("\\d{4}-\\d{2}-\\d{2}")) fmt = "yyyy-MM-dd";
        else if (o.matches("\\d{17}")) fmt = "yyyyMMddHHmmssSSS";
        else if (o.matches("\\d{14}")) fmt = "yyyyMMddHHmmss";
        else return old;
        String v = new SimpleDateFormat(fmt, Locale.ENGLISH).format(NOW.get());
        if (m.matches() && m.group(9) != null && m.group(9).length() > 3) {
            int i = v.indexOf('.') + 4;
            v = v.substring(0, i) + "0".repeat(m.group(9).length() - 3) + v.substring(i);
        }
        return v;
    }

    /** One header value: the new service's provider, requester ID, API version, and today's timestamps. */
    static Object headerValue(String key, Object x) {
        if (x instanceof Map || x instanceof List) return x;
        String k = norm(key);
        String[] hv = HV.get();
        if (k.contains("providerid") && !hv[0].isEmpty()) return hv[0];
        if (k.contains("requesterid") && !hv[1].isEmpty()) return hv[1];
        if (k.contains("apiversion") && !hv[2].isEmpty()) return hv[2];
        if (k.contains("timestamp") && x instanceof String) return nowLike((String) x);
        return x;
    }

    @SuppressWarnings("unchecked")
    static Object headerValues(Object v) {
        if (v instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) m.put(e.getKey(), headerValue(e.getKey(), headerValues(e.getValue())));
            return m;
        }
        if (v instanceof List) { List<Object> l = new ArrayList<>(); for (Object x : (List<Object>) v) l.add(headerValues(x)); return l; }
        return v;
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
