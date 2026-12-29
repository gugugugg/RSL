package dev.rsl.probe;

import com.google.gson.GsonBuilder;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Runs the routed fixture on a fresh server level, one callback per completed game tick. */
public final class RouteProbe {
    private static final int BASE_Y = 128;
    private static final int HOLD_GT = 4;

    private record Part(BlockPos pos, String type, String facing, int delay, String net, String fixed) {
        BlockState state() {
            return switch (type) {
                case "stone" -> Blocks.STONE.defaultBlockState();
                case "repeater" -> Blocks.REPEATER.defaultBlockState()
                        .setValue(RepeaterBlock.FACING, Direction.byName(facing))
                        .setValue(RepeaterBlock.DELAY, delay);
                case "redstone_wire" -> Blocks.REDSTONE_WIRE.defaultBlockState()
                        .setValue(RedstoneWireBlock.NORTH, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.EAST, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.SOUTH, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.WEST, RedstoneSide.SIDE);
                default -> throw new IllegalArgumentException("Unknown block " + type);
            };
        }
    }

    private record Port(String net, BlockPos drive, BlockPos input, BlockPos output, int expectedGt) {}
    private record Vector(boolean interference, String name, Set<String> high) {
        String scene() { return interference ? "interference" : "clean"; }
    }

    private final ServerLevel level;
    private final Path out;
    private final String runId, fixtureName;
    private final List<Part> parts = new ArrayList<>();
    private final List<Part> wires = new ArrayList<>();
    private final List<Port> ports = new ArrayList<>();
    private final Set<Long> chunks = new HashSet<>();
    private final List<Vector> vectors = new ArrayList<>();
    private final Map<String, String> candidate = new LinkedHashMap<>();
    private final Map<String, Observation> observations = new LinkedHashMap<>();
    private final List<Map<String, Object>> cases = new ArrayList<>();
    private final BlockPos source;
    private final int windowGt;
    private final long priorWork, workLimit;

    private final StringBuilder waveform = new StringBuilder(
            "runId\tscene\tcase\tgameTime\tgt\tphase\tnet\tdriveBlock\tinput\toutput\tinterferenceBlock\n");
    private final StringBuilder assertions = new StringBuilder(
            "runId\tscene\tcase\tnet\texpectedInput\tinputT0\tinputPost0\tinputEnd\toutputT0\toutputEnd"
            + "\texpectedRiseGt\tinputRiseGt\toutputRiseGt\tfirstViolationGt\tphase\tresult\tviolations\n");
    private final StringBuilder wireWave = new StringBuilder(
            "runId\tscene\tcase\tgameTime\tgt\tphase\tnet\tx\ty\tz\tpower\n");
    private final StringBuilder feedback = new StringBuilder("runId\tnet\tx\ty\tz\tsourceX\tsourceY\tsourceZ\tcandidateId\n");
    private final Set<BlockPos> poweredBeforeInjection = new HashSet<>();
    private Map<String, Object> firstFault;
    private long installedAt, lastTick, caseStart;
    private final long startedNs = System.nanoTime();
    private long installStartNs, runStartNs, sampleNs, driveNs;
    private int index, failedAssertions, failedCases;
    private boolean installed, finished;

    public RouteProbe(ServerLevel level, Path fixture, Path out, String runId) throws Exception {
        this.level = level;
        this.out = Files.createDirectories(out);
        this.runId = runId;
        fixtureName = fixture.getFileName().toString();
        Path candidateFile = fixture.resolve("candidate.tsv");
        String[] info = rows(candidateFile).getFirst();
        candidate.put("candidateId", info[0]);
        if (!info[1].equals("-")) candidate.put("parentId", info[1]);
        if (!info[2].equals("-")) candidate.put("triggerRunId", info[2]);
        workLimit = Long.parseLong(info[4]);
        priorWork = Long.parseLong(info[5]);
        for (String[] row : rows(fixture.resolve("blocks.tsv"))) {
            Part part = new Part(position(row, 0), row[3], row[4], Integer.parseInt(row[5]), row[6], row[7]);
            parts.add(part);
            if (part.type.equals("redstone_wire")) wires.add(part);
        }
        Set<String> nets = new LinkedHashSet<>();
        for (String[] row : rows(fixture.resolve("ports.tsv"))) {
            if (!nets.add(row[0])) throw new IOException("Duplicate net " + row[0]);
            ports.add(new Port(row[0], position(row, 1), position(row, 4), position(row, 7), Integer.parseInt(row[10])));
        }
        windowGt = ports.stream().mapToInt(Port::expectedGt).max().orElseThrow() + HOLD_GT;
        Path injection = fixture.resolve("interference.tsv");
        source = Files.exists(injection) ? position(rows(injection).getFirst(), 0) : null;
        for (Part wire : wires) {
            if (!nets.contains(wire.net)) throw new IOException("No port for wire " + wire.net);
        }
        if (Files.isRegularFile(fixture.resolve("spec.json"))) {
            readVectors(fixture.resolve("spec.json"), nets);
        } else {
            addVectors(false, nets);
            if (source != null) addVectors(true, nets);
        }
        for (long key : chunks.stream().sorted().toList()) {
            ChunkPos chunk = ChunkPos.unpack(key);
            level.setChunkForced(chunk.x(), chunk.z(), true);
        }
        ProbeMod.write(out.resolve("native-started.json"), Map.of("runId",runId,"candidateId",info[0]));
    }

    private static List<String[]> rows(Path file) throws IOException {
        return Files.readAllLines(file).stream().skip(1).filter(line -> !line.isBlank())
                .map(line -> line.split("\t", -1)).toList();
    }

    private BlockPos position(String[] row, int i) {
        BlockPos p = new BlockPos(Integer.parseInt(row[i]), BASE_Y + Integer.parseInt(row[i + 1]),
                Integer.parseInt(row[i + 2]));
        chunks.add(ChunkPos.pack(p));
        return p;
    }

    private static String local(BlockPos p) {
        return p.getX() + "\t" + (p.getY() - BASE_Y) + "\t" + p.getZ();
    }

    private void readVectors(Path file, Set<String> nets) throws IOException {
        var spec=Json.read(file,Scenario.class);
        var deps=spec.dependencies();
        if(!"RouteLab".equals(spec.environment()) || deps==null || !deps.has("contractFormat") ||
                !deps.has("version") || deps.get("version").getAsInt()!=2 || !deps.has("appliesTo") ||
                !"std.Crossbar".equals(deps.get("appliesTo").getAsString()))
            throw new IOException("A frozen RouteLab specification is required. Earlier recordings are history only.");
        spec.validateContract();
        candidate.put("specId",spec.specId());
        for (var trial:spec.trials()) {
            var id=trial.id().split("/",2);
            if (id.length!=2 || trial.duration()!=windowGt || trial.warmup()!=windowGt)
                throw new IOException("Incompatible route timing or trial identity");
            boolean disturbed=false;
            var seen=new LinkedHashSet<String>();
            var high=new LinkedHashSet<String>();
            for(var action:trial.actions()){
                var data=action.data();
                if(action.gt()!=0)throw new IOException("Route actions must start at T0");
                switch(action.kind()) {
                    case "drive" -> {
                        String port=action.port();
                        if(!port.endsWith("in"))throw new IOException("Invalid driver "+port);
                        String net=port.substring(0,port.length()-2);
                        if(!seen.add(net))throw new IOException("Duplicate driver "+port);
                        if(data.get("value").getAsBoolean())high.add(net);
                    }
                    case "disturb" -> {
                        var p=data.getAsJsonObject("position");
                        if (source==null || source.getX()!=p.get("x").getAsInt() || source.getY()!=BASE_Y+p.get("y").getAsInt()
                                || source.getZ()!=p.get("z").getAsInt() || !"minecraft:redstone_block".equals(data.get("block").getAsString()))
                            throw new IOException("Changed interference source");
                        disturbed=true;
                    }
                    default -> throw new IOException("Unknown route action");
                }
            }
            if(!nets.equals(seen) || !(disturbed?"interference":"clean").equals(id[0]))
                throw new IOException("Changed driver set or trial conditions");
            vectors.add(new Vector(disturbed,id[1],high));
        }
    }

    private void addVectors(boolean interference, Set<String> nets) {
        vectors.add(new Vector(interference, "all-low", Set.of()));
        vectors.add(new Vector(interference, "all-high", nets));
        if (nets.size()>64) {
            // Complementary binary codes separate every ordered pair of nets in at least one vector.
            var indexed = List.copyOf(nets);
            for (int bit = 0; (1 << bit) < indexed.size(); bit++) {
                for (int v = 0; v <= 1; v++) {
                    Set<String> high = new LinkedHashSet<>();
                    for (int i = 0; i < indexed.size(); i++) {
                        if (((i >> bit) & 1) == v) high.add(indexed.get(i));
                    }
                    vectors.add(new Vector(interference, "bit-" + bit + "-" + v, high));
                }
            }
            return;
        }
        for (String net : nets) vectors.add(new Vector(interference, "only-" + net, Set.of(net)));
    }

    private void install() throws IOException {
        for (Part part : parts) requireAir(part.pos);
        for (String type : List.of("stone", "repeater", "redstone_wire")) {
            for (Part part : parts) {
                if (part.type.equals(type)) level.setBlockAndUpdate(part.pos, part.state());
            }
        }
        for (Port port : ports) requireAir(port.drive);
        if (source != null) requireAir(source);
        // Use vanilla's shape updates on the complete layout, including adjacent changes in height.
        for (Part wire : wires) {
            BlockState connected = Block.updateFromNeighbourShapes(level.getBlockState(wire.pos), level, wire.pos);
            level.setBlockAndUpdate(wire.pos, connected);
        }
        StringBuilder built = new StringBuilder("x\ty\tz\tnet\tfixed\tactualState\n");
        for (Part part : parts) {
            BlockState actual = level.getBlockState(part.pos);
            if (!actual.is(part.state().getBlock()) || !actual.canSurvive(level, part.pos)
                    || (part.type.equals("repeater") && (actual.getValue(RepeaterBlock.FACING) != Direction.byName(part.facing)
                    || actual.getValue(RepeaterBlock.DELAY) != part.delay))) {
                throw new IOException("Installation mismatch at " + part.pos + " for " + part + " got " + actual);
            }
            built.append(local(part.pos)).append('\t').append(part.net).append('\t').append(part.fixed)
                    .append('\t').append(actual).append('\n');
        }
        Files.writeString(out.resolve("installation.tsv"), built);
    }

    private void requireAir(BlockPos pos) throws IOException {
        if (!level.getBlockState(pos).isAir()) throw new IOException("Occupied fixture position " + pos);
    }

    /** Called at the server tick boundary. A completed run can be a measured FAIL. */
    public boolean tick() throws Exception {
        if (finished) return true;
        long now = level.getGameTime();
        if (!installed) {
            // The actual scheduled-tick queue also requires the entity data to be loaded.
            if (!chunks.stream().allMatch(level::isPositionTickingWithEntitiesLoaded)) return false;
            installStartNs = System.nanoTime();
            install();
            runStartNs = System.nanoTime();
            installed = true;
            installedAt = lastTick = now;
            caseStart = now + windowGt;
            return false;
        }
        if (now == lastTick) return false;
        if (priorWork + now - installedAt > workLimit) {
            throw new IOException("BUDGET_EXHAUSTED during native confirmation");
        }
        if (!chunks.stream().allMatch(level::isPositionTickingWithEntitiesLoaded)) {
            throw new IOException("Scheduled ticks suspended in a fixture chunk at " + now);
        }
        if (now != lastTick + 1) throw new IOException("Missing game ticks between " + lastTick + " and " + now);
        lastTick = now;
        if (now < caseStart) return false;
        Vector vector = vectors.get(index);
        int gt = Math.toIntExact(now - caseStart);
        if (gt == 0) {
            observations.clear();
            for (Port port : ports) observations.put(port.net, new Observation(port, vector.high.contains(port.net)));
        }
        long t = System.nanoTime();
        sample(vector, gt, "pre");
        sampleNs += System.nanoTime() - t;
        if (gt == 0) {
            t = System.nanoTime();
            if (vector.interference && vector.high.isEmpty()) setSource(source, true);
            for (Port port : ports) setSource(port.drive, vector.high.contains(port.net));
            driveNs += System.nanoTime() - t;
        }
        t = System.nanoTime();
        sample(vector, gt, "post");
        sampleNs += System.nanoTime() - t;
        if (gt < windowGt) return false;
        closeCase(vector);
        if (++index == vectors.size()) {
            saveResults();
            finished = true;
            return true;
        }
        t = System.nanoTime();
        for (Port port : ports) setSource(port.drive, false);
        driveNs += System.nanoTime() - t;
        caseStart = now + windowGt;
        return false;
    }

    private void setSource(BlockPos position, boolean enabled) {
        Block block = enabled ? Blocks.REDSTONE_BLOCK : Blocks.AIR;
        if (!level.getBlockState(position).is(block)) level.setBlockAndUpdate(position, block.defaultBlockState());
    }

    private int power(BlockPos p) { return level.getBlockState(p).getValue(RedstoneWireBlock.POWER); }

    private void sample(Vector v, int gt, String phase) {
        boolean baseline = gt == 0 && phase.equals("pre");
        boolean injected = source != null && level.getBlockState(source).is(Blocks.REDSTONE_BLOCK);
        boolean expectSource = v.interference && !(baseline && v.high.isEmpty());
        if (injected != expectSource) throw new IllegalStateException("Interference source mismatch at " + source);
        String key = runId + "\t" + v.scene() + "\t" + v.name + "\t" + lastTick + "\t" + gt + "\t" + phase + "\t";
        for (Port p : ports) {
            int in = power(p.input), output = power(p.output);
            boolean active = level.getBlockState(p.drive).is(Blocks.REDSTONE_BLOCK);
            if (active != (!baseline && v.high.contains(p.net))) {
                throw new IllegalStateException("Drive mismatch at " + p.drive);
            }
            waveform.append(key).append(p.net).append('\t').append(active).append('\t')
                    .append(in).append('\t').append(output).append('\t').append(injected).append('\n');
            observations.get(p.net).record(gt, phase, baseline, in, output);
        }
        if (gt > 0 && phase.equals("pre")) return; // No actions after t=0. Scan each later wire boundary once.
        boolean allLow = v.high.isEmpty();
        Part fault = null;
        int strongest = 0;
        for (Part wire : wires) {
            if (!baseline && v.high.contains(wire.net)) continue;
            int strength = power(wire.pos);
            if ((allLow && source != null) || strength > 0) {
                wireWave.append(key).append(wire.net).append('\t').append(local(wire.pos))
                        .append('\t').append(strength).append('\n');
            }
            if (strength == 0) continue;
            observations.get(wire.net).fail(gt, phase, "inactive-wire-powered");
            if (!v.interference || !allLow || firstFault != null) continue;
            if (baseline) poweredBeforeInjection.add(wire.pos);
            else if (!poweredBeforeInjection.contains(wire.pos)
                    && (fault == null || nearer(wire, strength, fault, strongest))) {
                fault = wire;
                strongest = strength;
            }
        }
        if (fault != null) {
            firstFault = Map.of("net", fault.net, "gt", gt, "phase", phase, "power", strongest,
                    "local", List.of(fault.pos.getX(), fault.pos.getY() - BASE_Y, fault.pos.getZ()));
            feedback.append(runId).append('\t').append(fault.net).append('\t').append(local(fault.pos)).append('\t')
                    .append(local(source)).append('\t').append(candidate.get("candidateId")).append('\n');
        }
    }

    // Several dust cells can rise at the same sampled boundary. Pick the closest live cell to the source.
    private boolean nearer(Part a, int aPower, Part b, int bPower) {
        int da = source.distManhattan(a.pos), db = source.distManhattan(b.pos);
        if (da != db) return da < db;
        if (aPower != bPower) return aPower > bPower;
        return Comparator.<BlockPos>comparingInt(BlockPos::getX).thenComparingInt(BlockPos::getY)
                .thenComparingInt(BlockPos::getZ).compare(a.pos, b.pos) < 0;
    }

    private static final class Observation {
        final Port port;
        final boolean high;
        final Set<String> faults = new LinkedHashSet<>();
        int inputT0, outputT0, inputPost0, input, output;
        String inputRise = "-", outputRise = "-", firstViolation = "-", firstPhase = "-";

        Observation(Port port, boolean high) { this.port = port; this.high = high; }

        void record(int gt, String phase, boolean baseline, int in, int out) {
            if (baseline) {
                inputT0 = in;
                outputT0 = out;
                if (in != 0 || out != 0) fail(gt, phase, "powered-before-drive");
            } else {
                if (gt == 0) inputPost0 = in;
                if (input == 0 && in > 0 && inputRise.equals("-")) inputRise = Integer.toString(gt);
                if (output == 0 && out > 0 && outputRise.equals("-")) outputRise = Integer.toString(gt);
                if (in != (high ? 15 : 0)) fail(gt, phase, high ? "input-strength" : "input-crosstalk");
                if (!high && out > 0) fail(gt, phase, "output-crosstalk");
                if (high && gt < port.expectedGt && out > 0) fail(gt, phase, "early-output");
                if (high && gt >= port.expectedGt && out == 0) fail(gt, phase, "output-low");
            }
            input = in;
            output = out;
        }

        void fail(int gt, String phase, String fault) {
            if (faults.isEmpty()) {
                firstViolation = Integer.toString(gt);
                firstPhase = phase;
            }
            faults.add(fault);
        }
    }

    private void closeCase(Vector v) {
        int failed = 0;
        for (Observation obs : observations.values()) {
            boolean pass = obs.faults.isEmpty();
            if (!pass) failed++;
            assertions.append(runId).append('\t').append(v.scene()).append('\t').append(v.name).append('\t')
                    .append(obs.port.net).append('\t').append(obs.high ? 15 : 0).append('\t')
                    .append(obs.inputT0).append('\t').append(obs.inputPost0).append('\t').append(obs.input).append('\t')
                    .append(obs.outputT0).append('\t').append(obs.output).append('\t')
                    .append(obs.high ? obs.port.expectedGt : "-").append('\t')
                    .append(obs.inputRise).append('\t').append(obs.outputRise).append('\t')
                    .append(obs.firstViolation).append('\t').append(obs.firstPhase).append('\t')
                    .append(pass ? "PASS" : "FAIL").append('\t').append(String.join(",", obs.faults)).append('\n');
        }
        if (failed != 0) failedCases++;
        failedAssertions += failed;
        cases.add(Map.of("scene", v.scene(), "case", v.name, "startGameTime", caseStart,
                "failedPorts", failed, "result", failed == 0 ? "PASS" : "FAIL"));
    }

    private void saveResults() throws IOException {
        long runNs = System.nanoTime() - runStartNs;
        Files.writeString(out.resolve("waveform.tsv"), waveform);
        Files.writeString(out.resolve("assertions.tsv"), assertions);
        Files.writeString(out.resolve("interference-wave.tsv"), wireWave);
        Files.writeString(out.resolve("feedback.tsv"), feedback);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("runId", runId);
        summary.putAll(candidate);
        summary.put("fixture", fixtureName);
        summary.put("result", failedCases == 0 ? "PASS" : "FAIL");
        summary.put("origin", List.of(0, BASE_Y, 0));
        summary.put("blocks", parts.size());
        summary.put("ports", ports.size());
        summary.put("startGameTime", installedAt);
        summary.put("endGameTime", lastTick);
        summary.put("workLimit", workLimit);
        summary.put("priorWork", priorWork);
        summary.put("simulationTicks", lastTick - installedAt);
        summary.put("preparationMs", (installStartNs - startedNs) / 1e6);
        summary.put("installationMs", (runStartNs - installStartNs) / 1e6);
        summary.put("measuredRunMs", runNs / 1e6);
        summary.put("measuredTicksPerSecond", (lastTick - installedAt) * 1e9 / runNs);
        summary.put("samplingMs", sampleNs / 1e6);
        summary.put("driveAndResetMs", driveNs / 1e6);
        summary.put("workAfterSimulation", priorWork + lastTick - installedAt);
        summary.put("chunks", chunks.size());
        summary.put("pattern", vectors.stream().anyMatch(v->v.name().startsWith("bit-")) ? "complementary-binary" : "one-hot");
        summary.put("windowGt", windowGt);
        summary.put("resetGt", windowGt);
        summary.put("caseCount", cases.size());
        summary.put("failedCases", failedCases);
        summary.put("assertions", cases.size() * ports.size());
        summary.put("failedAssertions", failedAssertions);
        if (source != null) summary.put("interferenceLocal", List.of(source.getX(), source.getY() - BASE_Y, source.getZ()));
        summary.put("feedbackRows", firstFault == null ? 0 : 1);
        if (firstFault != null) summary.put("firstPoweredWire", firstFault);
        summary.put("cases", cases);
        Files.writeString(out.resolve("summary.json"), new GsonBuilder().setPrettyPrinting().create().toJson(summary) + "\n");
    }

    public boolean passed() { return finished && failedCases == 0; }
    public String result() { return !finished ? "RUNNING" : passed() ? "PASS" : "FAIL"; }
}
