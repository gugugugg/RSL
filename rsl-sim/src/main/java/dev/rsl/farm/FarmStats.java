package dev.rsl.farm;

import com.google.gson.JsonObject;
import java.util.*;

import static dev.rsl.core.Json.obj;

final class FarmStats {
    private record Scenario(String profile, String arm, long levelSeed, int x, int z, int window) {}
    private record Group(Scenario scenario, String candidate, List<Double> afk) {}
    private record Round(long trialSeed, String run, double low, double high) {}
    private FarmStats() {}

    /** A05 checks path coverage. It never imposes a yield threshold on a measurement-only run. */
    static JsonObject coverage(List<JsonObject> trials, JsonObject statistics) {
        var failures = new ArrayList<String>();
        var missing = new LinkedHashSet<>(List.of("farm","farm-zero","farm-leak","farm-natural","farm-empty",
                "matched client arms","paired measurements"));
        var arms = new HashMap<String,Set<String>>();
        var candidates = new HashSet<String>();
        for (var trial : trials) {
            String mode = trial.get("mode").getAsString();
            String run = trial.get("runId").getAsString();
            candidates.add(trial.get("candidateId").getAsString());
            if (!trial.get("source").getAsString().equals("RSL")) missing.add("compiled input required");
            if (!trial.has("sources")) {
                missing.add(run + " missing raw evidence");
                continue;
            }
            var sources = trial.getAsJsonObject("sources");
            String status = trial.has("status") ? trial.get("status").getAsString() : "";
            var reasons = trial.getAsJsonArray("missing");
            var errors = trial.getAsJsonArray("failures");
            boolean complete = trial.get("evidence").getAsString().equals("COMPLETE");
            switch (mode) {
                case "farm" -> {
                    if (status.equals("PASS")) missing.remove(mode);
                    else if (status.equals("FAIL")) failures.add("Reference farm failed: " + run);
                }
                case "farm-leak" -> {
                    if (status.equals("FAIL") && errors.size()==1 && errors.get(0).getAsString().startsWith("Actual drops")
                            && sources.get("generated").getAsInt()>0) missing.remove(mode);
                    else if (status.equals("PASS")) failures.add("Undetected missed deliveries: " + run);
                }
                case "farm-zero" -> {
                    if (status.equals("INCONCLUSIVE") && reasons.size()==1
                            && reasons.get(0).getAsString().equals("No actual slime-ball drops")) missing.remove(mode);
                    else failures.add("Zero drops must leave collection uncovered: " + run);
                }
                case "farm-real","farm-virtual","farm-loaded" -> {
                    String pair = trial.get("levelSeed")+" "+trial.get("trialSeed")+" "+trial.get("candidateId")
                            +" "+trial.get("afk")+" "+trial.get("window");
                    if (complete) arms.computeIfAbsent(pair,k -> new HashSet<>()).add(mode);
                }
                case "farm-natural","farm-empty" -> {
                    if (complete) missing.remove(mode);
                }
            }
            if (!complete && !mode.equals("farm-zero") && !mode.equals("farm-leak")) missing.add(run+" "+mode);
        }
        if (!arms.isEmpty() && arms.values().stream().allMatch(set -> set.size()==3)) missing.remove("matched client arms");
        for (var e : statistics.getAsJsonArray("paired")) {
            var pair=e.getAsJsonObject();
            var from=pair.getAsJsonObject("from");
            if (from.getAsJsonObject("scenario").get("arm").getAsString().equals("farm-natural")
                    && pair.getAsJsonArray("deltas").size()>=2) missing.remove("paired measurements");
        }
        if (candidates.size()!=1) missing.add("same physical farm required for the controlled comparison");
        return obj("status",!failures.isEmpty()?"FAIL":missing.isEmpty()?"PASS":"INCONCLUSIVE",
                "missing",missing,"failures",failures);
    }

    static JsonObject summarize(List<JsonObject> trials) {
        var groups = new LinkedHashMap<Group,Map<Long,Round>>();
        var excluded = new ArrayList<String>();
        for (var t : trials) {
            if (!t.get("measurementOnly").getAsBoolean()) continue;
            String run=t.get("runId").getAsString();
            if (!t.get("evidence").getAsString().equals("COMPLETE")) {
                excluded.add(run);
                continue;
            }
            var scene = new Scenario(t.get("profileId").getAsString(),t.get("mode").getAsString(),
                    t.get("levelSeed").getAsLong(),t.get("chunkX").getAsInt(),t.get("chunkZ").getAsInt(),
                    t.get("window").getAsInt());
            var station = t.getAsJsonArray("afk").asList().stream().map(e -> e.getAsDouble()).toList();
            var group = new Group(scene,t.get("candidateId").getAsString(),station);
            var rates = t.getAsJsonObject("perGameHour");
            long seed=t.get("trialSeed").getAsLong();
            var round = new Round(seed,run,rates.get("minimum").getAsDouble(),rates.get("maximum").getAsDouble());
            if (groups.computeIfAbsent(group,key->new TreeMap<>()).putIfAbsent(seed,round)!=null) excluded.add(run);
        }
        var distributions = new ArrayList<JsonObject>();
        var paired = new ArrayList<JsonObject>();
        var keys = List.copyOf(groups.keySet());
        for (int i=0;i<keys.size();i++) {
            var left = keys.get(i);
            var values = groups.get(left);
            distributions.add(obj("group",left,"rounds",values.values(),"distribution",distribution(values.values())));
            for (int j=i+1;j<keys.size();j++) {
                var right = keys.get(j);
                if (!left.scenario.equals(right.scenario)) continue;
                var deltas = new ArrayList<Round>();
                for (var a : values.values()) {
                    var b = groups.get(right).get(a.trialSeed);
                    if (b!=null) deltas.add(new Round(a.trialSeed,b.run+" minus "+a.run,b.low-a.high,b.high-a.low));
                }
                if (!deltas.isEmpty()) paired.add(obj("from",left,"to",right,"deltas",deltas,"distribution",distribution(deltas)));
            }
        }
        return obj("unit","items per 72000gt","samples",distributions,"paired",paired,"excluded",excluded);
    }

    private static JsonObject distribution(Collection<Round> records) {
        double[] low=records.stream().mapToDouble(Round::low).sorted().toArray();
        double[] high=records.stream().mapToDouble(Round::high).sorted().toArray();
        return obj("n",low.length,"zeroRounds",records.stream().filter(r->r.high==0).count(),
                "lowerEndpoints",stats(low),"upperEndpoints",stats(high));
    }

    private static JsonObject stats(double[] values) {
        double mean=Arrays.stream(values).average().orElseThrow();
        double variance=Arrays.stream(values).map(v->(v-mean)*(v-mean)).average().orElseThrow();
        return obj("mean",mean,"minimum",values[0],"median",values[(values.length-1)/2],
                "p90",values[(int)Math.ceil(values.length*0.9)-1],"maximum",values[values.length-1],
                "populationStdDev",Math.sqrt(variance));
    }
}
