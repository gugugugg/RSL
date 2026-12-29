package dev.rsl.exchange;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Java edition, big-endian named tags. Keep primitive widths and primitive arrays distinct. */
final class Nbt {
    private Nbt() {}

    static final class Compound extends LinkedHashMap<String,Object> {
        @Serial private static final long serialVersionUID = 1L;
        Compound(Object... pairs) {
            for (int i = 0; i < pairs.length; i += 2) put((String) pairs[i], pairs[i+1]);
        }
        int number(String key) { return ((Number) get(key)).intValue(); }
        Compound compound(String key) { return (Compound) get(key); }
        @SuppressWarnings("unchecked")
        List<Compound> compounds(String key) { return (List<Compound>) getOrDefault(key, List.of()); }
    }

    static Compound read(Path path) throws IOException {
        try (var file = new BufferedInputStream(Files.newInputStream(path))) {
            file.mark(2);
            boolean gzip = file.read() == 0x1f && file.read() == 0x8b;
            file.reset();
            try (var data = new DataInputStream(gzip ? new BufferedInputStream(new GZIPInputStream(file)) : file)) {
                if (data.readUnsignedByte() != 10) throw new IOException("NBT root must be a compound");
                data.readUTF();
                return (Compound) readValue(data, 10);
            }
        }
    }

    private static Object readValue(DataInputStream in, int type) throws IOException {
        return switch (type) {
            case 1 -> in.readByte();
            case 2 -> in.readShort();
            case 3 -> in.readInt();
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7 -> {
                byte[] a = new byte[in.readInt()];
                in.readFully(a);
                yield a;
            }
            case 8 -> in.readUTF();
            case 9 -> {
                int kind = in.readUnsignedByte(), n = in.readInt();
                var entries = new ArrayList<>();
                for (int i = 0; i < n; i++) entries.add(readValue(in, kind));
                yield entries;
            }
            case 10 -> {
                var value = new Compound();
                for (int t; (t = in.readUnsignedByte()) != 0; )
                    value.put(in.readUTF(), readValue(in, t));
                yield value;
            }
            case 11 -> {
                int[] a = new int[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                yield a;
            }
            case 12 -> {
                long[] a = new long[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                yield a;
            }
            default -> throw new IOException("Unknown NBT tag type " + type);
        };
    }

    static void write(Path path, Compound root) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(path))))) {
            out.writeByte(10);
            out.writeUTF("");
            writeValue(out, root);
        }
    }

    static int type(Object value) {
        return switch (value) {
            case Byte b -> 1;
            case Short s -> 2;
            case Integer i -> 3;
            case Long l -> 4;
            case Float f -> 5;
            case Double d -> 6;
            case byte[] b -> 7;
            case String s -> 8;
            case List<?> l -> 9;
            case Compound c -> 10;
            case int[] a -> 11;
            case long[] a -> 12;
            default -> throw new IllegalArgumentException("Not an NBT value: " + value);
        };
    }

    private static void writeValue(DataOutputStream out, Object value) throws IOException {
        switch (value) {
            case Byte b -> out.writeByte(b);
            case Short s -> out.writeShort(s);
            case Integer i -> out.writeInt(i);
            case Long l -> out.writeLong(l);
            case Float f -> out.writeFloat(f);
            case Double d -> out.writeDouble(d);
            case byte[] a -> { out.writeInt(a.length); out.write(a); }
            case String s -> out.writeUTF(s);
            case List<?> list -> {
                int kind = list.isEmpty() ? 0 : type(list.getFirst());
                out.writeByte(kind);
                out.writeInt(list.size());
                for (Object item : list) {
                    if (type(item) != kind) throw new IOException("NBT list has mixed element types");
                    writeValue(out, item);
                }
            }
            case Compound c -> {
                for (var e : c.entrySet()) {
                    out.writeByte(type(e.getValue()));
                    out.writeUTF(e.getKey());
                    writeValue(out, e.getValue());
                }
                out.writeByte(0);
            }
            case int[] a -> { out.writeInt(a.length); for (int i : a) out.writeInt(i); }
            case long[] a -> { out.writeInt(a.length); for (long l : a) out.writeLong(l); }
            default -> throw new IOException("Unsupported NBT value " + value);
        }
    }
}
