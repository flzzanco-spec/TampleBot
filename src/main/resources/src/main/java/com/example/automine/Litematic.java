package com.example.automine;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

public final class Litematic {

    public record Entry(int x, int y, int z, String block) { }

    private Litematic() { }

    @SuppressWarnings("unchecked")
    public static List<Entry> load(Path file) throws IOException {
        Map<String, Object> root;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
            int type = in.readUnsignedByte();
            if (type != 10) throw new IOException("Gecersiz dosya (kok etiket compound degil).");
            in.readUTF();
            root = (Map<String, Object>) readPayload(in, 10);
        }

        Object regionsObj = root.get("Regions");
        if (!(regionsObj instanceof Map)) throw new IOException("Dosyada Regions bulunamadi.");
        Map<String, Object> regions = (Map<String, Object>) regionsObj;

        List<Entry> out = new ArrayList<>();
        for (Object ro : regions.values()) {
            Map<String, Object> r = (Map<String, Object>) ro;
            Map<String, Object> pos = (Map<String, Object>) r.get("Position");
            Map<String, Object> size = (Map<String, Object>) r.get("Size");
            int px = (Integer) pos.get("x"), py = (Integer) pos.get("y"), pz = (Integer) pos.get("z");
            int sx = (Integer) size.get("x"), sy = (Integer) size.get("y"), sz = (Integer) size.get("z");
            int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
            int minX = sx < 0 ? px + sx + 1 : px;
            int minY = sy < 0 ? py + sy + 1 : py;
            int minZ = sz < 0 ? pz + sz + 1 : pz;

            List<Object> pal = (List<Object>) r.get("BlockStatePalette");
            String[] names = new String[pal.size()];
            for (int i = 0; i < names.length; i++) {
                names[i] = (String) ((Map<String, Object>) pal.get(i)).get("Name");
            }
            long[] arr = (long[]) r.get("BlockStates");
            int bits = Math.max(2, Integer.SIZE - Integer.numberOfLeadingZeros(names.length - 1));
            long mask = (1L << bits) - 1L;

            for (int y = 0; y < ay; y++) {
                for (int z = 0; z < az; z++) {
                    for (int x = 0; x < ax; x++) {
                        long index = ((long) y * az + z) * ax + x;
                        long startBit = index * bits;
                        int startArr = (int) (startBit >>> 6);
                        int endArr = (int) (((index + 1) * bits - 1) >>> 6);
                        int offset = (int) (startBit & 63L);
                        long v;
                        if (startArr == endArr) {
                            v = (arr[startArr] >>> offset) & mask;
                        } else {
                            int endOffset = 64 - offset;
                            v = ((arr[startArr] >>> offset) | (arr[endArr] << endOffset)) & mask;
                        }
                        String name = names[(int) v];
                        if (name.equals("minecraft:air") || name.equals("minecraft:cave_air") || name.equals("minecraft:void_air")) continue;
                        out.add(new Entry(minX + x, minY + y, minZ + z, name));
                    }
                }
            }
        }
        return out;
    }

    private static Object readPayload(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1: return in.readByte();
            case 2: return in.readShort();
            case 3: return in.readInt();
            case 4: return in.readLong();
            case 5: return in.readFloat();
            case 6: return in.readDouble();
            case 7: { byte[] b = new byte[in.readInt()]; in.readFully(b); return b; }
            case 8: return in.readUTF();
            case 9: {
                int t = in.readUnsignedByte();
                int n = in.readInt();
                List<Object> l = new ArrayList<>();
                for (int i = 0; i < n; i++) l.add(readPayload(in, t));
                return l;
            }
            case 10: {
                Map<String, Object> m = new HashMap<>();
                while (true) {
                    int t = in.readUnsignedByte();
                    if (t == 0) break;
                    String name = in.readUTF();
                    m.put(name, readPayload(in, t));
                }
                return m;
            }
            case 11: { int[] a = new int[in.readInt()]; for (int i = 0; i < a.length; i++) a[i] = in.readInt(); return a; }
            case 12: { long[] a = new long[in.readInt()]; for (int i = 0; i < a.length; i++) a[i] = in.readLong(); return a; }
            default: throw new IOException("Bilinmeyen NBT tipi: " + type);
        }
    }
}
