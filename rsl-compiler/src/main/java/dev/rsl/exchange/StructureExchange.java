package dev.rsl.exchange;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.exchange.Nbt.Compound;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.exchange.ExchangeObjects.*;

/** Physical structure exchange. Logical interfaces, verification and deployment are not inferred. */
public final class StructureExchange {
    private StructureExchange() {}
    public static final int DATA_VERSION = 5141;
    public record Export(List<Path> files, JsonObject report) {}
    public record Import(Blueprint blueprint, JsonObject report) {}

    static List<Integer> vec(Pos p) { return List.of(p.x(), p.y(), p.z()); }
    static Pos xyz(List<?> values) {
        return new Pos(((Number) values.get(0)).intValue(), ((Number) values.get(1)).intValue(),
                ((Number) values.get(2)).intValue());
    }
    static Pos size(Pos min, Pos max) { return max.sub(min).add(1,1,1); }

    private static boolean litematic(Path path) throws IOException {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".litematic")) return true;
        if (name.endsWith(".nbt")) return false;
        throw new IOException("Expected .nbt or .litematic: " + path);
    }

    static record State(String id, Map<String,String> properties) {
        State(Cell c) { this(c.block(), c.state()); }
        Compound tag(int dataVersion) {
            boolean modern = dataVersion >= 5006;
            var result = new Compound(modern ? "id" : "Name", id);
            if (!properties.isEmpty()) {
                var props = new Compound();
                props.putAll(new TreeMap<>(properties));
                result.put(modern ? "properties" : "Properties", props);
            }
            return result;
        }
        static State parse(Compound value) throws IOException {
            Object name = value.getOrDefault("id", value.get("Name"));
            if (!(name instanceof String id)) throw new IOException("Missing block identifier: " + value);
            var props = new TreeMap<String,String>();
            if (value.getOrDefault("properties", value.get("Properties")) instanceof Compound c)
                c.forEach((k,v) -> props.put(k, v.toString()));
            return new State(id, props);
        }
    }

    static class Palette {
        final Map<State,Integer> ids = new LinkedHashMap<>();
        int index(State state) { return ids.computeIfAbsent(state, ignored -> ids.size()); }
        List<Compound> tags(int version) { return ids.keySet().stream().map(s -> s.tag(version)).toList(); }
        static List<State> read(List<Compound> tags) throws IOException {
            var states = new ArrayList<State>();
            for (Compound c : tags) states.add(State.parse(c));
            return states;
        }
    }

    static final class Report {
        final JsonObject json;
        final JsonArray losses = new JsonArray(), regions = new JsonArray();
        Report(boolean lite, int version) {
            json = Json.obj("format", lite ? "litematic" : "structure_nbt", "dataVersion", version);
            json.add("losses", losses);
            json.add("regions", regions);
        }
        void loss(String kind, String part, Object detail) {
            losses.add(Json.obj("kind", kind, "part", part, "detail", detail));
        }
    }

    public static Export write(Path path, Blueprint bp) throws IOException {
        return write(path, bp, DATA_VERSION);
    }

    public static Export write(Path path, Blueprint bp, int dataVersion) throws IOException {
        boolean lite = litematic(path);
        var report = new Report(lite, dataVersion);
        report.json.addProperty("candidateId", bp.candidateId());
        report.json.addProperty("profileId", bp.profileId());
        report.json.addProperty("exchangeVersion", 2);
        report.json.add("parts", Json.GSON.toJsonTree(bp.parts()));
        report.json.addProperty("name",bp.name());
        ExchangeObjects.losses(bp,report,lite);
        report.json.addProperty("formatVersion", lite ? Litematic.VERSION : dataVersion);
        if (lite) report.json.addProperty("subVersion", Litematic.SUB_VERSION);
        if (!bp.ports().isEmpty()) report.loss("LOGICAL_PORTS", "*", bp.ports().stream().map(Port::name).toList());
        if (!bp.metadata().isEmpty()) report.loss("DESIGN_METADATA", "*", bp.metadata().keySet());
        var files = new ArrayList<Path>();
        boolean split = bp.parts().size() > 1 && (!lite || bp.parts().stream().map(Part::dimension).distinct().count() > 1);
        if (split) report.loss("PARTS_SPLIT", "*", "Place each file in its indicated dimension using the recorded local offset and anchor");
        if (bp.parts().isEmpty()) throw new IOException("Cannot export a structure without physical parts");
        for (int i = 0; i < bp.parts().size(); i++) {
            Part part = bp.parts().get(i);
            Path output = path;
            if (split) {
                String name = path.getFileName().toString();
                int ext = name.lastIndexOf('.');
                output = path.resolveSibling(name.substring(0, ext) + ".part-" + i + name.substring(ext));
            }
            List<Part> parts = split ? List.of(part) : bp.parts();
            for (Part p : parts) {
                report.loss("DIMENSION_AND_ANCHOR", p.id(), Json.obj("dimension", p.dimension(), "anchor", p.anchor(),
                        "localMin", p.min(), "file", output.getFileName().toString()));
                var reserved = new ArrayList<Pos>();
                int sources = 0;
                for (Cell cell : bp.cells()) if (p.id().equals(cell.part())) {
                    if (Blueprint.RESERVED.equals(cell.block())) reserved.add(cell.pos());
                    if (!cell.sources().isEmpty()) sources++;
                }
                if (sources != 0) report.loss("SOURCE_MAP", p.id(), sources);
                if (!reserved.isEmpty()) report.loss("RESERVED_SPACE", p.id(), reserved);
            }
            int first=report.regions.size();
            var root = lite ? Litematic.encode(bp, parts, dataVersion, report)
                    : vanilla(bp, part, dataVersion, report);
            for (int n=first;n<report.regions.size();n++)
                report.regions.get(n).getAsJsonObject().addProperty("file",output.getFileName().toString());
            Nbt.write(output, root);
            files.add(output);
            if (!split) break;
        }
        report.json.add("files", Json.GSON.toJsonTree(files.stream().map(p -> p.getFileName().toString()).toList()));
        Json.write(path.resolveSibling(path.getFileName() + ".exchange.json"), report.json);
        return new Export(List.copyOf(files), report.json);
    }

    private static Compound vanilla(Blueprint bp, Part part, int version, Report report) {
        var palette = new Palette();
        var blocks = new ArrayList<Compound>();
        var entities = new ArrayList<Compound>();
        var attached = new LinkedHashMap<Pos,Compound>();
        Pos min = part.min(), size = size(min, part.max());
        for (var tile : bp.blockEntities()) if (inPart(tile, part.id()))
            attached.put(floor(relative(tile, min)), pack(tile));
        for (Cell c : bp.cells()) if (c.part().equals(part.id()) && !Blueprint.RESERVED.equals(c.block())) {
            Pos pos = c.pos().sub(min);
            var block = new Compound("pos", vec(pos), "state", palette.index(new State(c)));
            if (attached.containsKey(pos)) block.put("nbt", attached.remove(pos));
            blocks.add(block);
        }
        if (!attached.isEmpty()) report.loss("UNATTACHED_BLOCK_ENTITIES", part.id(), attached.keySet());
        for (var e : bp.entities()) if (inPart(e, part.id())) {
            var pos = relative(e, min);
            var nbt = packEntity(e);
            nbt.put("Pos", pos);
            Pos blockPos = e.has("blockPos") ? Json.GSON.fromJson(e.get("blockPos"), Pos.class).sub(min) : floor(pos);
            entities.add(new Compound("pos", pos, "blockPos", vec(blockPos), "nbt", nbt));
        }
        report.regions.add(Json.obj("part", part.id(), "offset", min, "size", size,
                "blocks", blocks.size(), "entities", entities.size()));
        if (!min.equals(Pos.ZERO)) report.loss("NORMALIZED_ORIGIN", part.id(), min);
        return new Compound("DataVersion", version, "size", vec(size), "palette", palette.tags(version),
                "blocks", blocks, "entities", entities);
    }

    public static Import read(Path path, String profileId) throws IOException {
        return read(path, profileId, "minecraft:overworld", Pos.ZERO);
    }

    /** Restore placement from the exchange manifest when supplied, or from its adjacent companion. */
    public static Import readPlaced(Path path,String profileId,String dimension,Pos offset) throws IOException {
        return ExchangePlacement.read(path,profileId,dimension,offset);
    }

    /** Pass the external placement explicitly, e.g. the local minimum recorded for normalized vanilla NBT. */
    public static Import read(Path path, String profileId, String dimension, Pos offset) throws IOException {
        boolean lite = litematic(path);
        try {
            Compound root = Nbt.read(path);
            String field = lite ? "MinecraftDataVersion" : "DataVersion";
            var report = new Report(lite, root.containsKey(field) ? root.number(field) : -1);
            report.json.addProperty("file", path.getFileName().toString());
            report.json.addProperty("dimension", dimension);
            report.json.add("offset", Json.GSON.toJsonTree(offset));
            var imported = new Imported(path, dimension, report);
            if (lite) Litematic.decode(root, offset, imported);
            else readVanilla(root, offset, imported);
            return imported.result(profileId);
        } catch (ClassCastException | IndexOutOfBoundsException | NullPointerException | NegativeArraySizeException e) {
            throw new IOException("Invalid structure " + path, e);
        }
    }

    static final class Imported {
        final List<Part> parts = new ArrayList<>();
        final List<Cell> cells = new ArrayList<>();
        final List<JsonObject> entities = new ArrayList<>(), tiles = new ArrayList<>();
        final Report report;
        final String dimension, file;
        String name;
        Imported(Path path, String dimension, Report report) {
            this.file = this.name = path.getFileName().toString();
            this.dimension = dimension;
            this.report = report;
        }
        void part(String id, Pos anchor, Pos min, Pos size) {
            Pos max = min.add(size).add(-1,-1,-1);
            parts.add(new Part(id, dimension, anchor, min, max, min, max));
            report.regions.add(Json.obj("part", id, "anchor", anchor, "offset", min, "size", size));
        }
        void cell(String id, Pos position, State state) {
            var source = new Source(file, 0, 0, 0, 0, id, "import", List.of(position.key()));
            cells.add(new Cell(id, position, state.id(), state.properties(), id, Map.of("block", source)));
        }
        Import result(String profileId) {
            report.json.addProperty("blocks", cells.size());
            report.json.addProperty("entities", entities.size());
            report.json.addProperty("blockEntities", tiles.size());
            var bp = new Blueprint(Json.id("import"), Json.id("physical"), profileId, name, parts, cells, List.of(),
                    entities, tiles, Json.obj("exchange", report.json));
            return new Import(bp, report.json);
        }
    }

    private static void readVanilla(Compound root, Pos offset, Imported out) throws IOException {
        String part = Blueprint.MAIN;
        out.report.json.add("formatVersion", out.report.json.get("dataVersion"));
        out.part(part, offset, offset, xyz((List<?>)root.get("size")));
        List<Compound> tags = root.compounds("palette");
        if (root.get("palettes") instanceof List<?> alternatives && !alternatives.isEmpty()) {
            tags = ((List<?>) alternatives.getFirst()).stream().map(Compound.class::cast).toList();
            if (alternatives.size() > 1) out.report.loss("UNSELECTED_PALETTES", part, alternatives.size() - 1);
        }
        var palette = Palette.read(tags);
        for (var block : root.compounds("blocks")) {
            var pos = (List<?>) block.get("pos");
            out.cell(part, offset.add(xyz(pos)), palette.get(block.number("state")));
            if (block.containsKey("nbt")) out.tiles.add(unpack(part, offset, pos, block.compound("nbt"), true));
        }
        for (var entity : root.compounds("entities")) {
            var e = unpack(part, offset, (List<?>)entity.get("pos"), entity.compound("nbt"), false);
            if (entity.containsKey("blockPos")) e.add("blockPos", Json.GSON.toJsonTree(offset.add(xyz((List<?>)entity.get("blockPos")))));
            out.entities.add(e);
        }
    }
}
