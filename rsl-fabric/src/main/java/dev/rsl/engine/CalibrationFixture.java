package dev.rsl.engine;

import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import dev.rsl.probe.ProbeMod;
import dev.rsl.profile.ProfileExporter;
import dev.rsl.profile.TargetProfile;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Independent GameTest processes share a pose and an exported catalog, never a world. */
public final class CalibrationFixture {
    private CalibrationFixture() {}

    record Pose(String id, Pos mount, String axis) {}

    public static void prepare(ServerLevel level, Path out) throws IOException {
        var target = ProfileExporter.export(level, out.resolve("profile.json"));
        var poses = List.of(
                new Pose("original", new Pos(0, 80, 0), "+X"),
                new Pose("east-inside", new Pos(6, 80, 6), "+X"),
                new Pose("east-edge", new Pos(14, 80, 6), "+X"),
                new Pose("south-inside", new Pos(6, 80, 6), "+Z"),
                new Pose("south-edge", new Pos(6, 80, 14), "+Z"));
        Json.write(out.resolve("poses.json"), poses);
        for (var pose : poses) writePlan(out.resolve(pose.id()), pose, target);
    }

    private static void writePlan(Path folder, Pose pose, TargetProfile target) throws IOException {
        Files.createDirectories(folder);
        String descriptor = Json.GSON.toJson(pose);
        Files.writeString(folder.resolve("pose.json"), descriptor + "\n");
        Files.copy(folder.resolveSibling("profile.json"), folder.resolve("profile.json"));
        var source = new Blueprint.Source("pose.json", 1, 1, 0, descriptor.length(), pose.id(),
                "calibration fixture", List.of(pose.id()));
        var cells = new ArrayList<Blueprint.Cell>();
        var ports = new ArrayList<Blueprint.Port>();
        var forward = Pos.dir(pose.axis());
        var side = forward.cross(Pos.dir("+Y"));
        var names = List.of("in", "head", "tail", "out");
        for (int lane = 0; lane < 2; lane++) {
            String row = lane == 0 ? "A" : "B";
            for (int i = 0; i < 4; i++) {
                var pos = forward.scale(i).add(side.scale(2 * lane));
                var origin = Map.of("block", source);
                cells.add(new Blueprint.Cell("main", pos, "minecraft:stone", Map.of(), row, origin));
                var track = pos.add(0, 1, 0);
                boolean wire = i == 0 || i == 3;
                var state = wire ? Map.<String, String>of() : target.repeater(pose.axis(), i == 1 ? 2 : 2 + lane);
                cells.add(new Blueprint.Cell("main", track, wire ? "minecraft:redstone_wire" : "minecraft:repeater",
                        state, row, origin));
                // The two internal read-only points expose the same boundary levels as the hand-built control.
                ports.add(new Blueprint.Port(names.get(i) + row, i == 0 ? "input" : "output", "Signal<Bool>",
                        "main", track, i == 0 ? forward.scale(-1).axis() : pose.axis(), row, null, null, !wire));
            }
        }
        var min = pose.axis().equals("+X") ? Pos.ZERO : new Pos(-2, 0, 0);
        var max = forward.scale(3).add(0, 1, 0).add(side.scale(2)).sub(min);
        var part = new Blueprint.Part("main", "minecraft:overworld", Pos.ZERO, min, max, min, max);
        var revision = Json.obj("fixture", pose);
        Semantics.stamp(revision);
        var blueprint = new Blueprint(Json.id("candidate"), Json.id("design"), target.id(), "CalibrationTwin",
                List.of(part), cells, ports, List.of(), List.of(), revision);
        BlueprintIO.write(folder.resolve("candidate.rsbp"), blueprint);
        var actions = new ArrayList<Scenario.Action>();
        for (int gt : List.of(-12, 0)) for (String port : List.of("inA", "inB")) {
            var phase = new Blueprint.Source(source.file(), source.line(), source.column(), source.start(), source.end(),
                    source.path(), gt < 0 ? "setup" : "timeline", source.chain());
            actions.add(new Scenario.Action(gt, "drive", port,
                    Json.obj("payload", "Bool", "value", gt == 0 ? 15 : 0), phase));
        }
        var trial = new Scenario.Trial("both", 12, 12, actions, List.of());
        var dependencies = revision.deepCopy();
        dependencies.addProperty("profileId", target.id());
        dependencies.addProperty("minecraft", target.minecraft());
        dependencies.addProperty("loader", target.loader());
        var plan = new Scenario(null, "Calibration", blueprint.name(), "Lab",
                Map.of("main", pose.mount()), Json.obj("chunks", "loaded"), List.of(trial), dependencies)
                .freezeGenerated(blueprint);
        Json.write(folder.resolve("scenario.json"), plan);
    }

    public static ProbeMod.Step measure(ServerLevel level, Path out, Path fixture, String mode) throws Exception {
        // Record the actual transformed classes as well as the requested switch.
        boolean probes = mode.endsWith("-on");
        Json.write(out.resolve("probes.json"), Json.obj("enabled", probes,
                "blockDispatch", injected(ServerLevel.class, "rsl$recordDispatch"),
                "sectionWrite", injected(LevelChunk.class, "rsl$recordWrite")));
        return mode.startsWith("reference-") ? Calibration.measure(level, out, fixture, probes)
                : NativeRun.create(level, out, fixture);
    }

    private static boolean injected(Class<?> target, String method) {
        return Arrays.stream(target.getDeclaredMethods()).anyMatch(m -> m.getName().contains(method));
    }
}
