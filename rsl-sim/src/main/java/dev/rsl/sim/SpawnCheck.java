package dev.rsl.sim;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.rsl.sim.Evidence.*;

final class SpawnCheck {
    private record Trial(int seed, String arm, int ticks, int eligible, int passes, int slimes,
                         int firstSlimeGt, int spawnedInAnotherChunk, int surfaceY, boolean client) {}

    static Map<String, Object> verify(Path root, int rounds, int window) throws IOException {
        List<Trial> trials = new ArrayList<>();
        Path spawn = root.resolve("spawn");
        try (var paths = Files.list(spawn)) {
            require(rounds > 0 && paths.filter(Files::isDirectory).count() == rounds,
                    "Expected " + rounds + " paired client seeds");
        }
        for (int seed = 1; seed <= rounds; seed++) {
            var dir = spawn.resolve("seed-" + seed);
            var real = trial(dir.resolve("REAL"), "REAL", seed, true);
            var virtual = trial(dir.resolve("VIRTUAL"), "VIRTUAL", seed, true);
            var negative = trial(dir.resolve("LOADED_ONLY"), "LOADED_ONLY", seed, true);
            require(real.ticks == window && virtual.ticks == window && negative.ticks == window && real.surfaceY == virtual.surfaceY
                    && real.surfaceY == negative.surfaceY && real.passes == virtual.passes, "Unmatched trial conditions " + seed);
            require(Files.mismatch(dir.resolve("REAL/chunks.tsv"), dir.resolve("VIRTUAL/chunks.tsv")) == -1,
                    "Native participation differs between arms for seed " + seed);
            trials.addAll(List.of(real, virtual, negative));
        }
        Trial headless = trial(root.resolve("afk"), "VIRTUAL", 0, false);
        Trial empty = trial(root.resolve("empty"), "LOADED_ONLY", 0, false);
        require(headless.surfaceY == empty.surfaceY && headless.ticks == window && empty.ticks == window, "Headless pair mismatch");
        return Map.of("result", "PASS", "clientTrials", trials, "headless", List.of(headless, empty),
                "pairedSeeds", rounds, "comparison", "local-cap participation and actual natural spawns");
    }

    private static Trial trial(Path dir, String arm, int seed, boolean client) throws IOException {
        var info = json(dir.resolve("summary.json"));
        int n = number(info, "ticks");
        boolean positive = !arm.equals("LOADED_ONLY");
        boolean real = arm.equals("REAL");
        int expect = positive ? n : 0;
        require(text(info, "arm").equals(arm) && number(info, "seed") == seed && flag(info, "clientConnected") == client
                && flag(info, "targetIsConnectedPlayer") == real && flag(info, "targetRegisteredInLevel") == positive
                && text(info, "connectedGameMode").equals(client ? (real ? "survival" : "spectator") : "none")
                && text(info, "targetGameMode").equals(positive ? "survival" : "none"), "Wrong player roles in " + dir);
        int surface = number(info, "surfaceY");
        require(info.getAsJsonArray("center").get(1).getAsInt() == surface + 40 && number(info, "simulationDistance") == 6
                && text(info, "difficulty").equals("HARD"), "Wrong AFK conditions in " + dir);
        require(number(info, "eligibleTicks") == expect && number(info, "targetTicks") == expect
                && number(info, "ticksWithTargetInLocalCap") == expect && number(info, "allChunksTicking") == n
                && number(info, "inPlaceTicks") == n && number(info, "otherInLocalCap") == 0, "Missing eligibility evidence " + dir);

        Set<String> seen = new HashSet<>();
        for (var line : rows(dir.resolve("chunks.tsv"))) {
            var f = line.split("\t");
            int x = Integer.parseInt(f[0]), z = Integer.parseInt(f[1]);
            require(x >= 15 && x <= 25 && z >= 15 && z <= 25 && seen.add(x + "," + z)
                    && Integer.parseInt(f[3]) == expect && Integer.parseInt(f[4]) == expect, "Chunk participation " + line);
        }
        require(seen.size() == 121, "Expected 121 measured chunks");
        var ticks = rows(dir.resolve("ticks.tsv"));
        require(ticks.size() == n && n > 0, "Missing tick evidence " + dir);
        int passes = 0, births = 0, slimes = 0;
        int start = number(info, "startGameTime");
        for (int t = 0; t < n; t++) {
            var f = ticks.get(t).split("\t");
            int probes = Integer.parseInt(f[6]);
            require(Integer.parseInt(f[0]) == t && Integer.parseInt(f[1]) == start + t + 1 && f[2].equals("121")
                    && f[3].equals(positive ? "1" : "0") && Boolean.parseBoolean(f[4]) == positive
                    && Integer.parseInt(f[5]) == (positive ? 289 : 0) && probes == (positive ? 121 : 0)
                    && f[8].equals(f[9]) && (Integer.parseInt(f[9]) > 0) == positive && f[10].equals("0")
                    && f[13].equals("true"), "Unexpected spawn tick " + dir + " " + ticks.get(t));
            passes += probes;
            births += Integer.parseInt(f[11]);
            slimes += Integer.parseInt(f[12]);
        }
        var entities = rows(dir.resolve("natural.tsv"));
        int first = -1, count = 0, outsideSource = 0;
        int[] birthsByTick = new int[n], slimesByTick = new int[n];
        Set<String> ids = new HashSet<>();
        for (var row : entities) {
            var f = row.split("\t");
            int tick = Integer.parseInt(f[0]);
            require(positive && tick >= 0 && tick < n && Integer.parseInt(f[1]) == start + tick + 1
                    && ids.add(f[3]) && Boolean.parseBoolean(f[12]), "Unattributed natural birth " + row);
            require(seen.contains(f[7] + "," + f[8]) && seen.contains(f[10] + "," + f[11]), "Spawn outside monitored region " + row);
            require(Math.floor(Double.parseDouble(f[4]) / 16) == Integer.parseInt(f[7])
                    && Math.floor(Double.parseDouble(f[6]) / 16) == Integer.parseInt(f[8]), "Reported birth position mismatch");
            birthsByTick[tick]++;
            if (!f[2].equals("minecraft:slime")) continue;
            slimesByTick[tick]++;
            if (!f[7].equals(f[10]) || !f[8].equals(f[11])) outsideSource++;
            require(Boolean.parseBoolean(f[9]) && Double.parseDouble(f[5]) < 40, "Unexpected slime position " + row);
            if (first == -1) first = tick;
            count++;
        }
        for (int t = 0; t < n; t++) {
            var f = ticks.get(t).split("\t");
            require(Integer.parseInt(f[11]) == birthsByTick[t] && Integer.parseInt(f[12]) == slimesByTick[t],
                    "Natural birth count differs at " + dir + " tick " + t);
        }
        require(births == entities.size() && slimes == count && (slimes > 0) == positive
                && slimes == number(info, "slimesInSlimeChunksWithTarget") && passes == number(info, "chunkPasses"),
                "Spawn totals cannot be verified " + dir);
        return new Trial(seed, arm, n, expect, passes, slimes, first, outsideSource, surface, client);
    }
}
