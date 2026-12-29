package dev.rsl.engine;

import com.google.gson.GsonBuilder;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.probe.ProbeMod;
import dev.rsl.profile.ProfileExporter;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RedstoneSide;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Chapter 2 control. The two servers share instrumentation, never their installation or measurements. */
public final class Calibration implements ProbeMod.Step {
    private static final int WARMUP = 12, LAST = 12;
    private static final String HEADER =
            "gt\tphase\tinA\tinB\toutA\toutB\theadA\theadB\ttailA\ttailB\tdriveA\tdriveB";
    private static Calibration active;

    private final ServerLevel level;
    private final Path out;
    private final Path baseline;
    private final TargetProfile profile;
    private final boolean reference;
    private final boolean survey;
    private final boolean probes;
    private final Pos mount;
    private final Direction forward;
    private final Set<ChunkPos> footprint = new LinkedHashSet<>();
    private final Map<BlockPos, String> lanes = new LinkedHashMap<>();
    private final Map<String, List<String>> tables = new LinkedHashMap<>();
    private final List<String> installation = table("installation.tsv", "x\ty\tz\tactualState");
    private final List<String> chunks = table("chunks.tsv", "gt\tchunkX\tchunkZ\tforced\tblockTicking\tentityTicking");
    private final List<String> setup = table("setup.tsv", HEADER);
    private final List<String> states = table("states.tsv", HEADER);
    private final List<String> events = table("events.rsev", "seq\tgt\tphase\tkind\trow\tx\ty\tz\told\tnew");
    private final Map<String, Integer> rises = new LinkedHashMap<>();
    private final Map<String, Integer> counts = new LinkedHashMap<>();
    private long origin;
    private int previous;
    private boolean started;
    private String phase = "tick";
    private String error;

    public static ProbeMod.Step create(ServerLevel level, Path out, boolean reference) throws Exception {
        return new Calibration(level, Files.createDirectories(out), reference, null, true);
    }

    static ProbeMod.Step measure(ServerLevel level, Path out, Path fixture, boolean probes) throws IOException {
        return new Calibration(level, out, true, fixture, probes);
    }

    private Calibration(ServerLevel level, Path out, boolean reference, Path fixture, boolean probes) throws IOException {
        this.level = level;
        this.out = out;
        this.reference = reference;
        this.probes = probes;
        survey = fixture != null;
        if (survey) {
            var pose = Json.read(fixture.resolve("pose.json"), CalibrationFixture.Pose.class);
            mount = pose.mount();
            forward = switch (pose.axis()) {
                case "+X" -> Direction.EAST;
                case "+Z" -> Direction.SOUTH;
                default -> throw new IOException("Unsupported reference direction " + pose.axis());
            };
        } else {
            mount = new Pos(0, 80, 0);
            forward = Direction.EAST;
        }
        baseline = reference ? null : out.resolveSibling(System.getProperty("rsl.input", "reference"));
        if (baseline != null && Files.isSameFile(out, baseline)) throw new IOException("Runner and reference share a directory");
        profile = survey ? ProfileExporter.capture(level) :
                reference ? null : TargetProfile.read(out.resolveSibling("profile").resolve("profile.json"));
        if (profile != null && !profile.minecraft().equals(level.getServer().getServerVersion())) {
            throw new IOException("Target profile is for " + profile.minecraft());
        }
        for (int z : List.of(0, 2)) for (int x = -1; x <= 3; x++) {
            var p = point(x, 1, z);
            footprint.add(ChunkPos.unpack(ChunkPos.pack(p)));
            lanes.put(p, z == 0 ? "A" : "B");
        }
        for (var c : footprint) {
            level.setChunkForced(c.x(), c.z(), true);
            level.getChunk(c.x(), c.z());
        }
    }

    private BlockPos point(int along, int height, int across) {
        return NativeBlocks.blockPos(mount).above(height).relative(forward, along)
                .relative(forward.getClockWise(), across);
    }

    private List<String> table(String file, String header) {
        var rows = new ArrayList<String>();
        rows.add(header);
        tables.put(file, rows);
        return rows;
    }

    // The control is placed directly in world coordinates, using the native facing convention.
    private void placeByHand() {
        var repeater = Blocks.REPEATER.defaultBlockState()
                .setValue(RepeaterBlock.FACING, forward.getOpposite()).setValue(RepeaterBlock.DELAY, 2);
        var dust = Blocks.REDSTONE_WIRE.defaultBlockState()
                .setValue(forward == Direction.EAST ? RedstoneWireBlock.WEST : RedstoneWireBlock.NORTH, RedstoneSide.SIDE)
                .setValue(forward == Direction.EAST ? RedstoneWireBlock.EAST : RedstoneWireBlock.SOUTH, RedstoneSide.SIDE);
        for (int z : List.of(0, 2)) {
            for (int x = 0; x < 4; x++) level.setBlockAndUpdate(point(x, 0, z), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(point(1, 1, z), repeater);
            level.setBlockAndUpdate(point(2, 1, z), z == 0 ? repeater : repeater.setValue(RepeaterBlock.DELAY, 3));
            level.setBlockAndUpdate(point(0, 1, z), dust);
            level.setBlockAndUpdate(point(3, 1, z), dust);
        }
    }

    // The isolated runner instead materializes local cells, with the output face specified by the plan.
    private void placeFromPlan() {
        BlockPos mount = new BlockPos(0, 80, 0);
        var cells = new LinkedHashMap<BlockPos, BlockState>();
        for (int lane = 0; lane < 2; lane++) {
            var bed = mount.offset(0, 0, 2 * lane);
            for (int x = 0; x < 4; x++) cells.put(bed.offset(x, 0, 0), Blocks.STONE.defaultBlockState());
        }
        for (int lane = 0; lane < 2; lane++) {
            var track = mount.offset(0, 1, 2 * lane);
            for (int stage = 0; stage < 2; stage++) {
                var properties = profile.repeater("+X", stage == 0 ? 2 : 2 + lane);
                cells.put(track.offset(1 + stage, 0, 0), Blocks.REPEATER.defaultBlockState()
                        .setValue(RepeaterBlock.FACING, Direction.byName(properties.get("facing")))
                        .setValue(RepeaterBlock.DELAY, Integer.parseInt(properties.get("delay"))));
            }
            for (int x : List.of(0, 3)) cells.put(track.offset(x, 0, 0), Blocks.REDSTONE_WIRE.defaultBlockState());
        }
        cells.forEach((p, state) -> {
            var placed = state.is(Blocks.REDSTONE_WIRE)
                    ? Block.updateFromNeighbourShapes(state, level, p) : state;
            level.setBlockAndUpdate(p, placed);
        });
    }

    private void install() throws IOException {
        for (int z : List.of(0, 2)) {
            for (int x = -1; x <= 3; x++) {
                for (int y = x == -1 ? 1 : 0; y <= 1; y++) {
                    var p = point(x, y, z);
                    if (!level.getBlockState(p).isAir()) throw new IOException("Occupied test position " + p);
                }
            }
        }
        if (reference) placeByHand();
        else placeFromPlan();
        for (int z : List.of(0, 2)) {
            for (int y = 0; y <= 1; y++) {
                for (int x = 0; x <= 3; x++) {
                    var p = point(x, y, z);
                    var b = level.getBlockState(p);
                    Block expected = y == 0 ? Blocks.STONE : x == 0 || x == 3 ? Blocks.REDSTONE_WIRE : Blocks.REPEATER;
                    if (!b.is(expected) || !b.canSurvive(level, p) || (b.is(Blocks.REPEATER)
                            && (b.getValue(RepeaterBlock.FACING) != forward.getOpposite()
                            || b.getValue(RepeaterBlock.DELAY) != (x == 2 && z == 2 ? 3 : 2)))) {
                        throw new IOException("Invalid calibration block at " + p + ": " + b);
                    }
                    installation.add(p.getX() + "\t" + p.getY() + "\t" + p.getZ() + "\t" + b);
                }
            }
        }
    }

    private boolean ready(int gt) throws IOException {
        for (var c : footprint) {
            boolean forced = level.getForceLoadedChunks().contains(c.pack());
            boolean ticking = level.isPositionTickingWithEntitiesLoaded(c.pack());
            boolean entities = level.areEntitiesActuallyLoadedAndTicking(c);
            if (!forced || !ticking || !entities) {
                if (started) throw new IOException("Chunk " + c + " stopped ticking at " + gt);
                return false;
            }
            if (started) chunks.add(gt + "\t" + c.x() + "\t" + c.z() + "\t" + forced + "\t" + ticking + "\t" + entities);
        }
        return true;
    }

    public static boolean observing() { return active != null; }

    private boolean tracks(Level world, BlockPos p) {
        return world == level && lanes.containsKey(p);
    }

    public static void dispatched(ServerLevel world, BlockPos p, Block block) {
        NativeRun.dispatched(world, p, block);
        if (active != null && active.tracks(world, p)) {
            active.record("dispatch", p, block == Blocks.REPEATER ? "repeater" : block.toString(), "-");
        }
    }

    public static void written(Level world, BlockPos p, BlockState before, BlockState after) {
        NativeRun.written(world, p, before, after);
        if (active == null || !active.tracks(world, p)) return;
        if (before.is(Blocks.REDSTONE_WIRE) && after.is(Blocks.REDSTONE_WIRE)) {
            int a = before.getValue(RedstoneWireBlock.POWER), b = after.getValue(RedstoneWireBlock.POWER);
            if (a != b) active.record("power", p, a, b);
        } else if (before.is(Blocks.REPEATER) && after.is(Blocks.REPEATER)) {
            boolean a = before.getValue(RepeaterBlock.POWERED), b = after.getValue(RepeaterBlock.POWERED);
            if (a != b) active.record("repeater", p, a, b);
        }
    }

    private void record(String kind, BlockPos p, Object old, Object value) {
        long gt = level.getGameTime() - origin;
        String lane = lanes.get(p);
        counts.merge(kind + lane, 1, Integer::sum);
        events.add(events.size() + "\t" + gt + "\t" + phase + "\t" + kind + "\t" + lane
                + "\t" + p.getX() + "\t" + p.getY() + "\t" + p.getZ() + "\t" + old + "\t" + value);
    }

    private void drive(boolean high) {
        phase = "action";
        for (int z : List.of(0, 2)) {
            var p = point(-1, 1, z);
            record("drive", p, level.getBlockState(p).is(Blocks.REDSTONE_BLOCK), high);
            level.setBlockAndUpdate(p, (high ? Blocks.REDSTONE_BLOCK : Blocks.AIR).defaultBlockState());
        }
        phase = "tick";
    }

    private void check(boolean ok, String message) {
        if (!ok && error == null) error = message;
    }

    private void sample(List<String> rows, int gt, String boundary) {
        var row = new StringBuilder().append(gt).append('\t').append(boundary);
        boolean driven = gt > 0 || gt == 0 && boundary.equals("post");
        for (int x : List.of(0, 3, 1, 2, -1)) {
            for (int z : List.of(0, 2)) {
                var p = point(x, 1, z);
                var b = level.getBlockState(p);
                int value = switch (x) {
                    case -1 -> b.is(Blocks.REDSTONE_BLOCK) ? 1 : 0;
                    case 0, 3 -> b.getValue(RedstoneWireBlock.POWER);
                    default -> b.getValue(RepeaterBlock.POWERED) ? 1 : 0;
                };
                row.append('\t').append(value);
                boolean high = switch (x) {
                    case -1, 0 -> driven;
                    case 1 -> gt >= 4;
                    default -> gt >= (z == 0 ? 8 : 10);
                };
                int expected = high ? (x == 0 || x == 3 ? 15 : 1) : 0;
                if (x == 3 && value > 0) rises.putIfAbsent(z == 0 ? "A" : "B", gt);
                check(value == expected, boundary + "(" + gt + ") " + p + " expected " + expected + " observed " + value);
            }
        }
        rows.add(row.toString());
    }

    @Override
    public boolean advance() throws Exception {
        try {
            long now = level.getGameTime();
            if (!started) {
                if (!ready(-WARMUP)) return false;
                install();
                origin = now + WARMUP;
                previous = -WARMUP - 1;
                started = true;
                active = this;
            }
            int gt = Math.toIntExact(now - origin);
            if (gt != previous + 1) throw new IOException("Non-consecutive calibration tick " + gt);
            previous = gt;
            ready(gt);
            if (survey && gt < 0) sample(setup, gt, "pre");
            if (gt == -WARMUP) drive(false);
            if (gt <= 0) sample(setup, gt, gt == 0 ? "pre" : "post");
            if (gt < 0) return false;
            sample(states, gt, "pre");
            if (gt == 0) drive(true);
            sample(states, gt, "post");
            if (gt < LAST) return false;
            active = null;
            finish();
            return true;
        } catch (Exception failure) {
            active = null;
            throw failure;
        }
    }

    private void finish() throws IOException {
        for (var entry : tables.entrySet()) Files.write(out.resolve(entry.getKey()), entry.getValue());
        for (String lane : List.of("A", "B")) {
            for (String kind : List.of("drive", "dispatch", "power", "repeater")) {
                int expected = probes || kind.equals("drive") ? 2 : 0;
                check(counts.getOrDefault(kind + lane, 0) == expected, "Unexpected " + kind + " count on " + lane);
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("runId", System.getProperty("rsl.runId", out.getFileName().toString()));
        result.put("role", reference ? "reference" : "runner");
        result.put("minecraft", level.getServer().getServerVersion());
        result.put("dimension", level.dimension().toString());
        result.put("seed", level.getSeed());
        result.put("nativeT0", origin);
        result.put("warmupGt", WARMUP);
        result.put("endGt", LAST);
        result.put("riseGt", rises);
        result.put("events", events.size() - 1);
        result.put("samples", states.size() - 1);
        result.put("chunkSamples", chunks.size() - 1);
        if (survey) {
            result.put("dimension", level.dimension().identifier().toString());
            result.put("profileId", profile.id());
            result.put("probes", probes);
            result.put("mount", mount);
            result.put("direction", forward.getSerializedName());
        }
        if (!reference) {
            result.put("reference", baseline.getFileName().toString());
            result.put("profileId", profile.id());
            var difference = firstDifference(baseline);
            result.put("matched", difference.isEmpty());
            if (!difference.isEmpty()) {
                result.put("firstDifference", difference);
                check(false, "Calibration differs: " + difference);
            }
        }
        if (error != null) result.put("error", error);
        result.put("status", error == null ? "PASS" : "FAIL");
        Files.writeString(out.resolve("summary.json"), new GsonBuilder().setPrettyPrinting().create().toJson(result) + "\n");
        // A survey keeps both sides even when timing diverges. The offline comparison reports the first divergence.
        if (error != null && !survey) throw new IOException(error);
    }

    private Map<String, Object> firstDifference(Path baseline) throws IOException {
        for (var file : List.of("installation.tsv", "events.rsev", "setup.tsv", "states.tsv", "chunks.tsv")) {
            var expected = Files.readAllLines(baseline.resolve(file));
            var actual = tables.get(file);
            for (int i = 0; i < Math.max(expected.size(), actual.size()); i++) {
                String a = i < expected.size() ? expected.get(i) : "<missing>";
                String b = i < actual.size() ? actual.get(i) : "<missing>";
                if (!a.equals(b)) return Map.of("file", file, "line", i + 1, "reference", a, "actual", b);
            }
        }
        return Map.of();
    }
}
