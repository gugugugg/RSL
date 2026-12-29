package dev.rsl.probe;

import com.google.gson.GsonBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ProbeMod implements ModInitializer {
    static final String MODE = System.getProperty("rsl.mode", "");
    static final String ID = System.getProperty("rsl.runId", "local");
    static final String INPUT = System.getProperty("rsl.input", "baseline");
    static final Path ROOT = Path.of(System.getProperty("rsl.root", "."));
    static final Path OUT = ROOT.resolve(ID);
    private static Experiment running;

    @FunctionalInterface
    public interface Step {
        boolean advance() throws Exception;
    }

    public static final class Experiment {
        final ServerLevel level;
        final Step step;
        final Path out;
        final long started = System.nanoTime();
        final long startTime;
        int ticks;
        long peakBytes;
        public volatile boolean finished;
        public Exception error;

        Experiment(ServerLevel level, Step step, Path out) {
            this.level = level;
            this.step = step;
            this.out = out;
            this.startTime = level.getGameTime();
        }

        void tick() {
            try {
                ticks++;
                var vm = Runtime.getRuntime();
                peakBytes = Math.max(peakBytes, vm.totalMemory() - vm.freeMemory());
                if (!step.advance()) return;
                long nanos = System.nanoTime() - started;
                write(out.resolve("execution.json"), Map.of(
                        "runId", System.getProperty("rsl.runId", ID), "mode", MODE, "elapsedMs", nanos / 1e6,
                        "serverEndTicks", ticks, "levelTicks", level.getGameTime() - startTime,
                        "observedTicksPerSecond", ticks * 1e9 / nanos, "peakSampledHeapBytes", peakBytes,
                        "seed", level.getSeed(), "minecraft", level.getServer().getServerVersion()));
            } catch (Exception failure) {
                error = failure;
                failure.printStackTrace();
            }
            running = null;
            finished = true;
        }
    }

    static void write(Path file, Object result) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(result) + "\n");
    }

    public static Experiment start(ServerLevel level, Step step, Path out) {
        if (running != null) throw new IllegalStateException("A probe is still running");
        return running = new Experiment(level, step, out);
    }

    @Override
    public void onInitialize() {
        if (MODE.isBlank() || MODE.startsWith("construction")) new dev.rsl.build.BuildMod().onInitialize();
        ServerTickEvents.END_SERVER_TICK.register(ProbeMod::advance);
    }

    private static void advance(MinecraftServer server) {
        if (running != null && running.level.getServer() == server) running.tick();
    }
}
