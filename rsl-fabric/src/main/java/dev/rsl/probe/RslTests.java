package dev.rsl.probe;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.gamerules.GameRules;

import java.nio.file.Files;

import static dev.rsl.probe.ProbeMod.*;

public final class RslTests {
    @GameTest(maxTicks = Integer.MAX_VALUE)
    public void measurement(GameTestHelper helper) throws Exception {
        ServerLevel level = helper.getLevel();
        if (System.getProperty("rsl.world") == null) {
            level.getServer().setDifficulty(Difficulty.PEACEFUL, true);
            level.getGameRules().set(GameRules.SPAWN_MOBS, false, level.getServer());
            level.getGameRules().set(GameRules.RANDOM_TICK_SPEED, 0, level.getServer());
        }
        Files.createDirectories(OUT);
        Step step = switch (MODE) {
            case "profile" -> {
                dev.rsl.profile.ProfileExporter.export(level, OUT.resolve("profile.json"));
                yield () -> true;
            }
            case "calibration-profile" -> {
                dev.rsl.engine.CalibrationFixture.prepare(level, OUT);
                yield () -> true;
            }
            case "reference-on", "reference-off", "runner-on", "runner-off" ->
                    dev.rsl.engine.CalibrationFixture.measure(level, OUT, ROOT.resolve(INPUT), MODE);
            case "reference", "calibrate" -> dev.rsl.engine.Calibration.create(level, OUT, MODE.equals("reference"));
            case "execute", "batch" -> dev.rsl.engine.NativeRun.create(level, OUT, ROOT.resolve(INPUT));
            case "relay" -> dev.rsl.engine.PortalRelay.create(level, OUT, ROOT.resolve(INPUT));
            case "sorter" -> dev.rsl.sorter.SorterRun.create(level, OUT, ROOT.resolve(INPUT));
            case "construction-mp" -> dev.rsl.build.BuildMultiplayer.create(level, OUT);
            case "farm", "farm-zero", "farm-leak", "farm-natural", "farm-empty" ->
                    dev.rsl.farm.FarmRun.create(level, OUT, MODE, ROOT.resolve(INPUT));
            case "afk", "empty" -> new SpawnProbe(level, null, MODE.equals("afk")
                    ? SpawnProbe.Arm.VIRTUAL : SpawnProbe.Arm.LOADED_ONLY, OUT);
            case "baseline", "resume", "branch", "branch-origin", "swap", "missing", "profile-mismatch", "probe-off" -> {
                force(level, 0, 0);
                yield new TimingProbe(level);
            }
            case "route" -> {
                var route = new RouteProbe(level, ROOT.resolve("fixtures").resolve(INPUT), OUT, ID);
                yield route::tick;
            }
            case "smoke" -> () -> true;
            default -> throw new IllegalArgumentException("Unknown mode " + MODE);
        };
        var experiment = start(level, step, OUT);
        // GameTestHelper.onEachTick expands a full list up to maxTicks. One sequence
        // waits for the actual experiment, whose length comes from the frozen script.
        helper.startSequence()
                .thenWaitUntil(() -> helper.assertTrue(experiment.finished,"RSL experiment active"))
                .thenExecute(() -> { if (experiment.error!=null) helper.fail(experiment.error.toString()); })
                .thenSucceed();
    }

    static void force(ServerLevel level, int min, int max) {
        for (int x = min; x <= max; x++) {
            for (int z = min; z <= max; z++) {
                level.setChunkForced(x, z, true);
                level.getChunk(x, z);
            }
        }
    }
}
