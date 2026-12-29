package dev.rsl.probe;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static dev.rsl.probe.ProbeMod.*;
import static dev.rsl.probe.TimingProbe.*;

/** The serialized scope is exactly the isolated apparatus, never an arbitrary world. */
final class SnapshotIO {
    private static final String FORMAT = "rsl.twin-delay.item-hopper/1";

    private static CompoundTag position(BlockPos p) {
        var tag = new CompoundTag();
        tag.putInt("x", p.getX());
        tag.putInt("y", p.getY());
        tag.putInt("z", p.getZ());
        return tag;
    }

    private static BlockPos position(CompoundTag t) {
        return new BlockPos(t.getInt("x").orElseThrow(), t.getInt("y").orElseThrow(), t.getInt("z").orElseThrow());
    }

    private static Iterable<BlockPos> volume() {
        return BlockPos.betweenClosed(BOX.minX(), BOX.minY(), BOX.minZ(), BOX.maxX(), BOX.maxY(), BOX.maxZ());
    }

    static void save(ServerLevel level, ItemEntity item, int gt, int cursor, int seq, String profileId) throws IOException {
        var image = new CompoundTag();
        image.putString("format", FORMAT);
        image.putString("game", level.getServer().getServerVersion());
        image.putString("parent", ID);
        if (profileId != null) image.putString("profileId", profileId);
        image.putLong("seed", level.getSeed());
        image.putString("dimension", level.dimension().toString());
        image.putLong("gameTime", level.getGameTime());
        image.putInt("gt", gt);
        image.putInt("cursor", cursor);
        image.putInt("seq", seq);
        image.putBoolean("forced", level.getForceLoadedChunks().contains(ChunkPos.ZERO.pack()));
        image.putBoolean("ticking", level.areEntitiesActuallyLoadedAndTicking(ChunkPos.ZERO));
        var blocks = new ListTag();
        for (BlockPos p : volume()) {
            var state = level.getBlockState(p);
            if (state.isAir()) continue;
            var t = position(p);
            t.put("state", NbtUtils.writeBlockState(state));
            var be = level.getBlockEntity(p);
            if (be != null) t.put("be", be.saveWithFullMetadata(level.registryAccess()));
            blocks.add(t);
        }
        image.put("blocks", blocks);
        var collector = new ProblemReporter.Collector();
        var out = TagValueOutput.createWithContext(collector, level.registryAccess());
        if (!item.save(out) || collector.hasAnyProblems()) throw new IOException("Entity save " + collector.getReport());
        image.put("movingItem", out.buildResult());
        var chunk = level.getChunk(0, 0);
        var ticks = ((LevelChunkTicks<Block>) chunk.getBlockTicks()).getAll()
                .filter(t -> BOX.isInside(t.pos())).sorted(ScheduledTick.DRAIN_ORDER).toList();
        if (ticks.size() != 2 || ticks.getFirst().triggerTick() != ticks.getLast().triggerTick()
                || ticks.getFirst().priority() != ticks.getLast().priority()) {
            throw new IOException("Missing simultaneous pending actions " + ticks);
        }
        var schedule = new ListTag();
        for (var tick : ticks) {
            if (tick.type() != Blocks.REPEATER) throw new IOException("Unexpected scheduled block");
            var t = position(tick.pos());
            t.putString("block", "minecraft:repeater");
            t.putLong("remaining", tick.triggerTick() - level.getGameTime());
            t.putInt("priority", tick.priority().getValue());
            t.putLong("order", tick.subTickOrder());
            schedule.add(t);
        }
        image.put("blockTicks", schedule);
        if (((LevelChunkTicks<?>) chunk.getFluidTicks()).getAll().anyMatch(t -> BOX.isInside(t.pos()))) {
            throw new IOException("Unexpected fluid tick");
        }
        image.put("fluidTicks", new ListTag());
        NbtIo.writeCompressed(image, OUT.resolve("boundary.rssp"));

        // Negative controls are created from the real serialized boundary.
        var incomplete = image.copy();
        incomplete.remove("blockTicks");
        NbtIo.writeCompressed(incomplete, OUT.resolve("missing.rssp"));
        if (profileId != null) {
            var incompatible = image.copy();
            incompatible.putString("profileId", "mismatch-" + profileId);
            NbtIo.writeCompressed(incompatible, OUT.resolve("incompatible.rssp"));
        }
        var reversed = image.copy();
        var swapped = reversed.getList("blockTicks").orElseThrow();
        var first = swapped.getCompound(0).orElseThrow();
        var second = swapped.getCompound(1).orElseThrow();
        long prev = first.getLong("order").orElseThrow();
        first.putLong("order", second.getLong("order").orElseThrow());
        second.putLong("order", prev);
        NbtIo.writeCompressed(reversed, OUT.resolve("swapped.rssp"));
        write(OUT.resolve("coverage.json"), Map.ofEntries(
                Map.entry("format", FORMAT), Map.entry("parent", ID), Map.entry("boundary", "pre(" + gt + ")"),
                Map.entry("scriptCursor", cursor), Map.entry("probeCursor", seq), Map.entry("nonAirBlocks", blocks.size()),
                Map.entry("chunk", "0,0 forced and entity ticking"), Map.entry("volume", "0..15,127..133,0..15"),
                Map.entry("dimension", level.dimension().toString()), Map.entry("seed", level.getSeed()),
                Map.entry("nativeGameTime", level.getGameTime()), Map.entry("time", "relative remaining delay; original order per priority"),
                Map.entry("pending", ticks.stream().map(t -> Map.of("pos", t.pos().toShortString(),
                        "remaining", t.triggerTick() - level.getGameTime(), "priority", t.priority().name(), "order", t.subTickOrder())).toList()),
                Map.entry("movingItem", out.buildResult().toString()), Map.entry("players", level.players().size()),
                Map.entry("inventories", List.of("chest", "hopper including TransferCooldown")),
                Map.entry("notCaptured", List.of("global RNG", "unrelated chunks", "absolute world clock restoration",
                        "transient render state", "unrelated entities", "non-fixture block events"))));
    }

    static CompoundTag read(Path file) throws IOException {
        return NbtIo.readCompressed(file, NbtAccounter.defaultQuota());
    }

    static String missing(ServerLevel level, CompoundTag image, String profileId) {
        for (String key : List.of("format", "game", "seed", "dimension", "forced", "ticking", "gt", "cursor",
                "seq", "blocks", "movingItem", "blockTicks", "fluidTicks")) {
            if (!image.contains(key)) return key;
        }
        if (!image.getString("format").orElseThrow().equals(FORMAT)) return "format";
        if (!java.util.Objects.equals(profileId, image.getString("profileId").orElse(null))) return "profileId";
        if (!image.getString("game").orElseThrow().equals(level.getServer().getServerVersion())) return "game";
        if (!image.getString("parent").orElse("").equals(INPUT)) return "parent";
        if (!image.getString("dimension").orElseThrow().equals(level.dimension().toString())
                || image.getLong("seed").orElseThrow() != level.getSeed()) return "world";
        if (!image.getBoolean("forced").orElseThrow() || !image.getBoolean("ticking").orElseThrow()) return "chunk";
        if (image.getInt("gt").orElseThrow() != SAVE_AT || image.getInt("cursor").orElseThrow() != 1) return "boundary";
        if (image.getList("blockTicks").orElseThrow().size() != 2
                || !image.getList("fluidTicks").orElseThrow().isEmpty()) return "pending ticks";
        return null;
    }

    static ItemEntity restore(ServerLevel level, CompoundTag image) throws IOException {
        for (BlockPos p : volume()) {
            if (!level.getBlockState(p).isAir()) throw new IOException("Restore requires an empty apparatus region");
        }
        var collector = new ProblemReporter.Collector();
        var registry = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        int flags = Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ON_PLACE | Block.UPDATE_SUPPRESS_DROPS
                | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS | Block.UPDATE_SKIP_SHAPE_UPDATE_ON_WIRE;
        for (var t : image.getList("blocks").orElseThrow().compoundStream().toList()) {
            var p = position(t);
            var state = NbtUtils.readBlockState(registry, t.getCompound("state").orElseThrow());
            if (!BOX.isInside(p) || !level.setBlock(p, state, flags) || level.getBlockState(p) != state) {
                throw new IOException("Block restore mismatch at " + p);
            }
            if (t.contains("be")) {
                var be = level.getBlockEntity(p);
                be.loadWithComponents(TagValueInput.create(collector, level.registryAccess(), t.getCompound("be").orElseThrow()));
                be.setChanged();
            }
        }
        level.getBlockTicks().clearArea(BOX);
        level.getFluidTicks().clearArea(BOX);
        var ordered = image.getList("blockTicks").orElseThrow().compoundStream()
                .sorted(Comparator.comparingLong(t -> t.getLong("order").orElseThrow())).toList();
        for (var t : ordered) {
            var p = position(t);
            if (!t.getString("block").orElseThrow().equals("minecraft:repeater") || !level.getBlockState(p).is(Blocks.REPEATER)) {
                throw new IOException("Scheduled target mismatch at " + p);
            }
            // Reserve fresh sub-tick IDs while preserving the order of the saved queue.
            level.getBlockTicks().schedule(new ScheduledTick<>(Blocks.REPEATER, p,
                    level.getGameTime() + t.getLong("remaining").orElseThrow(),
                    TickPriority.byValue(t.getInt("priority").orElseThrow()), level.nextSubTickCount()));
        }
        var in = TagValueInput.create(collector, level.registryAccess(), image.getCompound("movingItem").orElseThrow());
        var entity = EntityType.loadEntityRecursive(in, level, EntitySpawnReason.LOAD, e -> e);
        if (collector.hasAnyProblems()) throw new IOException("Restore " + collector.getReport());
        if (!(entity instanceof ItemEntity item) || !item.getUUID().equals(ITEM_ID) || !level.addFreshEntity(item)) {
            throw new IOException("Entity restore failed");
        }
        return item;
    }
}
