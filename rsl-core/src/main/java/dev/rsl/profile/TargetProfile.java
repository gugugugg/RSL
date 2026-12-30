package dev.rsl.profile;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.rsl.core.Pos;
import dev.rsl.core.Blueprint;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** The complete target catalog is usable without loading a game or loader class. */
public final class TargetProfile {
    public enum Rule { STATIC, WORLD, UNSUPPORTED }

    public record BlockInfo(Map<String, String> defaults, Map<String, List<String>> properties,
                            String item, boolean blockEntity, Map<String, Rule> rules,
                            String support, String placement, List<Integer> rotateY, List<Integer> mirrorX) {}

    public record ItemInfo(int maxStackSize, Map<String, JsonElement> components,
                           List<String> unencodedComponents, String remainder, int remainderCount) {}

    public record DimensionInfo(int minY, int height, double coordinateScale) {}

    /** Default installed size in blocks. Variable dimensions require the actual pose at installation. */
    public record EntityShape(double width,double height,boolean variable) {}

    public record Catalog(String minecraft, String loader, Map<String, String> mods, List<String> packs,
                          Map<String, String> configuration, Map<String, BlockInfo> blocks,
                          Map<String, ItemInfo> items, Map<String, DimensionInfo> dimensions,
                          Map<String, List<String>> registries, Map<String, Map<String, List<String>>> tags,
                          Map<String,EntityShape> entityShapes, List<String> randomTickBlocks) {
        public Catalog(String minecraft, String loader, Map<String,String> mods, List<String> packs,
                       Map<String,String> configuration, Map<String,BlockInfo> blocks, Map<String,ItemInfo> items,
                       Map<String,DimensionInfo> dimensions, Map<String,List<String>> registries,
                       Map<String,Map<String,List<String>>> tags) {
            this(minecraft,loader,mods,packs,configuration,blocks,items,dimensions,registries,tags,null,null);
        }
    }

    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int FORMAT = 1;
    private final String id;
    private final Catalog data;

    private TargetProfile(String id, Catalog data) {
        this.id = id;
        this.data = data;
    }

    private static JsonObject encode(Catalog catalog) {
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT);
        root.add("catalog", JSON.toJsonTree(catalog));
        root.addProperty("profileId",profileId(root));
        return root;
    }

    public static TargetProfile capture(Catalog catalog) {
        return new TargetProfile(encode(catalog).get("profileId").getAsString(),catalog);
    }

    public static TargetProfile write(Path path, Catalog catalog) throws IOException {
        JsonObject root=encode(catalog);
        Files.createDirectories(path.toAbsolutePath().getParent());
        try (var out = Files.newBufferedWriter(path)) {
            JSON.toJson(root, out);
        }
        return new TargetProfile(root.get("profileId").getAsString(), catalog);
    }

    public void write(Path path) throws IOException { write(path,data); }

    public static TargetProfile read(Path path) throws IOException {
        try (var in = Files.newBufferedReader(path)) { return parse(path,in); }
    }

    public static TargetProfile parse(Path path,java.io.Reader input) {
        JsonObject root = JsonParser.parseReader(input).getAsJsonObject();
        if (root.get("format").getAsInt() != FORMAT) throw new IllegalArgumentException("Unsupported target profile format");
        String id = root.remove("profileId").getAsString();
        if (!profileId(root).equals(id)) throw new IllegalArgumentException("Target profile ID mismatch: " + path);
        return new TargetProfile(id, JSON.fromJson(root.get("catalog"), Catalog.class));
    }

    // Registry and component maps have no meaningful iteration order. Pack priority and value indices do.
    private static String profileId(JsonObject root) {
        canonicalize(root);
        return "rsl-" + UUID.nameUUIDFromBytes(JSON.toJson(root).getBytes(StandardCharsets.UTF_8));
    }

    private static void canonicalize(JsonElement element) {
        if (element.isJsonObject()) {
            var obj = element.getAsJsonObject();
            // Profiles written by encode already have sorted keys. Check the children
            // in place and rebuild only objects whose own key order changed.
            boolean ordered = true;
            String previous = null;
            for (var entry : obj.entrySet()) {
                String key = entry.getKey();
                if (previous != null && previous.compareTo(key) > 0) ordered = false;
                previous = key;
                canonicalize(entry.getValue());
            }
            if (!ordered) {
                var sorted = new TreeMap<>(obj.asMap());
                obj.asMap().clear();
                sorted.forEach(obj::add);
            }
        } else if (element.isJsonArray()) {
            element.getAsJsonArray().forEach(TargetProfile::canonicalize);
        }
    }

    public JsonObject capabilities(Blueprint candidate) {
        var rules=new TreeMap<String,Map<String,Rule>>();
        for (var cell:candidate.cells()) if (cell.material() && data.blocks().containsKey(cell.block()))
            rules.putIfAbsent(cell.block(),data.blocks().get(cell.block()).rules());
        return JSON.toJsonTree(rules).getAsJsonObject();
    }

    Catalog catalog() { return data; }
    public JsonObject snapshot() { return encode(data); }
    /** IR embeds the catalog only. The profile ID has already been verified. */
    public JsonElement catalogSnapshot() {
        var catalog=JSON.toJsonTree(data);
        canonicalize(catalog);
        return catalog;
    }
    public String id() { return id; }
    public String minecraft() { return data.minecraft(); }
    public String loader() { return data.loader(); }
    public Map<String, String> mods() { return Map.copyOf(data.mods()); }
    public List<String> packs() { return List.copyOf(data.packs()); }
    public Map<String, String> configuration() { return Map.copyOf(data.configuration()); }
    public Set<String> blocks() { return Collections.unmodifiableSet(data.blocks().keySet()); }
    public Set<String> items() { return Collections.unmodifiableSet(data.items().keySet()); }
    public Set<String> dimensions() { return Collections.unmodifiableSet(data.dimensions().keySet()); }
    public Set<String> entities() { return Set.copyOf(registry("minecraft:entity_type")); }
    public boolean randomTickSensitive(String id) {
        return data.randomTickBlocks()!=null && data.randomTickBlocks().contains(id);
    }
    public Optional<EntityShape> entityShape(String id) {
        if(data.entityShapes()!=null)return Optional.ofNullable(data.entityShapes().get(id));
        // Format-1 archives before the native dimensions were recorded used these two rules.
        if(id.startsWith("minecraft:") && id.endsWith("minecart"))return Optional.of(new EntityShape(.98,.7,false));
        if(id.equals("minecraft:item"))return Optional.of(new EntityShape(.25,.25,false));
        return Optional.empty();
    }
    public List<String> registry(String key) { return List.copyOf(data.registries().getOrDefault(key, List.of())); }
    public List<String> tag(String registry, String tag) {
        return List.copyOf(data.tags().getOrDefault(registry, Map.of()).getOrDefault(tag, List.of()));
    }

    private static <T> T lookup(Map<String, T> entries, String key, String kind) {
        T result = entries.get(key);
        if (result == null) throw new IllegalArgumentException("Unknown " + kind + ": " + key);
        return result;
    }

    public BlockInfo blockInfo(String id) { return lookup(data.blocks(), id, "block"); }
    public ItemInfo itemInfo(String id) { return lookup(data.items(), id, "item"); }
    public DimensionInfo dimension(String id) { return lookup(data.dimensions(), id, "dimension"); }
    public int maxStackSize(String itemId) { return itemInfo(itemId).maxStackSize(); }
    public Optional<String> itemForBlock(String id) { return Optional.ofNullable(blockInfo(id).item()); }

    public Rule rule(String id, String operation) {
        return blockInfo(id).rules().getOrDefault(operation, Rule.UNSUPPORTED);
    }

    public Map<String, String> block(String id, Map<String, String> state) {
        BlockInfo info = blockInfo(id);
        var full = new LinkedHashMap<>(info.defaults());
        state.forEach((key, value) -> {
            List<String> domain = lookup(info.properties(), key, "property of " + id);
            if (!domain.contains(value)) {
                throw new IllegalArgumentException(id + "." + key + "=" + value + " expected " + domain);
            }
            full.put(key, value);
        });
        return Collections.unmodifiableMap(full);
    }

    public Map<String, String> repeater(String output, int delayRt) {
        String facing = switch (output.toLowerCase(Locale.ROOT)) {
            case "+x", "east" -> "west";
            case "-x", "west" -> "east";
            case "+z", "south" -> "north";
            case "-z", "north" -> "south";
            default -> throw new IllegalArgumentException("Repeater needs a horizontal output: " + output);
        };
        return block("minecraft:repeater", Map.of("facing", facing, "delay", Integer.toString(delayRt)));
    }

    public Map<String, String> transform(String id, Map<String, String> state,
                                         int clockwiseQuarterTurns, boolean mirrorX) {
        return BlockGeometry.horizontal(id, blockInfo(id), block(id, state), clockwiseQuarterTurns, mirrorX);
    }

    /** The direction transform is a vector mapping, e.g. transform::vector, without a translation. */
    public Map<String, String> transform(String id, Map<String, String> state, UnaryOperator<Pos> direction) {
        return BlockGeometry.transform(id, blockInfo(id), block(id, state), direction);
    }

    /** Relative position of an attachment. Check rule(id, "support") for unknown requirements. */
    public Optional<Pos> supportOffset(String id, Map<String, String> state) {
        return BlockGeometry.support(blockInfo(id), block(id, state));
    }

    /** Adjacent cell required to complete a single bed, door or double-height plant. */
    public Optional<Pos> partnerOffset(String id, Map<String, String> state) {
        var s = block(id, state);
        return switch (blockInfo(id).placement()) {
            case "doubleHeight" -> Optional.of(Pos.dir("lower".equals(s.get("half")) ? "up" : "down"));
            case "bed" -> Optional.of(Pos.dir(s.get("facing")).scale("foot".equals(s.get("part")) ? 1 : -1));
            default -> Optional.empty();
        };
    }

    /** Count placement items once at the owning cell of an already paired structure. */
    public int placementCount(String id, Map<String, String> state) {
        var s = block(id, state);
        if (id.equals("minecraft:air") || id.equals("minecraft:cave_air") || id.equals("minecraft:void_air")) return 0;
        return switch (blockInfo(id).placement()) {
            case "doubleHeight" -> "upper".equals(s.get("half")) ? 0 : 1;
            case "bed" -> "head".equals(s.get("part")) ? 0 : 1;
            case "slab" -> "double".equals(s.get("type")) ? 2 : 1;
            case "layers" -> Integer.parseInt(s.get("layers"));
            case "candles" -> Integer.parseInt(s.get("candles"));
            default -> 1;
        };
    }
}
