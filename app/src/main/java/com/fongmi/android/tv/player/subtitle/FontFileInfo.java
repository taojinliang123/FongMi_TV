package com.fongmi.android.tv.player.subtitle;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 字体文件元信息读取（应用本地实现，解析 sfnt name 表）。
 * 只解析 sfnt name 表：family（nameID 16 优先，其次 1）与 style（nameID 17，其次 2）。
 * 支持单字体 TTF/OTF 与 TTC/OTC 集合（集合中每个字体为一个 face）。
 */
public final class FontFileInfo {

    public record Face(int index, String familyName, @Nullable String styleName, boolean inCollection) {
    }

    private FontFileInfo() {
    }

    public static String getFamilyName(File file) throws IOException {
        List<Face> faces = listFaces(file);
        return faces.isEmpty() ? "" : faces.get(0).familyName();
    }

    public static List<Face> listFaces(File file) throws IOException {
        byte[] data = readAll(file);
        List<Integer> offsets = fontOffsets(data);
        List<Face> faces = new ArrayList<>();
        boolean collection = offsets.size() > 1 || isCollection(data);
        for (int i = 0; i < offsets.size(); i++) {
            NameTable names = readNameTable(data, offsets.get(i));
            if (names == null || names.family.isEmpty()) continue;
            faces.add(new Face(i, names.family, names.style, collection));
        }
        if (faces.isEmpty() && !offsets.isEmpty()) throw new IOException("Font family name is missing");
        return faces;
    }

    private static byte[] readAll(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length();
            if (length <= 0 || length > Integer.MAX_VALUE) throw new IOException("Invalid font file");
            byte[] data = new byte[(int) length];
            input.readFully(data);
            return data;
        }
    }

    private static boolean isCollection(byte[] data) {
        return data.length >= 4 && data[0] == 't' && data[1] == 't' && data[2] == 'c' && data[3] == 'f';
    }

    private static List<Integer> fontOffsets(byte[] data) {
        List<Integer> offsets = new ArrayList<>();
        if (data.length < 12) return offsets;
        if (isCollection(data)) {
            int count = u32(data, 8);
            for (int i = 0; i < count && 12 + i * 4 + 4 <= data.length; i++) offsets.add(u32(data, 12 + i * 4));
        } else {
            offsets.add(0);
        }
        return offsets;
    }

    @Nullable
    private static NameTable readNameTable(byte[] data, int fontOffset) {
        if (fontOffset < 0 || fontOffset + 12 > data.length) return null;
        int tableCount = u16(data, fontOffset + 4);
        int nameOffset = -1;
        for (int i = 0; i < tableCount; i++) {
            int record = fontOffset + 12 + i * 16;
            if (record + 16 > data.length) break;
            if (data[record] == 'n' && data[record + 1] == 'a' && data[record + 2] == 'm' && data[record + 3] == 'e') {
                nameOffset = u32(data, record + 8);
                break;
            }
        }
        if (nameOffset < 0 || nameOffset + 6 > data.length) return null;
        int count = u16(data, nameOffset + 2);
        int stringOffset = u16(data, nameOffset + 4);
        String family = null, familyFallback = null, style = null, styleFallback = null;
        for (int i = 0; i < count; i++) {
            int record = nameOffset + 6 + i * 12;
            if (record + 12 > data.length) break;
            int platform = u16(data, record);
            int nameId = u16(data, record + 6);
            if (nameId != 1 && nameId != 2 && nameId != 16 && nameId != 17) continue;
            int length = u16(data, record + 8);
            int offset = nameOffset + stringOffset + u16(data, record + 10);
            if (offset < 0 || offset + length > data.length || length == 0) continue;
            String value = decode(data, offset, length, platform);
            if (value == null || value.isBlank()) continue;
            boolean windows = platform == 3 || platform == 0;
            switch (nameId) {
                case 16 -> { if (windows || family == null) family = value; }
                case 1 -> { if (windows || familyFallback == null) familyFallback = value; }
                case 17 -> { if (windows || style == null) style = value; }
                case 2 -> { if (windows || styleFallback == null) styleFallback = value; }
            }
        }
        String resolvedFamily = family != null ? family : familyFallback;
        if (resolvedFamily == null) return null;
        return new NameTable(resolvedFamily, style != null ? style : styleFallback);
    }

    @Nullable
    private static String decode(byte[] data, int offset, int length, int platform) {
        try {
            if (platform == 1) return new String(data, offset, length, StandardCharsets.ISO_8859_1).trim();
            if (length % 2 != 0) length--;
            return new String(data, offset, length, StandardCharsets.UTF_16BE).trim();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int u16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static int u32(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16) | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }

    private record NameTable(String family, @Nullable String style) {
    }
}
