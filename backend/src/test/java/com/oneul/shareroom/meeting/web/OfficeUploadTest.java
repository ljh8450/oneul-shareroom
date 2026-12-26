package com.oneul.shareroom.meeting.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OfficeUploadTest {
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation";

    @Test
    void recognizesTheActualMainPartAndKeepsOriginalBytes() throws Exception {
        var docx = zip(office("word/document.xml", "document", DOCX));
        valid("DOCX", docx, DOCX);
        valid("xlsx", zip(office("xl/workbook.xml", "workbook", XLSX)), XLSX);
        valid("pptx", zip(office("ppt/presentation.xml", "presentation", PPTX)), PPTX);
        valid("hwpx", zip(hangul()), "application/hwp+zip");
        invalid("pptx", docx);
        invalid("docx", zip(office("word/document.xml", "workbook", DOCX)));
        invalid("docx", zip(office("word/document.xml", "document", PPTX)));
        invalid("hwpx", zip(Map.of("mimetype", "application/hwp+zip")));
        invalid("docx", Arrays.copyOf(docx, docx.length - 1));
        invalid("xlsx", "not a spreadsheet".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsPackedScriptsUnexpectedEntriesAndUnsafeManifests() throws Exception {
        for (String name : new String[]{"../out", "word/VbaProject.bin", "word/activeX/x.bin",
                "word/embeddings/payload.bin", "bin.exe", "WORD/DOCUMENT.XML"}) {
            var files = office("word/document.xml", "document", DOCX);
            files.put(name, "content");
            invalid("docx", zip(files));
        }
        var files = office("word/document.xml", "document", DOCX);
        files.replace("[Content_Types].xml", "<!DOCTYPE Types>" + files.get("[Content_Types].xml"));
        invalid("docx", zip(files));
        files = office("word/document.xml", "document", DOCX);
        files.replace("[Content_Types].xml", files.get("[Content_Types].xml").replace("</Types>",
                "<Default Extension='bin' ContentType='application/vnd.ms-office.vbaProject'/></Types>"));
        invalid("docx", zip(files));
        var hwpx = hangul();
        hwpx.put("META-INF/manifest.xml", "<manifest><encryption-data/></manifest>");
        invalid("hwpx", zip(hwpx));
        hwpx = hangul();
        hwpx.put("Scripts/sourceScripts.js", "unexpected");
        invalid("hwpx", zip(hwpx));
    }

    @Test
    void limitsPartCountAndExpandedSizeEvenIfArchiveIsSmall() throws Exception {
        var files = hangul();
        for (int i = 0; i < 4096; i++) files.put("a/" + i, "");
        invalid("hwpx", zip(files));
        files = hangul();
        String padding = " ".repeat(1024 * 1024);
        for (int i = 0; i < 64; i++) files.put("a/" + i, padding);
        invalid("hwpx", zip(files));
    }

    @Test
    void checksCompoundDocumentStreamsAndRejectsDisguisedOrProtectedFiles() {
        var hwp = compound("FileHeader", "DocInfo", "Section0");
        hwp.position(1024).put("HWP Document File".getBytes(StandardCharsets.US_ASCII));
        hwp.put(1024 + 35, (byte) 5);
        valid("hwp", hwp.array(), "application/x-hwp");
        invalid("doc", hwp.array());
        hwp.putInt(1024 + 36, 2);
        invalid("hwp", hwp.array());
        var doc = compound("WordDocument", "1Table", "Data");
        doc.putChar(1024, (char) 0xa5ec).putChar(1034, (char) 0x200);
        valid("doc", doc.array(), "application/msword");
        invalid("hwp", doc.array());
        var xls = compound("Workbook", "Info", "Data");
        xls.putChar(1024, (char) 0x0809).putChar(1026, (char) 8).putChar(1030, (char) 5);
        xls.putChar(1036, (char) 0x85).putChar(1038, (char) 8).putChar(1048, (char) 10);
        valid("xls", xls.array(), "application/vnd.ms-excel");
        xls.put(1045, (byte) 1);
        invalid("xls", xls.array());
        var ppt = compound("Current User", "PowerPoint Document", "Info");
        ppt.putChar(1026, (char) 0xff6).putInt(1036, 0xe391c05f);
        valid("ppt", ppt.array(), "application/vnd.ms-powerpoint");
        ppt.putInt(5120, 0x04000002).putInt(5124, 12).putInt(5132, 1);
        invalid("ppt", ppt.array());
        invalid("doc", compound("WordDocument", "1Table", "VBA").putChar(1024, (char) 0xa5ec)
                .putChar(1034, (char) 0x200).array());
        doc.putInt(48, Integer.MAX_VALUE);
        invalid("doc", doc.array());
        invalid("doc", new byte[512]);
    }

    private static Map<String, String> office(String part, String root, String type) {
        var map = new LinkedHashMap<String, String>();
        map.put("[Content_Types].xml", "<Types><Override PartName='/" + part
                + "' ContentType='" + type + ".main+xml'/></Types>");
        map.put(part, "<" + root + "/>");
        return map;
    }

    private static Map<String, String> hangul() {
        var map = new LinkedHashMap<String, String>();
        map.put("mimetype", "application/hwp+zip");
        map.put("Contents/content.hpf", "<package/>");
        map.put("Contents/section0.xml", "<sec/>");
        return map;
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var item : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(item.getKey()));
                zip.write(item.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    // Synthetic container with one directory, three regular streams and one FAT sector.
    private static ByteBuffer compound(String first, String second, String third) {
        var data = ByteBuffer.allocate(27 * 512).order(ByteOrder.LITTLE_ENDIAN);
        data.putLong(0, 0xe11ab1a1e011cfd0L).putChar(26, (char) 3).putChar(28, (char) 0xfffe)
                .putChar(30, (char) 9).putChar(32, (char) 6).putInt(44, 1).putInt(56, 4096).putInt(76, 25);
        int pos = 512;
        for (String name : new String[]{"Root Entry", first, second, third}) {
            data.position(pos).put(name.getBytes(StandardCharsets.UTF_16LE));
            data.putChar(pos + 64, (char) (2 + name.length() * 2)).put(pos + 66, (byte) (pos == 512 ? 5 : 2));
            if (pos != 512) data.putInt(pos + 116, 1 + 8 * ((pos - 640) / 128)).putLong(pos + 120, 4096L);
            pos += 128;
        }
        for (int i = 0; i < 25; i++) data.putInt(26 * 512 + 4 * i, i % 8 == 0 ? -2 : i + 1);
        return data;
    }

    private static void valid(String ext, byte[] data, String expected) {
        var file = new MockMultipartFile("file", "sample." + ext, "application/octet-stream", data);
        var target = new AttachmentUpload.Target(null, null, null, null);
        var saved = UploadInput.read(file, target.scope(), target, AttachmentUpload.Kind.ATTACHMENT);
        assertThat(saved.contentType()).isEqualTo(expected);
        assertThat(saved.bytes()).isEqualTo(data);
        assertThatThrownBy(() -> UploadInput.read(file, target.scope(), target, AttachmentUpload.Kind.CAPTURE))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> UploadInput.chat(file)).isInstanceOf(ApiFailure.class);
    }

    private static void invalid(String ext, byte[] data) {
        assertThat(OfficeDocument.identify(ext, data)).as(ext).isNull();
    }
}
