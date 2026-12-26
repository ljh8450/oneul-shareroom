package com.oneul.shareroom.meeting.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Bounded, read-only identification of OLE compound documents (MS-CFB 2.2–2.7). */
final class CompoundDocument {
    private static final int END = -2;
    private static final int MINI = 64;
    private static final int CUTOFF = 4096;
    private static final int MAX_ENTRIES = 4096;
    private final ByteBuffer data;
    private final int sectorSize;
    private final int[] fat;
    private final BitSet claimed = new BitSet();
    private final BitSet miniClaimed = new BitSet();
    private final ByteBuffer miniFat;
    private final ByteBuffer miniData;
    private final Map<String, Entry> streams = new HashMap<>();

    private record Entry(int sector, int length) {}

    static String identify(String extension, byte[] bytes) throws IOException {
        var file = new CompoundDocument(bytes);
        return switch (extension) {
            case "hwp" -> file.hangul() ? "application/x-hwp" : null;
            case "doc" -> file.word() ? "application/msword" : null;
            case "xls" -> file.excel() ? "application/vnd.ms-excel" : null;
            case "ppt" -> file.presentation() ? "application/vnd.ms-powerpoint" : null;
            default -> null;
        };
    }

    private CompoundDocument(byte[] bytes) throws IOException {
        data = little(bytes);
        require(bytes.length >= 512 && data.getLong(0) == 0xe11ab1a1e011cfd0L && data.getChar(28) == 0xfffe);
        int version = data.getChar(26);
        sectorSize = version == 3 ? 512 : 4096;
        require((version == 3 || version == 4) && bytes.length % sectorSize == 0
                && data.getChar(30) == (version == 3 ? 9 : 12) && data.getChar(32) == 6
                && data.getInt(56) == CUTOFF);
        int sectors = bytes.length / sectorSize - 1;
        int count = data.getInt(44);
        require(count > 0 && count <= sectors && count * (sectorSize / 4) >= sectors);
        fat = new int[sectors];
        int slot = 76;
        int more = data.getInt(68);
        int index = 0;
        for (int i = 0; i < count; i++, slot += 4) {
            // The header has 109 slots. The last slot in each following DIFAT sector is a link.
            if (i == 109 || i > 109 && slot % sectorSize == sectorSize - 4) {
                slot = claim(more);
                more = data.getInt(slot + sectorSize - 4);
            }
            int offset = claim(data.getInt(slot));
            for (int f = 0; f < sectorSize && index < sectors; f += 4) fat[index++] = data.getInt(offset + f);
        }
        Entry root = null;
        int entries = 0;
        for (int id = data.getInt(48); id != END; id = fat[id]) {
            int sector = claim(id);
            for (int pos = sector; pos < sector + sectorSize; pos += 128) {
                require(++entries <= MAX_ENTRIES);
                int kind = data.get(pos + 66);
                if (kind == 0) continue;
                int n = data.getChar(pos + 64);
                require(n >= 4 && n <= 64 && n % 2 == 0 && data.getChar(pos + n - 2) == 0);
                var name = new String(bytes, pos, n - 2, StandardCharsets.UTF_16LE).toLowerCase(Locale.ROOT);
                require(!name.contains("\0") && !name.contains("vba") && !name.equals("macros")
                        && !name.equals("objectpool") && !name.equals("encryptioninfo")
                        && !name.equals("encryptedpackage") && !name.endsWith(".ole"));
                if (kind == 1) continue;
                require(kind == 2 || kind == 5 && entries == 1);
                long size = version == 3 ? data.getInt(pos + 120) : data.getLong(pos + 120);
                require(size >= 0 && size <= bytes.length);
                var entry = new Entry(data.getInt(pos + 116), (int) size);
                if (kind == 5) root = entry;
                else if (size != 0) require(streams.put(name, entry) == null);
            }
        }
        require(root != null);
        int miniCount = data.getInt(64);
        require(miniCount >= 0 && miniCount <= sectors);
        miniFat = read(new Entry(data.getInt(60), miniCount * sectorSize), false, bytes.length);
        miniData = read(root, false, bytes.length);
    }

    private int claim(int id) throws IOException {
        require(id >= 0 && id < fat.length && !claimed.get(id));
        claimed.set(id);
        return (id + 1) * sectorSize;
    }

    private ByteBuffer stream(String name, int limit) throws IOException {
        var entry = streams.get(name);
        require(entry != null && entry.length > 0);
        return read(entry, entry.length < CUTOFF, limit);
    }

    private ByteBuffer read(Entry entry, boolean mini, int limit) throws IOException {
        var result = new byte[Math.min(entry.length, limit)];
        int unit = mini ? MINI : sectorSize;
        int id = entry.sector;
        for (int pos = 0; pos < entry.length; pos += unit) {
            int offset;
            if (mini) {
                require(id >= 0 && id < miniFat.capacity() / 4 && id < miniData.capacity() / MINI
                        && !miniClaimed.get(id));
                miniClaimed.set(id);
                offset = id * MINI;
                id = miniFat.getInt(id * 4);
            } else {
                offset = claim(id);
                id = fat[id];
            }
            if (pos < result.length) (mini ? miniData : data).get(offset, result, pos, Math.min(result.length - pos, unit));
        }
        require(entry.length == 0 || id == END);
        return little(result);
    }

    private boolean hangul() throws IOException {
        var header = stream("fileheader", 40);
        if (header.capacity() != 40 || !new String(header.array(), 0, 17, StandardCharsets.US_ASCII)
                .equals("HWP Document File") || header.get(35) != 5) return false;
        int flags = header.getInt(36);
        if ((flags & 0x516) != 0) return false; // Password, distribution, DRM or certificate protection.
        stream("docinfo", 1);
        stream("section0", 1);
        if (!streams.containsKey("defaultjscript")) return (flags & 8) == 0;
        require(streams.get("defaultjscript").length <= 2048);
        var scripts = stream("defaultjscript", 2048);
        if ((flags & 1) != 0) {
            try (var inflater = new Inflater(true);
                 var input = new InflaterInputStream(new ByteArrayInputStream(scripts.array()), inflater)) {
                scripts = little(input.readNBytes(2049));
                require(scripts.capacity() <= 2048 && inflater.finished());
            }
        }
        // Each script carries a UTF-16 unit count. Allow only the empty Hancom initialization.
        for (int i = 0; i <= 4 && scripts.remaining() >= 4; i++) {
            int units = scripts.getInt();
            if (units == -1) return !scripts.hasRemaining();
            require(units >= 0 && units <= scripts.remaining() / 2 && (i < 2 || units == 0));
            var script = new String(scripts.array(), scripts.position(), units * 2, StandardCharsets.UTF_16LE);
            if (!OfficeDocument.defaultScript(i == 0, script)) return false;
            scripts.position(scripts.position() + units * 2);
        }
        return false;
    }

    private boolean word() throws IOException {
        var word = stream("worddocument", 12);
        if (word.getChar(0) != 0xa5ec || (word.getChar(10) & 0x8100) != 0) return false;
        stream((word.getChar(10) & 0x200) == 0 ? "0table" : "1table", 1);
        return true;
    }

    private boolean excel() throws IOException {
        var book = stream(streams.containsKey("workbook") ? "workbook" : "book", data.capacity());
        if (book.getChar(0) != 0x0809 || book.getChar(6) != 5) return false;
        boolean sheet = false;
        for (int p = 0; p + 4 <= book.capacity();) {
            int type = book.getChar(p);
            int size = book.getChar(p + 2);
            require(size <= book.capacity() - p - 4);
            if (type == 0x2f || type == 0xd3) return false; // FilePass, ObProj.
            if (type == 0x85) {
                require(size >= 8);
                int kind = book.get(p + 9); // BoundSheet8: worksheet or chart.
                if (kind != 0 && kind != 2) return false;
                sheet = true;
            }
            if (type == 0x0a) return sheet;
            p += 4 + size;
        }
        return false;
    }

    private boolean presentation() throws IOException {
        var user = stream("current user", 16);
        if (user.getChar(2) != 0x0ff6 || user.getInt(12) != 0xe391c05f) return false;
        var ppt = stream("powerpoint document", data.capacity());
        // VBAInfoAtom may be nested in a document container and VBA need not use a separate stream.
        for (int i = 0; i + 20 <= ppt.capacity(); i++) {
            if (ppt.getInt(i) == 0x04000002 && ppt.getInt(i + 4) == 12 && ppt.getInt(i + 12) != 0) return false;
        }
        return ppt.capacity() >= 8 && Integer.toUnsignedLong(ppt.getInt(4)) <= ppt.capacity() - 8;
    }

    private static ByteBuffer little(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid compound document");
    }
}
