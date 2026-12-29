package dev.rsl.sorter;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.probe.ProbeMod;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.properties.RedstoneSide;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.engine.NativeBlocks.*;
import static dev.rsl.core.Json.obj;

/** Install the selected physical candidate, then only feed its input barrel and read the world. */
public final class SorterRun implements ProbeMod.Step {
    private static final int WINDOW = 280, WARMUP = 24;
    private static final BlockPos BASE = new BlockPos(3, 144, 3);
    private static final ChunkPos CHUNK = new ChunkPos(0,0);
    private final ServerLevel level;
    private final Blueprint bp;
    private final Path out;
    private final Map<String,BlockPos> positions = new LinkedHashMap<>();
    private final List<JsonObject> events = new ArrayList<>(), samples = new ArrayList<>();
    private final JsonObject report = new JsonObject();
    private Map<String,Map<String,Integer>> previous;
    private long zero;
    private boolean installed;

    public static ProbeMod.Step create(ServerLevel level, Path out, Path input) throws IOException {
        return new SorterRun(level, out, input);
    }

    private SorterRun(ServerLevel level, Path out, Path input) throws IOException {
        this.level = level;
        this.out = out;
        bp = BlueprintIO.read(input.resolve("candidate.rsbp"));
        var profile = TargetProfile.read(input.resolve("profile.json"));
        if (!bp.profileId().equals(profile.id()) || !profile.minecraft().equals(level.getServer().getServerVersion()))
            throw new IOException("Target mismatch");
        for (String port : List.of("feed","sorted","bypass"))
            positions.put(port, BASE.offset(blockPos(bp.port(port).pos())));
        var filter = Json.GSON.fromJson(bp.blockEntities().getFirst().get("pos"), Pos.class);
        BlockPos at = BASE.offset(blockPos(filter));
        positions.put("filter", at);
        positions.put("conveyor", at.above());
        positions.put("gate", at.below());
        positions.put("drain", at.below(2));
        level.setChunkForced(CHUNK.x(), CHUNK.z(), true);
        level.getChunk(CHUNK.x(), CHUNK.z());
    }

    private Container inventory(BlockPos p) {
        if (level.getBlockEntity(p) instanceof Container inv) return inv;
        throw new IllegalStateException("Expected a container at " + p);
    }

    private static int phase(Blueprint.Cell c) {
        return switch (c.block()) {
            case "minecraft:stone" -> 0;
            case "minecraft:redstone_wall_torch", "minecraft:comparator", "minecraft:repeater" -> 2;
            case "minecraft:redstone_wire" -> 3;
            default -> 1;
        };
    }

    private void install() throws IOException {
        var cells = bp.cells().stream().filter(Blueprint.Cell::material)
                .sorted(Comparator.comparingInt(SorterRun::phase)).toList();
        for (var c : cells) {
            var p = BASE.offset(blockPos(c.pos()));
            if (!level.getBlockState(p).isAir()) throw new IOException("Occupied " + p);
            var state = decode(c);
            if (state == Blocks.REDSTONE_WIRE.defaultBlockState()) {
                for (var side : List.of(RedstoneWireBlock.NORTH, RedstoneWireBlock.EAST,
                        RedstoneWireBlock.SOUTH, RedstoneWireBlock.WEST)) state = state.setValue(side, RedstoneSide.SIDE);
            }
            level.setBlockAndUpdate(p, state);
        }
        for (var c : cells) if (c.block().equals("minecraft:redstone_wire")) {
            var p = BASE.offset(blockPos(c.pos()));
            level.setBlockAndUpdate(p, Block.updateFromNeighbourShapes(level.getBlockState(p),level,p));
        }
        for (var data : bp.blockEntities()) {
            var p = BASE.offset(blockPos(Json.GSON.fromJson(data.get("pos"), Pos.class)));
            var inv = inventory(p);
            for (var item : data.getAsJsonArray("inventory")) {
                var stack = item.getAsJsonObject();
                var id = Identifier.parse(stack.get("id").getAsString());
                inv.setItem(stack.get("slot").getAsInt(), new ItemStack(BuiltInRegistries.ITEM.getOptional(id).orElseThrow(),
                        stack.get("count").getAsInt()));
            }
            inv.setChanged();
            level.updateNeighbourForOutputSignal(p, level.getBlockState(p).getBlock());
        }
        var world = new TreeMap<String,Pos>();
        positions.forEach((key,p) -> world.put(key,pos(p)));
        report.add("positions",Json.GSON.toJsonTree(world));
        report.add("initial",Json.GSON.toJsonTree(counts()));
        report.add("filterSlots",Json.GSON.toJsonTree(slots()));
    }

    private static String itemId(ItemStack item) { return BuiltInRegistries.ITEM.getKey(item.getItem()).toString(); }

    private List<JsonObject> slots() {
        var result = new ArrayList<JsonObject>();
        var inv = inventory(positions.get("filter"));
        for (int i=0; i<inv.getContainerSize(); i++) {
            var item = inv.getItem(i);
            result.add(obj("slot",i,"id",itemId(item),"count",item.getCount()));
        }
        return result;
    }

    private Map<String,Map<String,Integer>> counts() {
        var result = new LinkedHashMap<String,Map<String,Integer>>();
        for (var entry : positions.entrySet()) {
            var inv = inventory(entry.getValue());
            var items = new TreeMap<String,Integer>();
            for (int slot=0; slot<inv.getContainerSize(); slot++) {
                var stack = inv.getItem(slot);
                if (!stack.isEmpty()) items.merge(itemId(stack),stack.getCount(),Integer::sum);
            }
            result.put(entry.getKey(),items);
        }
        return result;
    }

    private void feed() {
        previous = counts();
        report.add("baseline",Json.GSON.toJsonTree(previous));
        var inv = inventory(positions.get("feed"));
        var stimulus = List.of(new ItemStack(Items.SLIME_BALL,8), new ItemStack(Items.DIRT,5),
                new ItemStack(Items.SLIME_BALL,5),new ItemStack(Items.COBBLESTONE,7));
        for (int i=0; i<stimulus.size(); i++) {
            ItemStack stack = stimulus.get(i);
            inv.setItem(i, stack);
            events.add(obj("seq", events.size()+1, "gt",0, "kind","feed", "container","feed",
                    "slot",i, "id",itemId(stack),"count",stack.getCount()));
        }
        inv.setChanged();
    }

    @Override public boolean advance() throws IOException {
        if (!installed) {
            if (!level.areEntitiesActuallyLoadedAndTicking(CHUNK) || !level.isPositionTickingWithEntitiesLoaded(CHUNK.pack()))
                return false;
            install();
            installed = true;
            zero = level.getGameTime() + WARMUP;
            return false;
        }
        int tick = Math.toIntExact(level.getGameTime() - zero);
        if (tick < 0) return false;
        if (tick == 0) feed();
        if (tick != samples.size()) throw new IOException("Skipped game tick " + tick);
        var current = counts();
        for (String name : positions.keySet()) {
            var before = previous.get(name);
            var after = current.get(name);
            if (!before.equals(after)) events.add(obj("seq",events.size()+1,"gt",tick,"kind","inventory",
                    "container",name,"before",before,"after",after));
        }
        var gate = level.getBlockState(positions.get("gate"));
        var power = level.getBlockState(positions.get("filter").south(2)).getValue(RedstoneWireBlock.POWER);
        samples.add(obj("gt",tick,"strength",power,"enabled",gate.getValue(HopperBlock.ENABLED),"inventory",current));
        previous = current;
        if (tick < WINDOW) return false;
        report.addProperty("runId",out.getFileName().toString());
        report.addProperty("designId",bp.designId());
        report.addProperty("candidateId",bp.candidateId());
        report.addProperty("profileId",bp.profileId());
        report.addProperty("warmupGt",WARMUP);
        report.addProperty("windowGt",WINDOW);
        report.add("events",Json.GSON.toJsonTree(events));
        report.add("samples",Json.GSON.toJsonTree(samples));
        report.add("finalFilterSlots",Json.GSON.toJsonTree(slots()));
        Files.writeString(out.resolve("sorter.json"),Json.GSON.toJson(report) + "\n");
        return true;
    }
}
