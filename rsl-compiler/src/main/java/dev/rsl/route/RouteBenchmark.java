package dev.rsl.route;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static dev.rsl.route.Circuit.*;

public final class RouteBenchmark {
    public static void main(String[] args) throws Exception {
        Path out = Path.of("rsl-compiler/build/routes"), feedback = null, verify = null;
        long limit = 5_000_000, simulationTicks = 0;
        String parent = "array16";
        boolean fixturesOnly = false, benchOnly = false;
        int[] sizes = {16, 64, 256, 512, 1024};
        int runs = 3;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> out = Path.of(args[++i]);
                case "--feedback" -> feedback = Path.of(args[++i]);
                case "--parent" -> parent = args[++i];
                case "--verify-repair" -> verify = Path.of(args[++i]);
                case "--simulation-ticks" -> simulationTicks = Long.parseLong(args[++i]);
                case "--fixtures-only" -> fixturesOnly = true;
                case "--bench-only" -> benchOnly = true;
                case "--sizes" -> sizes = Arrays.stream(args[++i].split(",")).mapToInt(Integer::parseInt).toArray();
                case "--runs" -> runs = Integer.parseInt(args[++i]);
                case "--budget" -> limit = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException(args[i]);
            }
        }
        if (feedback != null) {
            RouteBundle.repair(out, parent, feedback, simulationTicks);
            return;
        }
        Files.createDirectories(out);
        if (verify != null) {
            RouteBundle.verifyRepair(verify, out, simulationTicks);
            return;
        }
        if (!benchOnly) RouteBundle.writeFixtures(out, limit);
        if (fixturesOnly) return;
        RouteChecks.run(out);
        writeMachine(out);
        try (BufferedWriter csv = Files.newBufferedWriter(out.resolve("routes.csv"))) {
            csv.write("case,nets,run,outcome,routed,candidates,work_limit,used,expansions,placements,attempts,ripups,"
                    + "fallbacks,blocks,dust,repeaters,stairs,crossings,min_dust_power,route_ns,physical_check_ns,total_ns,"
                    + "heap_before_bytes,heap_high_sample_bytes,heap_end_bytes,thread_allocated_bytes,detail\n");
            for (int run = 1; run <= runs; run++) {
                for (int size : sizes) {
                    sample(Scenarios.parallel(size), run, limit, csv);
                    sample(Scenarios.weave(size), run, limit, csv);
                    sample(Scenarios.congested(size), run, limit, csv);
                }
                sample(Scenarios.pinch(), run, limit, csv);
                sample(Scenarios.movable(), run, limit, csv);
            }
        }
    }

    private static void writeMachine(Path out) throws IOException {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        Files.write(out.resolve("machine.tsv"), List.of("key\tvalue", "startedUtc\t" + Instant.now(),
                "os\t" + os.getName() + " " + os.getVersion() + " " + os.getArch(),
                "processor\t" + System.getenv("PROCESSOR_IDENTIFIER"),
                "logicalCpus\t" + os.getAvailableProcessors(), "ramBytes\t" + os.getTotalMemorySize(),
                "jdk\t" + System.getProperty("java.runtime.version"), "vm\t" + System.getProperty("java.vm.name"),
                "maxHeapBytes\t" + Runtime.getRuntime().maxMemory(), "workers\t1"));
    }

    private static void sample(Job job, int run, long limit, BufferedWriter csv) throws IOException {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        System.gc();
        Budget b = new Budget(limit, 0);
        long heapBefore = b.sampledHeap;
        long allocatedBefore = bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        Result result = new Router(job, b, Set.of()).solve();
        long routedAt = System.nanoTime();
        b.sample();
        String physical = ",,,,,";
        boolean complete = result.outcome() == Outcome.STATIC_OK;
        if (complete) {
            List<Block> blocks = result.materialize(job);
            b.sample();
            PhysicalCheck.Report report = PhysicalCheck.inspect(job, blocks, b);
            if ((job.name().equals("weave") || job.name().equals("congested"))
                    && report.crossings() < (job.nets().size() / 2) * (job.nets().size() / 2)) {
                throw new IllegalStateException("fewer crossings than demanded by endpoint permutation");
            }
            if (job.name().equals("congested") && b.ripups == 0) throw new IllegalStateException("no rip-up in tunnel");
            physical = blocks.size() + "," + report.dust() + "," + report.repeaters() + "," + report.stairs()
                    + "," + report.crossings() + "," + report.minPower();
        }
        long done = System.nanoTime();
        long allocated = allocatedBefore < 0 ? -1 : bean.getCurrentThreadAllocatedBytes() - allocatedBefore;
        b.sample();
        long heapEnd = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        String line = job.name() + "," + job.nets().size() + "," + run + "," + result.outcome() + ","
                + result.traces().size() + "," + (complete ? 1 : 0) + "," + limit + "," + b.used + "," + b.expansions
                + "," + b.placements + "," + b.attempts + "," + b.ripups + "," + b.fallbacks + "," + physical
                + "," + (routedAt - start) + "," + (done - routedAt) + "," + (done - start) + "," + heapBefore
                + "," + b.sampledHeap + "," + heapEnd + "," + allocated + "," + result.detail().replace(',', ' ');
        csv.write(line);
        csv.newLine();
        csv.flush();
        System.out.println(line);
    }
}
