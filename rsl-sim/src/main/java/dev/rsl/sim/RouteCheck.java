package dev.rsl.sim;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static dev.rsl.sim.Evidence.*;

/** Re-evaluates the port observations from raw waves, separately from the in-game assertions. */
public final class RouteCheck {
    private RouteCheck() {}

    /** Verify a job with an arbitrary run ID, using only the frozen experiment, final blocks and observed waves. */
    public static JsonObject verifyRun(Path dir,Path fixture,Scenario spec) throws IOException {
        require(crossbar(spec,2) && spec.dependencies().has("contractFormat"),
                "A frozen RouteLab specification is required. Read earlier runs with RouteCheck.readHistory");
        spec.validateContract();
        return inspect(dir,fixture,spec,false);
    }

    /** Existing v1 RouteLab archives predate the generated input policy. They never authorize new work. */
    public static JsonObject readHistory(Path dir,Path fixture,Scenario spec) throws IOException {
        require(crossbar(spec,1) && !spec.dependencies().has("contractFormat") &&
                !spec.dependencies().has("inputPolicy"),"Expected a historical RouteLab v1 recording");
        var review=inspect(dir,fixture,spec,true);
        review.addProperty("scope","history-only");
        review.addProperty("routeVersion",1);
        return review;
    }

    private static boolean crossbar(Scenario spec,int version) {
        var deps=spec.dependencies();
        return "RouteLab".equals(spec.environment()) && deps!=null && deps.has("version") &&
                deps.get("version").getAsInt()==version && deps.has("appliesTo") &&
                "std.Crossbar".equals(deps.get("appliesTo").getAsString());
    }
    private static JsonObject inspect(Path dir,Path fixture,Scenario spec,boolean historical) throws IOException {
        var info=json(dir.resolve("summary.json"));
        String run=text(info,"runId");
        if(!historical || info.has("specId"))require(spec.specId().equals(text(info,"specId")),"Different frozen route specification");
        require(spec.equals(Json.read(fixture.resolve("spec.json"),Scenario.class)),"Modified route specification");
        var nets=new ArrayList<String>();
        for(var line:rows(fixture.resolve("ports.tsv")))nets.add(line.split("\t")[0]);
        var wires=new HashSet<String>();
        for(var line:rows(fixture.resolve("blocks.tsv"))) {
            var f=line.split("\t");
            if("redstone_wire".equals(f[3]))wires.add(f[6]+"/"+f[0]+"/"+f[1]+"/"+f[2]);
        }
        var contracts=new HashMap<String,String[]>();
        var failures=new HashSet<String>();
        var failedTrials=new HashSet<String>();
        for(var line:rows(dir.resolve("assertions.tsv"))) {
            var a=line.split("\t",-1);
            require(a.length==17 && a[0].equals(run),"Foreign route assertion");
            String key=a[1]+"/"+a[2]+"/"+a[3];
            require(contracts.putIfAbsent(key,a)==null,"Duplicate route assertion "+key);
        }
        long records=0,wireRecords=0,game=info.get("startGameTime").getAsLong();
        try(var waves=Files.newBufferedReader(dir.resolve("waveform.tsv"))) {
            require(waves.readLine()!=null,"Missing route waveform");
            for(var test:spec.trials()) {
                game+=test.warmup();
                var levels=new HashMap<String,Integer>();
                var deadlines=new HashMap<String,Integer>();
                boolean inject=false,carry=false;
                for(var action:test.actions())if(action.kind().equals("disturb")) {
                    inject=true;
                    carry=action.data().get("carry").getAsBoolean();
                }
                for(var check:test.checks()) {
                    var e=check.expression();
                    String pin=text(e,"input");
                    String net=pin.substring(0,pin.length()-2);
                    require((net+"out").equals(text(e,"output")),"Mismatched receiver "+net);
                    levels.put(net,number(e,"inputStrength"));
                    deadlines.put(net,number(e,"riseGt"));
                }
                require(levels.keySet().equals(new HashSet<>(nets)),"Changed terminal set");
                for(int gt=0;gt<=test.duration();gt++)for(String phase:List.of("pre","post")) {
                    boolean baseline=gt==0 && phase.equals("pre");
                    for(String net:nets) {
                        String key=test.id()+"/"+net;
                        var line=waves.readLine();
                        require(line!=null,"Truncated route wave "+key);
                        var f=line.split("\t",-1);
                        require(f.length==11 && f[0].equals(run) && key.equals(f[1]+"/"+f[2]+"/"+f[6]) &&
                                Long.parseLong(f[3])==game+gt && Integer.parseInt(f[4])==gt && phase.equals(f[5]),"Route event order "+line);
                        boolean active=levels.get(net)>0 && !baseline;
                        require(Boolean.toString(active).equals(f[7]) && Boolean.toString(inject && (!baseline || carry)).equals(f[10]),
                                "Unexpected driver or disturbance "+line);
                        if(Integer.parseInt(f[8])!=(active?levels.get(net):0) ||
                                (Integer.parseInt(f[9])>0)!=(active && gt>=deadlines.get(net)))failures.add(key);
                        records++;
                    }
                }
                game+=test.duration();
            }
            require(waves.readLine()==null,"Trailing route wave records");
        }
        try(var wave=Files.newBufferedReader(dir.resolve("interference-wave.tsv"))) {
            require(wave.readLine()!=null,"Missing wire waveform");
            String line;
            while((line=wave.readLine())!=null) {
                var f=line.split("\t",-1);
                require(f.length==11 && run.equals(f[0]) && wires.contains(f[6]+"/"+f[7]+"/"+f[8]+"/"+f[9]),
                        "Unmapped wire reading "+line);
                String key=f[1]+"/"+f[2]+"/"+f[6];
                require(contracts.containsKey(key),"Unscheduled wire reading "+key);
                if(Integer.parseInt(f[10])>0)failures.add(key);
                wireRecords++;
            }
        }
        for(var test:spec.trials())for(String net:nets) {
            String key=test.id()+"/"+net;
            var assertion=contracts.remove(key);
            require(assertion!=null && (failures.contains(key)?"FAIL":"PASS").equals(assertion[15]),
                    "Raw waveform and verdict disagree "+key);
            if(failures.contains(key))failedTrials.add(test.id());
        }
        require(contracts.isEmpty() && failures.size()==number(info,"failedAssertions") && failedTrials.size()==number(info,"failedCases") &&
                (failures.isEmpty()?"PASS":"FAIL").equals(text(info,"result")) && game==info.get("endGameTime").getAsLong(),
                "Route summary disagrees with raw observations");
        return Json.obj("runId",run,"specId",spec.specId(),"portSamples",records,"wireSamples",wireRecords,
                "assertions",nets.size()*spec.trials().size(),"failedAssertions",failures.size(),"result",text(info,"result"));
    }
    private record Trial(String fixture, int nets, int cases, int delayGt, int assertions, int failed, int observedTicks,
                         int blockCount, int sampledRows, String pattern) {}

    static Map<String, Object> verify(Path root) throws IOException {
        var small = trial(root, "crossing", 2, 2);
        var original = trial(root, "array16", 16, 4);
        var repaired = trial(root, "array16-repaired", 16, 4);
        var alternate = trial(root, "alternate16", 16, 4);
        var secondRepair = trial(root, "alternate16-repaired", 16, 4);
        var medium = trial(root, "array64", 64, 14);
        var large = trial(root, "array256", 256, 50);
        require(Files.mismatch(root.resolve("fixtures/array16/blocks.tsv"), root.resolve("fixtures/alternate16/blocks.tsv")) == -1,
                "The second interference trial must reuse the unmodified candidate");
        var primary = repair(root, "array16", "X0", 10);
        var heldOut = repair(root, "alternate16", "X4", 22);
        var check = rows(root.resolve("benchmark/repair-check.tsv")).getFirst().split("\t");
        require(check[1].equals(primary.get("repairedId")) && Integer.parseInt(check[4]) == (int) primary.get("changedCells")
                && check[6].equals("true"), "Independent physical verification failed");
        return Map.of("result", "PASS", "trials", List.of(small, original, repaired, alternate, secondRepair, medium, large),
                "repairs", List.of(primary, heldOut));
    }

    private static Map<String, Object> repair(Path root, String name, String net, int z) throws IOException {
        var before = json(root.resolve(name + "/summary.json"));
        var after = json(root.resolve(name + "-repaired/summary.json"));
        var parent = root.resolve("fixtures").resolve(name);
        var child = root.resolve("fixtures").resolve(name + "-repaired");
        for (String file : List.of("ports.tsv", "interference.tsv", "sweep.tsv")) {
            require(Files.mismatch(parent.resolve(file), child.resolve(file)) == -1, "Changed " + file);
        }
        require(text(after, "parentId").equals(text(before, "candidateId"))
                && text(after, "triggerRunId").equals(text(before, "runId"))
                && number(after, "priorWork") > number(before, "workAfterSimulation")
                && number(before, "workLimit") == number(after, "workLimit"), "Lost feedback ancestry or budget");
        var feedback = root.resolve(name).resolve("feedback.tsv");
        String expected = name + "\t" + net + "\t5\t1\t" + z + "\t5\t1\t" + (z - 1) + "\t" + text(before, "candidateId");
        require(rows(feedback).equals(List.of(expected))
                && Files.mismatch(child.resolve("feedback.tsv"), feedback) == -1, "No native feedback");
        var edits = rows(child.resolve("changes.tsv"));
        require(!edits.isEmpty() && edits.stream().allMatch(r -> r.endsWith("\t" + net)), "Repair escaped " + net);
        var oldCells = cells(parent);
        var newCells = cells(child);
        var changed = new HashSet<>(oldCells.keySet());
        changed.addAll(newCells.keySet());
        changed.removeIf(key -> java.util.Objects.equals(oldCells.get(key), newCells.get(key)));
        var reported = new HashSet<String>();
        for (var edit : edits) {
            String[] f = edit.split("\t");
            reported.add(f[0] + "\t" + f[1] + "\t" + f[2]);
        }
        require(changed.equals(reported) && changed.size() == edits.size(), "Unreported change " + name);
        for (String key : changed) {
            String movable = "\t" + net + "\t0";
            require((!oldCells.containsKey(key) || oldCells.get(key).endsWith(movable))
                    && (!newCells.containsKey(key) || newCells.get(key).endsWith(movable)), "Changed a fixed or unrelated cell " + key);
        }
        String fault = "5\t1\t" + z;
        require(oldCells.get(fault).startsWith("redstone_wire\t") && !newCells.containsKey(fault), "Contact was not removed");
        return Map.of("changedCells", edits.size(), "jointWork", number(after, "workAfterSimulation"),
                "feedbackNet", net, "repairedId", text(after, "candidateId"));
    }

    private static Map<String, String> cells(Path fixture) throws IOException {
        var result = new HashMap<String, String>();
        for (String line : rows(fixture.resolve("blocks.tsv"))) {
            String[] f = line.split("\t", 4);
            String pos = f[0] + "\t" + f[1] + "\t" + f[2];
            require(result.put(pos, f[3]) == null, "Duplicate placement at " + pos);
        }
        return result;
    }

    private static Trial trial(Path root, String name, int n, int delay) throws IOException {
        var dir = root.resolve(name);
        var fixture = root.resolve("fixtures").resolve(name);
        var info = json(dir.resolve("summary.json"));
        var desc = rows(fixture.resolve("candidate.tsv")).getFirst().split("\t");
        var nets = new ArrayList<String>();
        for (var line : rows(fixture.resolve("ports.tsv"))) {
            var row = line.split("\t");
            require(Integer.parseInt(row[10]) == delay, "Changed deadline " + line);
            nets.add(row[0]);
        }
        require(nets.size() == n && new HashSet<>(nets).size() == n && desc[0].equals(text(info, "candidateId"))
                && desc[9].equals("STATIC_OK") && Integer.parseInt(desc[8]) == number(info, "blocks"), "Candidate mismatch " + name);
        int width = n / 2;
        require(Integer.parseInt(desc[6]) >= width * width && Integer.parseInt(desc[7]) > 0, "Missing crossings " + name);
        boolean negative = name.equals("array16") || name.equals("alternate16");
        String expectedFault = name.equals("alternate16") ? "X4" : "X0";
        int windows = n == 256 ? 18 : n + 2;
        int cases = windows * (n == 16 ? 2 : 1);
        int expectedFailures = negative ? 18 : 0;
        require(text(info, "result").equals(negative ? "FAIL" : "PASS") && number(info, "caseCount") == cases
                && number(info, "failedCases") == expectedFailures && number(info, "failedAssertions") == expectedFailures
                && number(info, "assertions") == n * cases, "Incorrect trial result " + name);
        int window = delay + 4;
        int duration = 2 * window * cases;
        require(number(info, "simulationTicks") == duration && number(info, "priorWork") == Integer.parseInt(desc[5])
                && number(info, "priorWork") + duration == number(info, "workAfterSimulation")
                && number(info, "workAfterSimulation") <= number(info, "workLimit"), "Unaccounted ticks " + name);
        var failed = new HashSet<String>();
        var observations = rows(dir.resolve("assertions.tsv"));
        require(observations.size() == n * cases, "Incomplete assertion table " + name);
        for (var line : observations) {
            String[] f = line.split("\t");
            if (f[15].equals("PASS")) continue;
            require(f[15].equals("FAIL") && f[1].equals("interference") && f[3].equals(expectedFault), "Unexpected rejected lane " + line);
            failed.add(f[2]);
        }
        require(failed.size() == expectedFailures, "Not all failures identified " + name);
        var measuredFailures = new HashSet<String>();
        int samples = 0;
        try (var in = Files.newBufferedReader(dir.resolve("waveform.tsv"))) {
            in.readLine();
            for (int i = 0; i < cases; i++) {
                int which = i % windows;
                boolean disturbed = i >= windows;
                String scene = disturbed ? "interference" : "clean";
                String pattern = switch (which) {
                    case 0 -> "all-low";
                    case 1 -> "all-high";
                    default -> n == 256 ? "bit-" + (which - 2) / 2 + "-" + which % 2 : "only-" + nets.get(which - 2);
                };
                int t0 = number(info, "startGameTime") + (1 + i * 2) * window;
                for (int gt = 0; gt <= window; gt++) {
                    for (var phase : List.of("pre", "post")) {
                        boolean baseline = gt == 0 && phase.equals("pre");
                        for (int k = 0; k < n; k++) {
                            String line = in.readLine();
                            require(line != null, "Truncated waveform " + name);
                            String[] f = line.split("\t");
                            boolean high = which == 1 || (which >= 2 && (n == 256
                                    ? ((k >> ((which - 2) / 2)) & 1) == which % 2 : k == which - 2));
                            boolean drive = high && !baseline;
                            boolean externalPower = disturbed && !(which == 0 && baseline);
                            require(f[0].equals(name) && f[1].equals(scene) && f[2].equals(pattern)
                                    && Integer.parseInt(f[3]) == t0 + gt && Integer.parseInt(f[4]) == gt && f[5].equals(phase)
                                    && f[6].equals(nets.get(k)) && Boolean.parseBoolean(f[7]) == drive
                                    && Boolean.parseBoolean(f[10]) == externalPower, "Scene mismatch " + line);
                            if (Integer.parseInt(f[8]) != (drive ? 15 : 0) || (Integer.parseInt(f[9]) > 0) != (high && gt >= delay)) {
                                require(negative && disturbed && f[6].equals(expectedFault), "Unexpected raw wave " + line);
                                measuredFailures.add(pattern);
                            }
                            samples++;
                        }
                    }
                }
            }
            require(in.readLine() == null, "Excess waveform data " + name);
        }
        require(measuredFailures.equals(failed), "Port wave and assertions disagree " + name);
        return new Trial(name, n, cases, delay, cases * n, expectedFailures, duration, number(info, "blocks"),
                samples, text(info, "pattern"));
    }
}
