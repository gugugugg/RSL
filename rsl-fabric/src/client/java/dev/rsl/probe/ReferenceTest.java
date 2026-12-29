package dev.rsl.probe;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

public final class ReferenceTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        if (!"spawn".equals(ProbeMod.MODE)) return;
        var arms = SpawnProbe.Arm.values();
        for (int round = 0; round < Integer.getInteger("rsl.rounds", 3); round++) {
            String seed = Integer.toString(round + 1);
            for (int i = 0; i < arms.length; i++) {
                var arm = arms[(i + round) % arms.length];
                var out = ProbeMod.OUT.resolve("seed-" + seed).resolve(arm.name());
                try (var world = context.worldBuilder().adjustSettings(ui -> ui.setSeed(seed)).create()) {
                    var server = world.getServer();
                    var probe = server.computeOnServer(s -> {
                        var player = s.getPlayerList().getPlayers().getFirst();
                        return ProbeMod.start(s.overworld(), new SpawnProbe(s.overworld(), player, arm, out), out);
                    });
                    server.waitFor(s -> probe.finished, ClientGameTestContext.NO_TIMEOUT);
                    if (probe.error != null) throw new IllegalStateException(probe.error);
                }
            }
        }
    }
}
