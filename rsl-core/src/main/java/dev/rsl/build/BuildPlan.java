package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.Transform;
import dev.rsl.space.SpatialRules;

import java.util.*;

/** Physical addresses and installation order for an immutable candidate. */
public record BuildPlan(String candidateId, String designId, String profileId, String compiledProfile,
                        Map<String, Mount> mounts, List<Step> steps, List<String> warnings) {
    public static final class Incompatible extends IllegalArgumentException {
        public final JsonObject comparison;
        private Incompatible(JsonObject comparison) {
            super(comparison.get("status").getAsString()+" "+comparison.get("conflicts")+" "+comparison.get("missing"));
            this.comparison=comparison;
        }
    }
    public record Mount(String dimension, Pos anchor, Pos target, String up, String forward, String mirror) {
        public Transform transform() { return Transform.placement(anchor, target, up, forward, mirror); }
    }
    public enum Kind { CLEAR, RESERVE, TEMP, BLOCK, ENTITY, SLOT, REMOVE_TEMP }
    public record Registry(Set<String> dimensions,Set<String> blocks,Set<String> entities,Set<String> items) {}

    /** Construction dependencies come from the selected machine, never from scenarios or their snapshots. */
    public static Registry registry(Blueprint bp) {
        var required=new Registry(new TreeSet<>(),new TreeSet<>(),new TreeSet<>(),new TreeSet<>());
        for (var part:bp.parts()) required.dimensions.add(part.dimension());
        for (var cell:bp.cells()) if (cell.material()) required.blocks.add(cell.block());
        for (var temp:array(bp.metadata(),"temporary"))
            required.blocks.add(temp.getAsJsonObject().get("id").getAsString());
        for (var entity:bp.entities()) {
            var id=entity.get("id").getAsString();
            required.entities.add(id);
            var nbt=entity.getAsJsonObject("nbt");
            if (id.equals("minecraft:item") && nbt!=null && nbt.has("Item"))
                required.items.add(nbt.getAsJsonObject("Item").get("id").getAsString());
        }
        for (var hosts:List.of(bp.blockEntities(),bp.entities())) for (var host:hosts)
            for (var row:array(host,"inventory")) required.items.add(row.getAsJsonObject().get("id").getAsString());
        return required;
    }
    public static JsonObject anchors(Blueprint bp,String part) {
        var result=new JsonObject();
        var all=bp.metadata().getAsJsonObject("anchors");
        if (all!=null && all.has("") && all.getAsJsonObject("").has("named"))
            result=all.getAsJsonObject("").getAsJsonObject("named").deepCopy();
        var parts=bp.metadata().getAsJsonObject("partBindings");
        if (parts!=null && parts.has(part) && parts.getAsJsonObject(part).has("named")) {
            for (var e:parts.getAsJsonObject(part).getAsJsonObject("named").entrySet())
                result.add(e.getKey(),e.getValue().deepCopy());
        }
        return result;
    }
    /** Installation settings are distinct from transient redstone, occupancy and extension states. */
    public static boolean stableSetting(String block,String property) {
        // Vanilla transient names are also used by mods for durable placement settings.
        if (!block.startsWith("minecraft:")) return true;
        return switch(property) {
            case "lit","power","locked","triggered","occupied","extended","enabled" -> false;
            case "powered" -> block.equals("minecraft:lever");
            case "north","east","south","west" -> !block.equals("minecraft:redstone_wire");
            default -> true;
        };
    }
    public record Step(int index, Kind kind, String part, String dimension, Pos pos,
                       String block, Map<String,String> state, String item, int cost,
                       Pos support, Pos partner, String owner, JsonObject data) {
        public String location() { return dimension + "@" + pos.key(); }
        public boolean physical() { return kind == Kind.BLOCK || kind == Kind.TEMP; }
        public int slot() { return data.get("slot").getAsInt(); }
        public boolean fluid() { return block.equals("minecraft:water") || block.equals("minecraft:lava"); }
        public Pos travel() { return data.has("travel") ? Json.GSON.fromJson(data.get("travel"),Pos.class) : null; }
        public boolean hazardous() {
            return Set.of("minecraft:water", "minecraft:lava", "minecraft:tnt", "minecraft:observer",
                    "minecraft:piston", "minecraft:sticky_piston", "minecraft:dispenser",
                    "minecraft:dropper").contains(block) || "true".equals(state.get("waterlogged"));
        }
        private int phase() {
            return switch (kind) {
                case CLEAR, RESERVE -> 0;
                case TEMP -> 1;
                case BLOCK -> switch (block) {
                    case "minecraft:redstone_block", "minecraft:redstone_torch",
                         "minecraft:redstone_wall_torch", "minecraft:lever" -> 7;
                    case "minecraft:redstone_wire", "minecraft:comparator", "minecraft:repeater" -> 4;
                    default -> support == null ? 2 : 3;
                };
                case ENTITY -> 5;
                case SLOT -> block.equals("minecraft:hopper") ? 8 : 6;
                case REMOVE_TEMP -> 9;
            };
        }
        Step numbered(int number) {
            return new Step(number, kind, part, dimension, pos, block, state, item, cost, support, partner, owner, data);
        }
    }

    public static BuildPlan create(Blueprint bp, TargetProfile profile, Map<String,Mount> mounts) {
        return create(bp,profile,mounts,null);
    }

    public static BuildPlan create(Blueprint bp, TargetProfile profile, Map<String,Mount> mounts, TargetProfile compiled) {
        var comparison=ProfileComparison.deployment(bp,profile,compiled);
        var unavailable=new LinkedHashSet<String>();
        var required=registry(bp);
        for (var id:required.dimensions) if (!profile.dimensions().contains(id)) unavailable.add("dimension "+id);
        for (var id:required.blocks) if (!profile.blocks().contains(id)) unavailable.add("block "+id);
        for (var id:required.entities) if (!profile.entities().contains(id)) unavailable.add("entity "+id);
        for (var id:required.items) if (!profile.items().contains(id)) unavailable.add("item "+id);
        if (!unavailable.isEmpty()) {
            unavailable.forEach(comparison.getAsJsonArray("missing")::add);
            comparison.addProperty("compatible",false);
            comparison.addProperty("status","MISSING_DEPENDENCIES");
        }
        if (!comparison.get("compatible").getAsBoolean()) throw new Incompatible(comparison);
        var steps = new ArrayList<Step>();
        var occupied = new HashMap<String,Step>();
        var warnings = new ArrayList<String>();
        for (var part : bp.parts()) {
            Mount m = mounts.get(part.id());
            if (m == null || !part.dimension().equals(m.dimension()))
                throw new IllegalArgumentException("Missing placement or dimension mismatch " + part.id());
            profile.dimension(m.dimension());
        }
        var cells = new ArrayList<>(bp.cells());
        for (var temp : array(bp.metadata(), "temporary")) {
            var t = temp.getAsJsonObject();
            cells.add(new Blueprint.Cell(t.get("part").getAsString(), Json.GSON.fromJson(t.get("pos"), Pos.class),
                    t.get("id").getAsString(), Map.of(), "rsl:temporary", Map.of()));
        }
        for (var cell : cells) {
            Mount m = mounts.get(cell.part());
            Transform tr = m.transform();
            Pos at = tr.at(cell.pos());
            String id = cell.block();
            Kind kind = switch (id) {
                case Blueprint.RESERVED -> Kind.RESERVE;
                case Blueprint.AIR -> Kind.CLEAR;
                default -> "rsl:temporary".equals(cell.owner()) ? Kind.TEMP : Kind.BLOCK;
            };
            var properties = cell.material() ? profile.transform(id, cell.state(), tr::vector) : Map.<String,String>of();
            int count = id.equals("minecraft:water") || id.equals("minecraft:lava") ? 1 :
                    cell.material() ? profile.placementCount(id, properties) : 0;
            String item = count == 0 ? null : switch (id) {
                case "minecraft:water","minecraft:lava" -> id+"_bucket";
                default -> profile.itemForBlock(id).orElse(null);
            };
            Pos support = cell.material() ? profile.supportOffset(id, properties).map(at::add).orElse(null) : null;
            Pos partner = cell.material() ? profile.partnerOffset(id, properties).map(at::add).orElse(null) : null;
            var entry = new Step(0, kind, cell.part(), m.dimension(), at, id, properties, item, count,
                    support, partner, cell.owner(), Json.obj("local", cell.pos(), "source", cell.origin()));
            if (id.equals("minecraft:piston") || id.equals("minecraft:sticky_piston"))
                entry.data.add("travel",Json.GSON.toJsonTree(at.add(Pos.dir(properties.get("facing")))));
            if (occupied.putIfAbsent(entry.location(), entry) != null)
                throw new IllegalArgumentException("Overlapping placements " + entry.location());
            steps.add(entry);
            if (entry.hazardous()) warnings.add("Rehearsal required at " + entry.location() + " " + id);
            if (count > 0 && item == null) warnings.add("No placement item for " + entry.location() + " " + id);
            if (kind == Kind.TEMP) steps.add(new Step(0, Kind.REMOVE_TEMP, cell.part(), m.dimension(), at,
                    Blueprint.AIR, Map.of(), null, 0, null, null, cell.owner(), entry.data().deepCopy()));
        }
        for (var data : bp.blockEntities()) {
            String part = data.get("part").getAsString();
            Mount m = mounts.get(part);
            Pos p = m.transform().at(Json.GSON.fromJson(data.get("pos"), Pos.class));
            var step = occupied.get(m.dimension() + "@" + p.key());
            if (step == null || !step.physical()) throw new IllegalArgumentException("Missing host for block entity " + p);
            step.data().add("blockEntity", SpatialRules.transformBlockEntity(data,m.transform()));
            Set<Integer> slots = new HashSet<>();
            for (var row : array(data, "inventory")) {
                var slot = row.getAsJsonObject();
                int i = slot.get("slot").getAsInt();
                if (!slots.add(i)) throw new IllegalArgumentException("Duplicate slot " + p + "[" + i + "]");
                String item = slot.get("id").getAsString();
                int count = slot.get("count").getAsInt();
                SpatialRules.validateInventory(profile,item,count,
                        slot.has("components") ? slot.getAsJsonObject("components") : new JsonObject());
                steps.add(new Step(0, Kind.SLOT, part, m.dimension(), p, step.block(), Map.of(), item,
                        count, null, null, step.owner(), slot.deepCopy()));
            }
        }
        for (var entity : bp.entities()) {
            String part = entity.get("part").getAsString();
            Mount m = mounts.get(part);
            JsonObject p = entity.getAsJsonObject("pos");
            var point = m.transform().point(p.get("x").getAsDouble(), p.get("y").getAsDouble(), p.get("z").getAsDouble());
            var local = entity.deepCopy();
            if (!local.has("nbt")) local.add("nbt",new JsonObject());
            var data = SpatialRules.transformEntity(local,m.transform());
            data.add("local",p.deepCopy());
            data.add("world", Json.GSON.toJsonTree(point));
            String id = entity.get("id").getAsString();
            String item = profile.items().contains(id) ? id : null;
            steps.add(new Step(0, Kind.ENTITY, part, m.dimension(), dev.rsl.space.Region.floor(point[0],point[1],point[2]),
                    id, Map.of(), item, 1, null, null, id, data));
        }
        steps.sort(Comparator.comparingInt(Step::phase).thenComparing(Step::pos));
        var sorted = new ArrayList<Step>();
        var done = new HashSet<String>();
        while (!steps.isEmpty()) {
            int start = sorted.size();
            var earliest=steps.getFirst();
            for (var it = steps.iterator(); it.hasNext();) {
                Step s = it.next();
                boolean deferred=earliest!=s;
                if (s.partner != null) {
                    Step mate = occupied.get(s.dimension + "@" + s.partner.key());
                    if (mate == null || !s.block.equals(mate.block) || !s.pos.equals(mate.partner))
                        throw new IllegalArgumentException("Unpaired " + s.block + " at " + s.location());
                    if (s.cost == 0 && !done.contains(mate.location())) continue;
                }
                if (s.support != null) {
                    var base = occupied.get(s.dimension + "@" + s.support.key());
                    if (base != null && !base.physical()) throw new IllegalArgumentException("Blocked support " + base.location());
                    if (base != null && !done.contains(base.location())) continue;
                }
                if (s.kind == Kind.SLOT && !done.contains(s.location())) continue;
                if (s.physical()) done.add(s.location());
                sorted.add(s.numbered(sorted.size() + 1));
                it.remove();
                // Start at the earliest phase again when a deferred support becomes available.
                if (s.physical() && deferred) break;
                if (!deferred && !steps.isEmpty()) earliest=steps.getFirst();
            }
            if (start == sorted.size()) throw new IllegalArgumentException("Cyclic installation "+steps.stream()
                    .map(s->s.location()+" <- "+(s.support!=null?s.support:s.partner)).toList());
        }
        var numbered=new HashMap<String,Step>();
        for (Step s:sorted) if (s.physical()) numbered.put(s.location(),s);
        for (Step s:sorted) {
            var dependencies=new LinkedHashSet<Integer>();
            if (s.support!=null) {
                var base=numbered.get(s.dimension+"@"+s.support.key());
                if (base!=null) dependencies.add(base.index);
            }
            if (s.kind==Kind.SLOT || s.kind==Kind.REMOVE_TEMP) dependencies.add(numbered.get(s.location()).index);
            if (s.partner!=null) {
                var other=numbered.get(s.dimension+"@"+s.partner.key());
                s.data.addProperty("group",s.cost==0?other.index:s.index);
                if (s.cost==0) dependencies.add(other.index);
            }
            if (!dependencies.isEmpty()) s.data.add("dependsOn",Json.GSON.toJsonTree(dependencies));
        }
        return new BuildPlan(bp.candidateId(), bp.designId(), profile.id(), bp.profileId(), Map.copyOf(mounts),
                List.copyOf(sorted), List.copyOf(warnings));
    }

    private static JsonArray array(JsonObject object, String key) {
        return object.has(key) ? object.getAsJsonArray(key) : new JsonArray();
    }
}
