package dev.rsl.probe;

import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.rsl.probe.ProbeMod.*;

/** A fixed, single-chunk experiment. All injections happen between complete server ticks. */
public final class TimingProbe implements ProbeMod.Step {
    static final int SAVE_AT = 2;
    private static final int LAST = 40;
    static final BoundingBox BOX = new BoundingBox(0, 127, 0, 15, 133, 15);
    static final BlockPos HOPPER = new BlockPos(11, 130, 11);
    static final BlockPos CHEST = HOPPER.below();
    static final UUID ITEM_ID = UUID.fromString("07c13bf4-bf54-4e8c-94de-bf2316af9f22");
    private static final List<Integer> ROWS = List.of(3, 7);
    private static TimingProbe observer;
    private final ServerLevel level;
    private final String profileId;
    private final StringBuilder events = new StringBuilder("seq\tgt\tphase\tkind\trow\tx\told\tnew\n");
    private final StringBuilder states = new StringBuilder("gt\tphase\tinA\tinB\toutA\toutB\theadA\theadB\ttailA\ttailB"
            + "\titemUuid\titemAge\titemCount\tx\ty\tz\tdx\tdy\tdz\thopper\tchest\tcooldown\n");
    private final boolean enabled = !MODE.equals("probe-off");
    private boolean installed, started;
    private long at, origin;
    private int seq;
    private int cursor;
    private int previous = -1;
    private ItemEntity item;
    private String phase = "tick";
    private String source = "initial";
    private String gap;
    private final LinkedHashMap<String, Object> report = new LinkedHashMap<>();

    TimingProbe(ServerLevel level) throws IOException {
        this.level = level;
        var path = ROOT.resolve("profile/profile.json");
        profileId = Files.exists(path) ? TargetProfile.read(path).id() : null;
        report.put("runId", ID);
        report.put("processId", ProcessHandle.current().pid());
        report.put("mode", MODE);
        report.put("subscribed", enabled);
        report.put("profileId", profileId);
        report.put("conditions", Map.of("seed", level.getSeed(), "minecraft", level.getServer().getServerVersion(),
                "dimension", level.dimension().identifier().toString(), "randomTickSpeed",
                level.getGameRules().get(GameRules.RANDOM_TICK_SPEED), "spawnMobs", level.getGameRules().get(GameRules.SPAWN_MOBS)));
        report.put("fixture", "rsl.twin-delay.item-hopper/1");
        report.put("script", List.of("0:hopper=8 iron;A=15;B=15",
                MODE.equals("branch") || MODE.equals("branch-origin") ? "2:B=0" : "2:hold", "20:A=0;B=0"));
    }

    public static boolean observing() { return observer != null; }

    public static void dispatched(ServerLevel world, BlockPos pos, Block block) {
        if (observer != null && world == observer.level && BOX.isInside(pos)) {
            observer.record("dispatch", pos, block == Blocks.REPEATER ? "repeater" : block.toString(), "-");
        }
    }

    public static void written(Level world, BlockPos pos, BlockState before, BlockState after) {
        if (observer == null || observer.level != world || !BOX.isInside(pos)) return;
        if (before.is(Blocks.REDSTONE_WIRE) && after.is(Blocks.REDSTONE_WIRE)) {
            int old = before.getValue(RedstoneWireBlock.POWER);
            int value = after.getValue(RedstoneWireBlock.POWER);
            if (old != value) observer.record("power", pos, old, value);
        } else if (before.is(Blocks.REPEATER) && after.is(Blocks.REPEATER)) {
            boolean old = before.getValue(RepeaterBlock.POWERED);
            boolean value = after.getValue(RepeaterBlock.POWERED);
            if (old != value) observer.record("repeater", pos, old, value);
        }
    }

    private void record(String kind, BlockPos p, Object before, Object after) {
        events.append(++seq).append('\t').append(level.getGameTime() - origin).append('\t').append(phase)
                .append('\t').append(kind).append('\t').append(p.getZ() == 3 ? "A" : "B")
                .append('\t').append(p.getX()).append('\t').append(before).append('\t').append(after).append('\n');
    }

    private static BlockPos point(int x, int row) { return new BlockPos(x, 129, row); }

    private void install() {
        var wire = Blocks.REDSTONE_WIRE.defaultBlockState()
                .setValue(RedstoneWireBlock.WEST, RedstoneSide.SIDE)
                .setValue(RedstoneWireBlock.EAST, RedstoneSide.SIDE);
        var repeater = Blocks.REPEATER.defaultBlockState()
                .setValue(RepeaterBlock.FACING, net.minecraft.core.Direction.WEST)
                .setValue(RepeaterBlock.DELAY, 2);
        for (int z : ROWS) {
            for (int x = 2; x <= 5; x++) level.setBlockAndUpdate(point(x, z).below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(point(3, z), repeater);
            level.setBlockAndUpdate(point(4, z), repeater.setValue(RepeaterBlock.DELAY, z == 3 ? 2 : 3));
            level.setBlockAndUpdate(point(2, z), wire);
            level.setBlockAndUpdate(point(5, z), wire);
        }
        level.setBlockAndUpdate(CHEST, Blocks.CHEST.defaultBlockState());
        level.setBlockAndUpdate(HOPPER, Blocks.HOPPER.defaultBlockState());
    }

    private void addItem() {
        item = new ItemEntity(level, 3.5, 132, 12.5, new ItemStack(Items.DIAMOND, 3), 0.1875, 0, -0.03125);
        item.setNoGravity(true);
        item.setUUID(ITEM_ID);
        if (!level.addFreshEntity(item)) throw new IllegalStateException("Item failed to load");
    }

    private void drive(int row, boolean high) {
        var pos = point(1, row);
        if (enabled) record("drive", pos, level.getBlockState(pos).is(Blocks.REDSTONE_BLOCK), high);
        level.setBlockAndUpdate(pos, (high ? Blocks.REDSTONE_BLOCK : Blocks.AIR).defaultBlockState());
    }

    private void actions(int gt) {
        phase = "action";
        if (gt == 0 && cursor == 0) {
            ((Container) level.getBlockEntity(HOPPER)).setItem(0, new ItemStack(Items.IRON_INGOT, 8));
            drive(3, true);
            drive(7, true);
            cursor++;
        }
        if (gt == SAVE_AT && cursor == 1) {
            if (MODE.equals("branch") || MODE.equals("branch-origin")) drive(7, false);
            cursor++;
        }
        if (gt == 20 && cursor == 2) {
            drive(3, false);
            drive(7, false);
            cursor++;
        }
        phase = "tick";
    }

    private void sample(int gt, String boundary) {
        states.append(gt).append('\t').append(boundary);
        for (int x : List.of(2, 5, 3, 4)) {
            for (int z : ROWS) {
                var b = level.getBlockState(point(x, z));
                int value = x == 2 || x == 5 ? b.getValue(RedstoneWireBlock.POWER)
                        : b.getValue(RepeaterBlock.POWERED) ? 1 : 0;
                states.append('\t').append(value);
            }
        }
        if (item.isRemoved() || !item.getItem().is(Items.DIAMOND)) throw new IllegalStateException("Item lost");
        states.append('\t').append(item.getUUID()).append('\t').append(item.getAge())
                .append('\t').append(item.getItem().getCount());
        for (var v : List.of(item.position(), item.getDeltaMovement())) {
            states.append('\t').append(v.x).append('\t').append(v.y).append('\t').append(v.z);
        }
        for (var pos : List.of(HOPPER, CHEST)) {
            var c = (Container) level.getBlockEntity(pos);
            int count = c.countItem(Items.IRON_INGOT);
            if (c.getItem(0).getCount() != count) throw new IllegalStateException("Unexpected slot");
            states.append('\t').append(count);
        }
        int cooldown = level.getBlockEntity(HOPPER).saveCustomOnly(level.registryAccess()).getInt("TransferCooldown").orElseThrow();
        states.append('\t').append(cooldown).append('\n');
    }

    private boolean fromImage() {
        return switch (MODE) {
            case "resume", "branch", "missing", "swap", "profile-mismatch" -> true;
            default -> false;
        };
    }

    @Override
    public boolean advance() throws Exception {
        long now = level.getGameTime();
        if (!level.areEntitiesActuallyLoadedAndTicking(ChunkPos.ZERO)
                || !level.isPositionTickingWithEntitiesLoaded(ChunkPos.ZERO.pack())) {
            if (installed || started) throw new IOException("Fixture stopped ticking");
            return false;
        }
        if (!started) {
            if (!installed && fromImage()) {
                var file = ROOT.resolve(INPUT).resolve(switch (MODE) {
                    case "missing" -> "missing.rssp";
                    case "swap" -> "swapped.rssp";
                    case "profile-mismatch" -> "incompatible.rssp";
                    default -> "boundary.rssp";
                });
                report.put("parentRunId", INPUT);
                report.put("image", file.getFileName().toString());
                var image = Files.exists(file) ? SnapshotIO.read(file) : null;
                gap = image == null ? "snapshot" : SnapshotIO.missing(level, image, profileId);
                if (image != null) report.put("imageProfileId", image.getString("profileId").orElse(null));
                if (gap == null) {
                    item = SnapshotIO.restore(level, image);
                    seq = image.getInt("seq").orElseThrow();
                    cursor = image.getInt("cursor").orElseThrow();
                    origin = now - image.getInt("gt").orElseThrow();
                    if (MODE.equals("branch")) report.put("forkAt", "pre(" + (now - origin) + ")");
                    source = "snapshot";
                    started = true;
                } else {
                    source = "L2-restart";
                    report.put("missing", gap);
                }
            }
            if (!started && !installed) {
                install();
                installed = true;
                at = now;
                return false;
            }
            if (!started) {
                if (now - at < 10) return false;
                addItem();
                origin = now;
                started = true;
            }
            if (enabled) observer = this;
            var blocks = new ArrayList<Map<String, Object>>();
            for (var p : BlockPos.betweenClosed(BOX.minX(), BOX.minY(), BOX.minZ(), BOX.maxX(), BOX.maxY(), BOX.maxZ())) {
                var state = level.getBlockState(p);
                if (!state.isAir()) blocks.add(Map.of("x", p.getX(), "y", p.getY(), "z", p.getZ(), "state", state.toString()));
            }
            report.put("initialBlocks", blocks);
            report.put("source", source);
            report.put("startedAt", now - origin);
            report.put("nativeStartTime", now);
            report.put("initialEventCursor", seq);
            report.put("initialScriptCursor", cursor);
        }
        int gt = Math.toIntExact(now - origin);
        if (previous != -1 && gt != previous + 1) throw new IOException("Non-consecutive boundary " + gt);
        previous = gt;
        if (gt == SAVE_AT && MODE.equals("baseline")) {
            SnapshotIO.save(level, item, gt, cursor, seq, profileId);
        }
        sample(gt, "pre");
        actions(gt);
        sample(gt, "post");
        if (gt < LAST) return false;
        observer = null;
        report.put("endAt", gt);
        report.put("lastEvent", seq);
        report.put("finalScriptCursor", cursor);
        Files.writeString(OUT.resolve("states.tsv"), states);
        Files.writeString(OUT.resolve("events.rsev"), events);
        write(OUT.resolve("measurement.json"), report);
        return true;
    }
}
