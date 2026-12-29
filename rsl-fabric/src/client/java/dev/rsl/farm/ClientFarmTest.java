package dev.rsl.farm;

import dev.rsl.core.Json;
import dev.rsl.probe.ProbeMod;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

public final class ClientFarmTest implements FabricClientGameTest {
    @Override public void runTest(ClientGameTestContext context) {
        if ("execute".equals(System.getProperty("rsl.mode")) && System.getProperty("rsl.clientTrials")!=null) {
            ClientTrials.run(context,Path.of(System.getProperty("rsl.clientTrials")));
            return;
        }
        if (!"farm-client".equals(System.getProperty("rsl.mode"))) return;
        Path input = Path.of(System.getProperty("rsl.input"));
        Path root = Path.of(System.getProperty("rsl.root"), System.getProperty("rsl.runId"));
        var arms = List.of("farm-real", "farm-virtual", "farm-loaded");
        var seeds = seeds(input);
        for (int round = 0; round < seeds.size(); round++) {
            String seed = Integer.toString(seeds.get(round));
            for (int i = 0; i < arms.size(); i++) {
                String arm = arms.get((round+i) % arms.size());
                Path out = root.resolve("seed-" + seed).resolve(arm);
                try (var world = context.worldBuilder().adjustSettings(ui -> ui.setSeed(seed)).create()) {
                    var server = world.getServer();
                    var run = server.computeOnServer(s -> {
                        try {
                            var step = FarmRun.create(s.overworld(), out, arm, input);
                            return ProbeMod.start(s.overworld(), step, out);
                        } catch (Exception e) {
                            throw new IllegalStateException("Cannot initialize " + arm, e);
                        }
                    });
                    server.waitFor(s -> run.finished, ClientGameTestContext.NO_TIMEOUT);
                    if (run.error != null) throw new IllegalStateException(run.error);
                }
            }
        }
    }

    private static List<Integer> seeds(Path input) {
        var options = input.resolve("farm.json");
        try {
            if (Files.exists(options)) {
                var config = Json.read(options);
                if (config.has("clientWorldSeeds"))
                    return config.getAsJsonArray("clientWorldSeeds").asList().stream().map(e -> e.getAsInt()).toList();
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read client farm scenarios", e);
        }
        return IntStream.rangeClosed(1, Integer.getInteger("rsl.rounds",1)).boxed().toList();
    }
}
