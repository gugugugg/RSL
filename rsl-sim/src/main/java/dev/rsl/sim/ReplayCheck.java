package dev.rsl.sim;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.rsl.sim.Evidence.*;

final class ReplayCheck {
    private record Run(String name, JsonObject info, List<String> states, List<String> events) {
        static Run load(Path root, String name) throws IOException {
            Path d = root.resolve(name);
            var run = new Run(name, json(d.resolve("measurement.json")), rows(d.resolve("states.tsv")), rows(d.resolve("events.rsev")));
            require(text(run.info, "mode").equals(name), "Unexpected measurement " + name);
            int first = number(run.info, "startedAt");
            int seq = number(run.info, "initialEventCursor");
            require(run.states.size() == (41 - first) * 2, name + " missing boundary samples");
            require(run.events.size() + seq == number(run.info, "lastEvent"), name + " missing event");
            for (int i = 0; i < run.events.size(); i++) {
                require(run.events.get(i).startsWith((i + seq + 1) + "\t"), name + " event sequence at " + i);
            }
            for (int i = 0; i < run.states.size(); i++) {
                require(run.states.get(i).startsWith((first + i / 2) + (i % 2 == 0 ? "\tpre\t" : "\tpost\t")),
                        name + " invalid phase at " + i);
            }
            return run;
        }

        List<String> afterCut() { return states.subList(4, states.size()); }
        List<String> eventsAfterCut() { return events.subList(4, events.size()); }

        void checkSnapshotStart() {
            require(text(info, "source").equals("snapshot") && text(info, "parentRunId").equals("baseline")
                    && number(info, "startedAt") == 2 && number(info, "initialEventCursor") == 4
                    && number(info, "initialScriptCursor") == 1, name + " did not start from the snapshot");
        }
    }

    static Map<String, Object> verify(Path root) throws IOException {
        var a = Run.load(root, "baseline");
        var off = Run.load(root, "probe-off");
        var restored = Run.load(root, "resume");
        var branch = Run.load(root, "branch");
        var fresh = Run.load(root, "branch-origin");
        var missing = Run.load(root, "missing");
        var swapped = Run.load(root, "swap");
        var coverage = json(root.resolve("baseline/coverage.json"));
        require(Files.size(root.resolve("baseline/boundary.rssp")) > 0 && coverage.getAsJsonArray("pending").size() == 2
                && text(coverage, "boundary").equals("pre(2)"), "Invalid snapshot coverage");
        require(number(a.info, "startedAt") == 0 && a.states.size() == 82 && a.events.size() == 28, "Incomplete baseline");
        require(off.states.equals(a.states) && off.events.isEmpty() && !flag(off.info, "subscribed"), "Observer changed boundaries");
        verifyWave(a, false);
        verifyWave(fresh, true);
        var outputEdges = a.events.stream().filter(row -> row.contains("\tpower\t") && row.split("\t")[5].equals("5")).toList();
        require(outputEdges.equals(List.of("11\t8\ttick\tpower\tA\t5\t0\t15", "14\t10\ttick\tpower\tB\t5\t0\t15",
                "25\t28\ttick\tpower\tA\t5\t15\t0", "28\t30\ttick\tpower\tB\t5\t15\t0")), "Unexpected intra-tick edges");

        restored.checkSnapshotStart();
        require(restored.states.equals(a.afterCut()), "L3 state divergence at row " + firstDifference(a.afterCut(), restored.states));
        require(restored.events.equals(a.eventsAfterCut()), "L3 event divergence at row " + firstDifference(a.eventsAfterCut(), restored.events));
        branch.checkSnapshotStart();
        require(branch.states.equals(fresh.afterCut()) && branch.events.equals(fresh.eventsAfterCut()), "Branch differs from independent run");
        require(firstDifference(branch.states, restored.states) == 1, "Input must change at post(2)");
        int outputDifference = -1;
        for (int i = 0; i < branch.states.size(); i++) {
            String[] b = branch.states.get(i).split("\t"), r = restored.states.get(i).split("\t");
            for (int col = 0; col < b.length; col++) {
                if (col == 3 || col == 5 || col == 7 || col == 9) continue;
                require(b[col].equals(r[col]), "Unrelated branch change in column " + col);
            }
            if (outputDifference == -1 && !b[5].equals(r[5])) outputDifference = Integer.parseInt(b[0]);
        }
        require(outputDifference == 16, "Branch output divergence at " + outputDifference);
        require(text(missing.info, "source").equals("L2-restart") && text(missing.info, "missing").equals("blockTicks")
                && missing.states.equals(a.states) && missing.events.equals(a.events), "L2 replay did not reproduce baseline");

        swapped.checkSnapshotStart();
        int mismatch = firstDifference(restored.events, swapped.events);
        require(swapped.states.equals(restored.states) && mismatch == 0 && swapped.events.getFirst().startsWith("5\t4\ttick\tdispatch\tB\t")
                && restored.events.getFirst().startsWith("5\t4\ttick\tdispatch\tA\t"), "Order control did not detect divergence");
        return Map.of(
                "resume", Map.of("level", "L3", "interval", "pre(2)..post(40)", "identicalSamples", restored.states.size(),
                        "identicalOrderedEvents", restored.events.size()),
                "probeOff", Map.of("identicalSamples", off.states.size(), "riseGt", List.of(8, 10), "fallGt", List.of(28, 30)),
                "branch", Map.of("input", "B off at post(2)", "fallGt", outputDifference,
                        "matchesIndependentRun", true, "identicalEventsToBranchOrigin", branch.events.size()),
                "missing", Map.of("level", "L2", "missing", "blockTicks", "samples", missing.states.size(), "events", missing.events.size()),
                "swapped", Map.of("continuation", "REJECTED", "identicalSamples", swapped.states.size(), "reference", restored.events.get(mismatch),
                        "actual", swapped.events.get(mismatch)));
    }

    private static int firstDifference(List<String> left, List<String> right) {
        int n = Math.min(left.size(), right.size());
        for (int i = 0; i < n; i++) if (!left.get(i).equals(right.get(i))) return i;
        return left.size() == right.size() ? -1 : n;
    }

    private static void verifyWave(Run run, boolean early) {
        double lastX = Double.NEGATIVE_INFINITY;
        for (String row : run.states) {
            String[] s = row.split("\t");
            int t = Integer.parseInt(s[0]);
            int action = t - (s[1].equals("pre") ? 1 : 0);
            require(s[2].equals(action >= 0 && action < 20 ? "15" : "0") &&
                    s[3].equals(action >= 0 && action < (early ? 2 : 20) ? "15" : "0"), "Input mismatch " + row);
            require(s[4].equals(t >= 8 && t < 28 ? "15" : "0") && s[5].equals(t >= 10 && t < (early ? 16 : 30) ? "15" : "0"),
                    "Output mismatch " + row);
            int delivered = (t + 7) / 8;
            require(Integer.parseInt(s[20]) == delivered && Integer.parseInt(s[19]) == (action < 0 ? 0 : 8 - delivered), "Inventory " + row);
            require(Integer.parseInt(s[21]) == (t == 0 ? 0 : 8 - (t - 1) % 8), "Hopper cooldown " + row);
            double x = Double.parseDouble(s[13]);
            require(Integer.parseInt(s[11]) == t && s[12].equals("3") && (s[1].equals("pre") ? x > lastX : x == lastX), "Item motion " + row);
            lastX = x;
        }
    }
}
