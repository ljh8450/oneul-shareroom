package com.oneul.shareroom.meeting.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

/** Recognize document containers only. No extraction to disk, rendering, or external resource access. */
final class OfficeDocument {
    private static final String OOXML = "application/vnd.openxmlformats-officedocument.";
    private static final int MAX_PARTS = 4096;
    private static final int MAX_EXPANDED = 64 * 1024 * 1024;
    private static final int MAX_MANIFEST = 1024 * 1024;
    private static final Pattern ACTIVE = Pattern.compile(
            "(^|/)(activex|macrosheets|embeddings|encryptedpackage)(/|$)|vba(project|data)|"
            + "\\.(exe|com|bat|cmd|msi|ps1|scr|hta|vbs|js|jse|dll|jar|lnk|ole)$");

    private record Format(String type, String path, String root) {}
    private record Part(int size, int compressed, long crc) {}

    static boolean supports(String type) {
        return type.startsWith(OOXML) || switch (type) {
            case "application/hwp+zip", "application/x-hwp", "application/msword",
                    "application/vnd.ms-excel", "application/vnd.ms-powerpoint" -> true;
            default -> false;
        };
    }

    static String identify(String extension, byte[] data) {
        try {
            var format = switch (extension) {
                case "docx" -> new Format(OOXML + "wordprocessingml.document", "word/document.xml", "document");
                case "xlsx" -> new Format(OOXML + "spreadsheetml.sheet", "xl/workbook.xml", "workbook");
                case "pptx" -> new Format(OOXML + "presentationml.presentation", "ppt/presentation.xml", "presentation");
                case "hwpx" -> new Format("application/hwp+zip", "Contents/section0.xml", "sec");
                default -> null;
            };
            if (format != null) return packageMatches(format, data) ? format.type : null;
            return CompoundDocument.identify(extension, data);
        } catch (IOException | XMLStreamException | IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return null;
        }
    }

    // Cross-check the directory read by desktop editors with the local entries read by the JDK.
    // Reject ZIP64, split archives and ambiguous duplicate paths. Documents are at most 10 MiB.
    private static Map<String, Part> directory(byte[] data) throws IOException {
        var b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int end = data.length - 22;
        while (end >= 0 && end >= data.length - 22 - 65535
                && (b.getInt(end) != 0x06054b50 || end + 22 + b.getChar(end + 20) != data.length)) end--;
        require(end >= 0 && b.getInt(end) == 0x06054b50 && b.getInt(end + 4) == 0);
        int count = b.getChar(end + 10);
        int start = b.getInt(end + 16);
        require(count > 0 && count <= MAX_PARTS && count == b.getChar(end + 8)
                && start > 0 && start < end && b.getInt(end + 12) == end - start);
        Map<String, Part> parts = new HashMap<>();
        int budget = MAX_EXPANDED;
        int pos = start;
        for (int i = 0; i < count; i++) {
            require(b.getInt(pos) == 0x02014b50 && (b.getChar(pos + 8) & 1) == 0);
            int len = b.getChar(pos + 28);
            int local = b.getInt(pos + 42);
            require(len > 0 && len <= 1024 && local >= 0 && local < start
                    && b.getInt(local) == 0x04034b50 && len == b.getChar(local + 26));
            var name = new String(data, pos + 46, len, StandardCharsets.UTF_8);
            require(name.equals(new String(data, local + 30, len, StandardCharsets.UTF_8))
                    && !name.startsWith("/") && !name.contains("\\") && !name.contains(":")
                    && !name.contains("\0") && !name.contains("//") && !("/" + name).contains("/../")
                    && !("/" + name).contains("/./"));
            var part = new Part(b.getInt(pos + 24), b.getInt(pos + 20), Integer.toUnsignedLong(b.getInt(pos + 16)));
            require(part.size >= 0 && part.size <= budget && part.compressed >= 0 && part.compressed <= start);
            budget -= part.size;
            require(parts.put(name.toLowerCase(Locale.ROOT), part) == null);
            pos += 46 + len + b.getChar(pos + 30) + b.getChar(pos + 32);
        }
        require(pos == end);
        return parts;
    }

    private static boolean packageMatches(Format f, byte[] data) throws IOException, XMLStreamException {
        var parts = directory(data);
        boolean hangul = f.type.equals("application/hwp+zip");
        boolean manifest = false, body = false, mime = false;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName();
                String key = name.toLowerCase(Locale.ROOT);
                var part = parts.remove(key);
                require(part != null);
                boolean header = hangul && (key.equals("scripts/headerscripts.js") || key.equals("scripts/headerscripts"));
                boolean source = hangul && (key.equals("scripts/sourcescripts.js") || key.equals("scripts/sourcescripts"));
                boolean metadata = name.equals(hangul ? "Contents/content.hpf" : "[Content_Types].xml");
                boolean container = hangul && name.equals("META-INF/manifest.xml");
                boolean type = hangul && name.equals("mimetype");
                boolean document = name.equals(f.path);
                if (header || source) require(part.size <= 1024);
                else require(!ACTIVE.matcher(key).find() && (!key.startsWith("scripts/") || entry.isDirectory()));
                if (metadata || container || type) require(part.size <= MAX_MANIFEST);

                int sample = metadata || container || type || header || source ? part.size
                        : document ? Math.min(65536, part.size) : 0;
                byte[] prefix = zip.readNBytes(sample);
                // Never trust the declared sizes or let closeEntry drain an unbounded stream.
                int remaining = part.size - prefix.length;
                for (int n; (n = zip.read(buffer)) != -1;) {
                    remaining -= n;
                    require(remaining >= 0);
                }
                require(remaining == 0 && part.crc == entry.getCrc() && part.compressed == entry.getCompressedSize());
                if (header || source) {
                    require(defaultScript(header, new String(prefix, StandardCharsets.UTF_16LE)));
                } else if (type) {
                    mime = new String(prefix, StandardCharsets.US_ASCII).strip().equals(f.type);
                } else if (metadata || container) {
                    require(checkXml(prefix, f, container ? "manifest" : hangul ? "package" : "Types", false));
                    if (metadata) manifest = true;
                } else if (document) {
                    body = checkXml(prefix, f, f.root, true);
                }
            }
        }
        return parts.isEmpty() && body && manifest && (!hangul || mime);
    }

    private static boolean checkXml(byte[] xml, Format f, String root, boolean firstOnly) throws XMLStreamException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var parser = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
        boolean seen = false, declared = !root.equals("Types");
        try {
            while (parser.hasNext()) {
                int event = parser.next();
                if (event == XMLStreamConstants.DTD) return false;
                if (event != XMLStreamConstants.START_ELEMENT) continue;
                String local = parser.getLocalName();
                if (!seen) {
                    if (!local.equals(root)) return false;
                    if (firstOnly) return true;
                    seen = true;
                }
                if (local.equals("encryption-data")) return false;
                String type = parser.getAttributeValue(null, "ContentType");
                if (type == null) continue;
                String lower = type.toLowerCase(Locale.ROOT);
                if (lower.contains("macro") || lower.contains("vba") || lower.contains("activex")
                        || lower.contains("oleobject")) return false;
                if (local.equals("Override") && ("/" + f.path).equals(parser.getAttributeValue(null, "PartName"))) {
                    if (declared || !type.equals(f.type + ".main+xml")) return false;
                    declared = true;
                }
            }
            return seen && declared;
        } finally {
            parser.close();
        }
    }

    // Blank Hancom documents can contain this initialization and an empty event handler.
    static boolean defaultScript(boolean header, String script) {
        String value = script.replace("\ufeff", "").strip().replace("\r\n", "\n");
        return value.isEmpty() || value.equals(header
                ? "var Documents = XHwpDocuments;\nvar Document = Documents.Active_XHwpDocument;"
                : "function OnDocument_New()\n{\n\t//todo : \n}");
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid document package");
    }
}
