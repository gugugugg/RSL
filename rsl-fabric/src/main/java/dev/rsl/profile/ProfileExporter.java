package dev.rsl.profile;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.rsl.profile.TargetProfile.BlockInfo;
import dev.rsl.profile.TargetProfile.DimensionInfo;
import dev.rsl.profile.TargetProfile.ItemInfo;
import dev.rsl.profile.TargetProfile.Rule;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/** Snapshot the effective server registries, including datapack tags and bound item components. */
public final class ProfileExporter {
    private ProfileExporter() {}

    // These native classes inherit BlockBehaviour.canSurvive and have no attachment or gravity rule.
    // Match exact classes so an unreviewed subclass cannot inherit a static support guarantee.
    private static final Set<Class<? extends Block>> FREESTANDING = Set.of(
            TransparentBlock.class, StainedGlassBlock.class, TintedGlassBlock.class,
            SlimeBlock.class, HoneyBlock.class, PoweredBlock.class,
            CopperBulbBlock.class, WeatheringCopperBulbBlock.class, RedstoneLampBlock.class,
            ObserverBlock.class, TargetBlock.class, DaylightDetectorBlock.class, NoteBlock.class,
            HopperBlock.class, DispenserBlock.class, DropperBlock.class, CrafterBlock.class,
            PistonBaseBlock.class);

    public static TargetProfile export(ServerLevel level, Path outputFile) throws IOException {
        return TargetProfile.write(outputFile,catalog(level));
    }

    public static TargetProfile capture(ServerLevel level) {
        return TargetProfile.capture(catalog(level));
    }

    public static Map<String,String> configuration(ServerLevel level) {
        var server = level.getServer();
        var settings = new TreeMap<String, String>();
        settings.put("difficulty", level.getDifficulty().name());
        settings.put("simulationDistance", Integer.toString(server.getPlayerList().getSimulationDistance()));
        settings.put("maxChainedNeighborUpdates", Integer.toString(server.getMaxChainedNeighborUpdates()));
        var rules = level.getGameRules();
        rules.availableRules().forEach(r -> settings.put("gamerule." + r.getIdentifier(), rules.getAsString(r)));
        FeatureFlags.REGISTRY.toNames(level.enabledFeatures()).forEach(id -> settings.put("feature." + id, "true"));
        return settings;
    }

    private static TargetProfile.Catalog catalog(ServerLevel level) {
        var server = level.getServer();
        var mods = new TreeMap<String, String>();
        FabricLoader.getInstance().getAllMods().forEach(mod -> {
            var metadata = mod.getMetadata();
            mods.put(metadata.getId(), metadata.getVersion().getFriendlyString());
        });
        var packs = List.copyOf(server.getPackRepository().getSelectedIds());
        var settings = configuration(level);
        var dimensions = new TreeMap<String, DimensionInfo>();
        for (var world : server.getAllLevels()) {
            var type = world.dimensionType();
            dimensions.put(world.dimension().identifier().toString(),
                    new DimensionInfo(type.minY(), type.height(), type.coordinateScale()));
        }
        var registries = new TreeMap<String, List<String>>();
        var tags = new TreeMap<String, Map<String, List<String>>>();
        var access = server.registryAccess();
        access.registries().forEach(entry -> collect(entry.value(), registries, tags));
        for (var registry : BuiltInRegistries.REGISTRY) {
            if (!registries.containsKey(registry.key().identifier().toString())) collect(registry, registries, tags);
        }

        var items = new TreeMap<String, ItemInfo>();
        var ops = access.createSerializationContext(JsonOps.INSTANCE);
        for (var item : BuiltInRegistries.ITEM) {
            var values = new TreeMap<String, JsonElement>();
            var unavailable = new ArrayList<String>();
            for (var component : item.components()) {
                String key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString();
                if (component.type().codec() == null) unavailable.add(key);
                // Compare against the same decimal values a file reader sees, including nested float components.
                else component.encodeValue(ops).result().ifPresentOrElse(
                        value -> values.put(key, JsonParser.parseString(value.toString())), () -> unavailable.add(key));
            }
            unavailable.sort(String::compareTo);
            var remainder = item.getCraftingRemainder();
            items.put(BuiltInRegistries.ITEM.getKey(item).toString(), new ItemInfo(item.getDefaultMaxStackSize(),
                    values, unavailable, remainder == null ? null : remainder.item().getRegisteredName(),
                    remainder == null ? 0 : remainder.count()));
        }
        var blocks = new TreeMap<String, BlockInfo>();
        var randomTicks=new ArrayList<String>();
        for (Block block : BuiltInRegistries.BLOCK) {
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            blocks.put(id, blockInfo(block, id));
            if(block.getStateDefinition().getPossibleStates().stream().anyMatch(BlockState::isRandomlyTicking))
                randomTicks.add(id);
        }
        randomTicks.sort(String::compareTo);
        var shapes=new TreeMap<String, TargetProfile.EntityShape>();
        for(var type:BuiltInRegistries.ENTITY_TYPE) {
            String id=BuiltInRegistries.ENTITY_TYPE.getKey(type).toString();
            var shape=type.getDimensions();
            if(shape.width()<=0 || shape.height()<=0)continue;
            boolean fixed=shape.fixed() || id.equals("minecraft:item") || id.startsWith("minecraft:") && id.endsWith("minecart");
            shapes.put(id,new TargetProfile.EntityShape(shape.width(),shape.height(),!fixed));
        }
        return new TargetProfile.Catalog(server.getServerVersion(),
                mods.get("fabricloader"), mods, packs, settings, blocks, items, dimensions, registries, tags,shapes,randomTicks);
    }

    private static void collect(Registry<?> registry, Map<String, List<String>> registries,
                                Map<String, Map<String, List<String>>> tags) {
        String name = registry.key().identifier().toString();
        registries.put(name, registry.keySet().stream().map(Object::toString).sorted().toList());
        var members = new TreeMap<String, List<String>>();
        registry.getTags().forEach(tag -> members.put(tag.key().location().toString(),
                tag.stream().map(Holder::getRegisteredName).sorted().toList()));
        if (!members.isEmpty()) tags.put(name, members);
    }

    private static BlockInfo blockInfo(Block block, String id) {
        var state = block.defaultBlockState();
        var defaults = new TreeMap<String, String>();
        var domains = new TreeMap<String, List<String>>();
        var properties = state.getProperties().stream().sorted(Comparator.comparing(Property::getName)).toList();
        for (var property : properties) collectProperty(property, state, defaults, domains);
        var item = block == Blocks.REDSTONE_WIRE ? Items.REDSTONE : block.asItem();
        String itemId = item == Items.AIR ? null : BuiltInRegistries.ITEM.getKey(item).toString();
        boolean vanilla = id.startsWith("minecraft:");
        var support = support(block, vanilla);
        var placement = placement(block, state);
        var rules = Map.of("state", Rule.STATIC,
                "transform", vanilla ? Rule.STATIC : Rule.UNSUPPORTED,
                "support", support.equals("unknown") ? Rule.UNSUPPORTED : support.equals("none") ? Rule.STATIC : Rule.WORLD,
                "wiring", block instanceof DiodeBlock || block == Blocks.REDSTONE_WIRE ? Rule.WORLD : Rule.UNSUPPORTED,
                "placement", itemId == null ? Rule.UNSUPPORTED : Rule.WORLD,
                "behavior", vanilla ? Rule.WORLD : Rule.UNSUPPORTED);
        return new BlockInfo(defaults, domains, itemId, state.hasBlockEntity(), rules, support, placement,
                vanilla ? transform(block, properties, s -> s.rotate(Rotation.CLOCKWISE_90)) : List.of(),
                vanilla ? transform(block, properties, s -> s.mirror(Mirror.FRONT_BACK)) : List.of());
    }

    private static String support(Block block, boolean vanilla) {
        if (block instanceof WallTorchBlock || block instanceof RedstoneWallTorchBlock) return "wall";
        if (block instanceof FaceAttachedHorizontalDirectionalBlock) return "face";
        if (block instanceof DoorBlock) return "door";
        if (block instanceof DiodeBlock || block instanceof BaseRailBlock || block instanceof BaseTorchBlock
                || block instanceof BasePressurePlateBlock || block == Blocks.REDSTONE_WIRE) return "below";
        if (block.getClass() == Block.class || block instanceof ChestBlock || block instanceof SlabBlock
                || block instanceof AirBlock) return "none";
        if (vanilla && FREESTANDING.contains(block.getClass())) return "none";
        // A fluid has no single attachment face. Its containment and flow require a live world.
        if (vanilla && block.getClass() == LiquidBlock.class) return "fluid";
        return "unknown";
    }

    private static String placement(Block block, BlockState state) {
        if (state.hasProperty(BlockStateProperties.BED_PART)) return "bed";
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) return "doubleHeight";
        if (block instanceof SlabBlock) return "slab";
        if (block instanceof SnowLayerBlock) return "layers";
        if (block instanceof CandleBlock) return "candles";
        return "single";
    }

    private static <T extends Comparable<T>> void collectProperty(Property<T> property, BlockState state,
            Map<String, String> defaults, Map<String, List<String>> domains) {
        defaults.put(property.getName(), property.getName(state.getValue(property)));
        domains.put(property.getName(), property.getPossibleValues().stream().map(property::getName).toList());
    }

    // Enumerate the game's own transforms. An empty table denotes the identity permutation.
    private static List<Integer> transform(Block block, List<Property<?>> properties, UnaryOperator<BlockState> op) {
        var states = block.getStateDefinition().getPossibleStates();
        Integer[] table = new Integer[states.size()];
        boolean changes = false;
        for (var state : states) {
            int from = index(state, properties);
            int to = index(op.apply(state), properties);
            table[from] = to;
            changes |= from != to;
        }
        return changes ? Arrays.asList(table) : List.of();
    }

    private static int index(BlockState state, List<Property<?>> properties) {
        int index = 0;
        for (var property : properties) {
            var values = property.getPossibleValues();
            index = index * values.size() + values.indexOf(state.getValue(property));
        }
        return index;
    }
}
