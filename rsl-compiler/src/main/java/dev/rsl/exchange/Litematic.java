package dev.rsl.exchange;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.exchange.Nbt.Compound;
import dev.rsl.exchange.StructureExchange.*;
import java.io.IOException;
import java.util.*;
import static dev.rsl.exchange.ExchangeObjects.*;
import static dev.rsl.exchange.StructureExchange.*;

final class Litematic {
    static final int VERSION = 7, SUB_VERSION = 1;
    private Litematic() {}

    private static Compound vector(Pos p) {
        return new Compound("x", p.x(), "y", p.y(), "z", p.z());
    }
    private static Pos vector(Compound t) {
        return new Pos(t.number("x"), t.number("y"), t.number("z"));
    }
    private static int bits(int count) {
        return Math.max(2, Integer.SIZE - Integer.numberOfLeadingZeros(count - 1));
    }

    // Unlike chunk storage, a litematic palette index may straddle two adjacent longs.
    private static long[] packStates(int[] indices, int width) {
        var words = new long[Math.toIntExact(((long) indices.length * width + 63) >>> 6)];
        for (int i = 0; i < indices.length; i++) {
            long start = (long)i * width, value = indices[i];
            int word = (int)(start >>> 6), shift = (int)(start & 63);
            words[word] |= value << shift;
            if (shift + width > 64) words[word + 1] |= value >>> (64 - shift);
        }
        return words;
    }
    private static int paletteIndex(long[] words, int width, int index) {
        long start = (long)index * width;
        int word = (int)(start >>> 6), shift = (int)(start & 63);
        long value = words[word] >>> shift;
        if (shift + width > 64) value |= words[word + 1] << (64 - shift);
        return (int)(value & ((1L << width) - 1));
    }

    private record Box(Pos min, Pos size) {
        int volume() { return Math.multiplyExact(Math.multiplyExact(size.x(), size.z()), size.y()); }
        Pos max() { return min.add(size).add(-1,-1,-1); }
        Pos pos(int i) {
            int row = i / size.x();
            return min.add(i % size.x(), row / size.z(), row % size.z());
        }
        boolean contains(Pos p) {
            Pos q = p.sub(min);
            return q.x() >= 0 && q.x() < size.x() && q.y() >= 0 && q.y() < size.y()
                    && q.z() >= 0 && q.z() < size.z();
        }
    }

    /** A dense region would turn undefined positions into air. Grow only over assigned voxels. */
    private static List<Box> cover(Set<Pos> positions) {
        var todo = new TreeSet<>(positions);
        var result = new ArrayList<Box>();
        while (!todo.isEmpty()) {
            Pos min = todo.first();
            int x = 1, y = 1, z = 1;
            while (todo.contains(min.add(x,0,0))) x++;
            rows: while (true) {
                for (int i = 0; i < x; i++) if (!todo.contains(min.add(i,0,z))) break rows;
                z++;
            }
            layers: while (true) {
                for (int k = 0; k < z; k++) for (int i = 0; i < x; i++)
                    if (!todo.contains(min.add(i,y,k))) break layers;
                y++;
            }
            var box = new Box(min, new Pos(x, y, z));
            for (int i = 0; i < box.volume(); i++) todo.remove(box.pos(i));
            result.add(box);
        }
        return result;
    }

    static Compound encode(Blueprint bp, List<Part> parts, int version, Report report) {
        var regions = new Compound();
        int total = 0, occupied = 0;
        Pos min = null, max = null;
        var usedNames = new HashSet<String>();
        for (Part part : parts) usedNames.add(part.id());
        for (var part : parts) {
            String id = part.id();
            var cells = new HashMap<Pos,Cell>();
            for (var c : bp.cells()) if (id.equals(c.part()) && !Blueprint.RESERVED.equals(c.block())) {
                cells.put(c.pos(), c);
                if (c.material()) occupied++;
            }
            boolean carrier=cells.isEmpty();
            if (carrier) {
                var pos=part.min();
                cells.put(pos,new Cell(id,pos,"minecraft:structure_void",Map.of(),id,Map.of()));
                report.loss("EMPTY_REGION_CARRIER",id,pos);
            }
            var boxes = cover(cells.keySet());
            if (boxes.size() > 1) report.loss("SPARSE_PART_SPLIT", id, boxes.size());
            var tiles = new HashMap<Pos,JsonObject>();
            for (var tile : bp.blockEntities()) if (inPart(tile, id))
                tiles.put(floor(relative(tile, Pos.ZERO)), tile);
            var entities = new ArrayList<JsonObject>();
            for (var entity : bp.entities()) if (inPart(entity, id)) entities.add(entity);
            int suffix = 1;
            for (int i = 0; i < boxes.size(); i++) {
                Box box = boxes.get(i);
                String name = id;
                if (i != 0) do { name = id + "." + (++suffix); } while (!usedNames.add(name));
                var palette = new Palette();
                palette.index(new State(Blueprint.AIR, Map.of()));
                var tileList = new ArrayList<Compound>();
                var entityList = new ArrayList<Compound>();
                int[] indices = new int[box.volume()];
                for (int n = 0; n < indices.length; n++) {
                    Pos pos = box.pos(n);
                    indices[n] = palette.index(new State(cells.get(pos)));
                    var tile = tiles.remove(pos);
                    if (tile != null) {
                        var data = pack(tile);
                        data.putAll(vector(pos.sub(box.min())));
                        tileList.add(data);
                    }
                }
                for (var iter = entities.iterator(); iter.hasNext();) {
                    var entity = iter.next();
                    if (!box.contains(floor(relative(entity, Pos.ZERO))) && i + 1 < boxes.size()) continue;
                    var data = packEntity(entity);
                    data.put("Pos", relative(entity, box.min()));
                    entityList.add(data);
                    iter.remove();
                }
                var signed=signedExtent(bp,id,box);
                var corner=box.min().add(-lower(signed.x()),-lower(signed.y()),-lower(signed.z()));
                regions.put(name, new Compound("Position", vector(corner), "Size", vector(signed),
                        "BlockStatePalette", palette.tags(version), "BlockStates", packStates(indices, bits(palette.ids.size())),
                        "TileEntities", tileList, "Entities", entityList,
                        "PendingBlockTicks", List.of(), "PendingFluidTicks", List.of()));
                report.regions.add(Json.obj("part", id, "region", name, "offset", box.min(), "size", box.size(),"signedSize",signed,
                        "blocks", indices.length, "entities", entityList.size(),"carrier",carrier));
                total = Math.addExact(total, indices.length);
                min = min == null ? box.min() : new Pos(Math.min(min.x(), box.min().x()),
                        Math.min(min.y(), box.min().y()), Math.min(min.z(), box.min().z()));
                Pos end = box.max();
                max = max == null ? end : new Pos(Math.max(max.x(), end.x()), Math.max(max.y(), end.y()), Math.max(max.z(), end.z()));
            }
            if (!tiles.isEmpty()) report.loss("UNATTACHED_BLOCK_ENTITIES", id, tiles.keySet());
        }
        long time = System.currentTimeMillis();
        var meta = new Compound("Name", bp.name(), "Author", "RSL", "Description", bp.candidateId(),
                "RegionCount", regions.size(), "TotalVolume", total, "TotalBlocks", occupied,
                "EnclosingSize", vector(min == null ? Pos.ZERO : size(min,max)), "TimeCreated", time,
                "TimeModified", time, "PreviewImageData", new int[0]);
        return new Compound("Version", VERSION, "SubVersion", SUB_VERSION, "MinecraftDataVersion", version,
                "Metadata", meta, "Regions", regions);
    }

    private static int lower(int signedSize) { return Math.min(0, signedSize + 1); }

    private static Pos signedExtent(Blueprint bp,String id,Box box) {
        if (bp.metadata().has("exchange")) {
            var prior=bp.metadata().getAsJsonObject("exchange");
            if (prior.has("regions")) for (var region:prior.getAsJsonArray("regions")) {
                var row=region.getAsJsonObject();
                if (row.has("signedSize") && id.equals(row.get("part").getAsString())
                        && box.min().equals(Json.GSON.fromJson(row.get("offset"),Pos.class))) {
                    var signed=Json.GSON.fromJson(row.get("signedSize"),Pos.class);
                    if (box.size().equals(new Pos(Math.abs(signed.x()),Math.abs(signed.y()),Math.abs(signed.z()))))
                        return signed;
                }
            }
        }
        return box.size();
    }

    static void decode(Compound root, Pos offset, Imported out) throws IOException {
        int version = root.number("Version");
        if (version < 2 || version > VERSION) throw new IOException("Unsupported litematic version " + version);
        out.report.json.addProperty("formatVersion", version);
        if (root.containsKey("SubVersion")) out.report.json.addProperty("subVersion", root.number("SubVersion"));
        if (root.get("Metadata") instanceof Compound meta && meta.get("Name") instanceof String name) out.name = name;
        for (var entry : root.compound("Regions").entrySet()) {
            String id = entry.getKey();
            var region = (Compound) entry.getValue();
            Pos p = vector(region.compound("Position")).add(offset), signed = vector(region.compound("Size"));
            Pos min = p.add(lower(signed.x()), lower(signed.y()), lower(signed.z()));
            Pos dims = new Pos(Math.abs(signed.x()), Math.abs(signed.y()), Math.abs(signed.z()));
            var box = new Box(min, dims);
            out.part(id, p, min, dims);
            var rows=out.report.regions;
            rows.get(rows.size()-1).getAsJsonObject().add("signedSize",Json.GSON.toJsonTree(signed));
            var palette = Palette.read(region.compounds("BlockStatePalette"));
            int width = bits(palette.size());
            long[] words = (long[]) region.get("BlockStates");
            int count = box.volume();
            if (count <= 0 || (long)words.length * 64 < (long)width * count)
                throw new IOException("Invalid litematic size or block-state array for " + id);
            for (int i = 0; i < count; i++) {
                int index = paletteIndex(words, width, i);
                if (index >= palette.size()) throw new IOException("Missing palette index " + index + " in " + id);
                out.cell(id, box.pos(i), palette.get(index));
            }
            for (var tile : region.compounds("TileEntities"))
                out.tiles.add(unpack(id, min, vec(vector(tile)), tile, true));
            for (var entity : region.compounds("Entities"))
                out.entities.add(unpack(id, min, (List<?>)entity.get("Pos"), entity, false));
            for (String ticks : List.of("PendingBlockTicks", "PendingFluidTicks")) {
                var pending = region.compounds(ticks);
                if (!pending.isEmpty()) out.report.loss(ticks, id, pending.size());
            }
        }
    }
}
