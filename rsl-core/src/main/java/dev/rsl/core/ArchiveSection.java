package dev.rsl.core;

import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Blueprint.Source;
import java.io.*;
import java.util.*;

/** X is the fastest axis, then Z, then Y. Only explicitly assigned cells enter a section. */
final class ArchiveSection {
    record Material(String block, Map<String,String> state) {}
    record Origin(int ordinal, int position, String owner, Map<String,Integer> refs) {}
    record Origins(List<Source> dictionary, List<Origin> cells) {}
    record Encoding(byte[] bytes, BlueprintIO.Compression statistics) {}
    private record Shape(List<Integer> offsets, int[] materials) {}
    private record Instance(int origin, int shape, int[] materials) {}

    private final List<Origin> origins = new ArrayList<>();
    private final Map<Source,Integer> dictionary = new LinkedHashMap<>();
    private final Map<Integer,Material> blocks = new TreeMap<>();

    static Pos section(Pos p) {
        return new Pos(Math.floorDiv(p.x(),16), Math.floorDiv(p.y(),16), Math.floorDiv(p.z(),16));
    }

    private static int pack(Pos p) {
        return (p.y() & 15) << 8 | (p.z() & 15) << 4 | (p.x() & 15);
    }

    private static Pos unpack(int p) {
        return new Pos(p & 15, (p >>> 8) & 15, (p >>> 4) & 15);
    }

    void add(Cell cell) throws IOException {
        int position = pack(cell.pos());
        if (blocks.put(position, new Material(cell.block(), cell.state())) != null)
            throw new IOException("Duplicate blueprint cell " + cell.part() + " at " + cell.pos());
        var refs = new TreeMap<String,Integer>();
        new TreeMap<>(cell.sources()).forEach((key, src) -> refs.put(key,
                dictionary.computeIfAbsent(src, ignored -> dictionary.size())));
        // Local ordinals keep this entry reusable if another section gains or loses cells.
        origins.add(new Origin(origins.size(), position, cell.owner(), refs));
    }

    Origins origins() {
        return new Origins(List.copyOf(dictionary.keySet()), origins);
    }

    Encoding encode() throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            var palette = new LinkedHashMap<Material,Integer>();
            for (Material block : blocks.values()) palette.putIfAbsent(block, palette.size());
            out.writeShort(palette.size());
            for (Material m : palette.keySet()) {
                out.writeUTF(m.block());
                out.writeShort(m.state().size());
                for (var property : new TreeMap<>(m.state()).entrySet()) {
                    out.writeUTF(property.getKey());
                    out.writeUTF(property.getValue());
                }
            }

            // Normalize each owner's footprint to its minimum corner. States differing
            // from the first instance use patches, including orientation changes.
            var groups = new LinkedHashMap<String,List<Integer>>();
            origins.stream().sorted(Comparator.comparingInt(Origin::position))
                    .forEach(o -> groups.computeIfAbsent(o.owner(), k -> new ArrayList<>()).add(o.position()));
            var shapes = new ArrayList<Shape>();
            var shapeIds = new HashMap<List<Integer>,Integer>();
            var instances = new ArrayList<Instance>();
            for (var positions : groups.values()) {
                int x = 15, y = 15, z = 15;
                for (int p : positions) {
                    Pos local = unpack(p);
                    x = Math.min(x, local.x());
                    y = Math.min(y, local.y());
                    z = Math.min(z, local.z());
                }
                int origin = pack(new Pos(x, y, z));
                var offsets = positions.stream().map(p -> p - origin).toList();
                int[] values = positions.stream().mapToInt(p -> palette.get(blocks.get(p))).toArray();
                int shape = shapeIds.computeIfAbsent(offsets, key -> {
                    shapes.add(new Shape(key, values));
                    return shapes.size() - 1;
                });
                instances.add(new Instance(origin, shape, values));
            }

            int bits = bitsFor(palette.size());
            out.writeShort(shapes.size());
            for (Shape shape : shapes) {
                out.writeShort(shape.offsets().size());
                for (int offset : shape.offsets()) out.writeShort(offset);
                writePacked(out, bits, shape.materials());
            }
            out.writeShort(instances.size());
            int totalPatches = 0;
            for (Instance instance : instances) {
                out.writeShort(instance.origin());
                out.writeShort(instance.shape());
                int[] base = shapes.get(instance.shape()).materials(), actual = instance.materials();
                int patches = 0;
                for (int i = 0; i < base.length; i++) if (actual[i] != base[i]) patches++;
                out.writeShort(patches);
                totalPatches += patches;
                for (int i = 0; i < base.length; i++) if (actual[i] != base[i]) {
                    out.writeShort(i);
                    out.writeShort(actual[i]);
                }
            }
            return new Encoding(buffer.toByteArray(), new BlueprintIO.Compression(
                    palette.size(), bits, shapes.size(), instances.size(), totalPatches));
        }
    }

    private static int bitsFor(int count) {
        return Integer.SIZE - Integer.numberOfLeadingZeros(count - 1);
    }

    private static void writePacked(DataOutputStream out, int bits, int[] ids) throws IOException {
        int word = 0, filled = 0;
        for (int id : ids) {
            word |= id << filled;
            filled += bits;
            while (filled >= 8) {
                out.writeByte(word);
                word >>>= 8;
                filled -= 8;
            }
        }
        if (filled > 0) out.writeByte(word);
    }

    private static int[] readPacked(DataInputStream in, int bits, int count) throws IOException {
        int[] ids = new int[count];
        int word = 0, remaining = 0;
        for (int i = 0; i < count; i++) {
            while (remaining < bits) {
                word |= in.readUnsignedByte() << remaining;
                remaining += 8;
            }
            ids[i] = word & ((1 << bits) - 1);
            word >>>= bits;
            remaining -= bits;
        }
        return ids;
    }

    static Map<Integer,Material> decode(InputStream input) throws IOException {
        var in = new DataInputStream(new BufferedInputStream(input));
        var palette = new Material[in.readUnsignedShort()];
        for (int i = 0; i < palette.length; i++) {
            String block = in.readUTF();
            var state = new TreeMap<String,String>();
            for (int n = in.readUnsignedShort(); n > 0; n--) state.put(in.readUTF(), in.readUTF());
            palette[i] = new Material(block, state);
        }
        Shape[] shapes = new Shape[in.readUnsignedShort()];
        for (int i = 0; i < shapes.length; i++) {
            int size = in.readUnsignedShort();
            var offsets = new ArrayList<Integer>(size);
            for (int n = 0; n < size; n++) offsets.add(in.readUnsignedShort());
            shapes[i] = new Shape(offsets, readPacked(in, bitsFor(palette.length), size));
        }
        var cells = new HashMap<Integer,Material>();
        for (int n = in.readUnsignedShort(); n > 0; n--) {
            int origin = in.readUnsignedShort();
            Shape shape = shapes[in.readUnsignedShort()];
            int patches = in.readUnsignedShort();
            int[] ids = patches == 0 ? shape.materials() : shape.materials().clone();
            for (int i = 0; i < patches; i++) ids[in.readUnsignedShort()] = in.readUnsignedShort();
            for (int i = 0; i < ids.length; i++) {
                int position = origin + shape.offsets().get(i);
                if (position >= 4096 || cells.put(position, palette[ids[i]]) != null)
                    throw new IOException("Invalid section position " + position);
            }
        }
        return cells;
    }

    static void restore(String part, Pos section, Map<Integer,Material> blocks, Origins index,
                        java.util.function.BiConsumer<Integer,Cell> emit) throws IOException {
        Pos corner = section.scale(16);
        if (blocks.size() != index.cells().size()) throw new IOException("Cell index mismatch in " + section);
        for (Origin o : index.cells()) {
            var sources = new HashMap<String,Source>();
            o.refs().forEach((name, id) -> sources.put(name, index.dictionary().get(id)));
            var m = blocks.remove(o.position());
            if (m == null) throw new IOException("Unmapped cell " + o.position() + " in " + section);
            emit.accept(o.ordinal(), new Cell(part, corner.add(unpack(o.position())), m.block(),
                    m.state(), o.owner(), sources));
        }
    }
}
