package dev.rsl.sim;

import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.rsl.sim.Evidence.*;

public final class PrototypeCheck {
    @FunctionalInterface
    interface Review { Object check() throws Exception; }

    public static void main(String[] args) throws IOException {
        var root = Path.of(args[0]);
        var sections = new LinkedHashMap<String, Object>();
        var problems = new ArrayList<String>();
        Map<String, Review> reviews = new LinkedHashMap<>();
        reviews.put("replay", () -> ReplayCheck.verify(root));
        reviews.put("naturalSpawning", () -> SpawnCheck.verify(root, Integer.parseInt(args[1]), Integer.parseInt(args[2])));
        reviews.put("nativeRouting", () -> RouteCheck.verify(root));
        reviews.put("scaling", () -> benchmarks(root));
        for (var entry : reviews.entrySet()) {
            try {
                sections.put(entry.getKey(), entry.getValue().check());
                System.out.println(entry.getKey() + " PASS");
            } catch (Exception error) {
                problems.add(entry.getKey() + " " + error);
                sections.put(entry.getKey(), Map.of("result", "NOT_VERIFIED", "error", error.toString()));
                error.printStackTrace();
            }
        }
        var report = new GsonBuilder().setPrettyPrinting().create();
        sections.put("result", problems.isEmpty() ? "PASS" : "NOT_VERIFIED");
        Files.writeString(root.resolve("verification.json"), report.toJson(sections) + "\n");
        if (!problems.isEmpty()) throw new IllegalStateException(String.join("\n", problems));
    }

    private record Scale(String scenario, int nets, int blocks, int crossings, int work, int ripups, double medianMs,
                         double minMs, double maxMs, long peakSampledHeap) {}

    static Map<String, Object> benchmarks(Path root) throws IOException {
        var all = rows(root.resolve("benchmark/routes.csv")).stream().map(s -> s.split(",", -1)).toList();
        var constrained = rows(root.resolve("budget-10000/routes.csv")).stream().map(s -> s.split(",", -1)).toList();
        var checks = rows(root.resolve("benchmark/checks.csv")).stream().map(s -> s.split(",", -1)).toList();
        require(checks.size() >= 17 && checks.stream().allMatch(f -> f[2].equals(f[3])), "Physical or feasibility controls failed");
        for (String outcome : List.of("BUDGET_EXHAUSTED", "SEARCH_STALLED", "NO_SOLUTION")) {
            require(checks.stream().anyMatch(f -> f[3].equals(outcome)), "Missing " + outcome);
        }
        require(all.stream().allMatch(f -> f[3].equals("STATIC_OK") && f[4].equals(f[1]) && f[5].equals("1")
                && Long.parseLong(f[7]) <= Long.parseLong(f[6])), "Incomplete benchmark candidates");
        require(constrained.stream().anyMatch(f -> f[0].equals("congested") && f[1].equals("64")
                && f[3].equals("BUDGET_EXHAUSTED") && f[5].equals("0") && f[7].equals("10000")), "Small budget not exercised");
        var stats = new ArrayList<Scale>();
        for (int n : new int[]{16, 64, 256, 512, 1024}) {
            for (String scenario : List.of("parallel", "weave", "congested")) {
                var matching = all.stream().filter(f -> f[0].equals(scenario) && Integer.parseInt(f[1]) == n).toList();
                require(matching.size() == 3 && matching.stream().map(f -> f[2]).distinct().count() == 3, "Need three measurements " + scenario + " " + n);
                var times = matching.stream().mapToDouble(f -> Long.parseLong(f[21]) / 1e6).sorted().toArray();
                long high = matching.stream().mapToLong(f -> Long.parseLong(f[23])).max().orElseThrow();
                var f = matching.getFirst();
                int work = Integer.parseInt(f[7]), ripups = Integer.parseInt(f[11]), crossings = Integer.parseInt(f[17]);
                require(scenario.equals("parallel") || crossings >= n * n / 4, "Missing 3D crossings");
                require(!scenario.equals("congested") || ripups > 0, "Missing rip-up");
                stats.add(new Scale(scenario, n, Integer.parseInt(f[13]), crossings, work, ripups,
                        times[1], times[0], times[2], high));
            }
        }
        return Map.of("measured", all.size(), "controlChecks", checks.size(), "stats", stats);
    }
}
