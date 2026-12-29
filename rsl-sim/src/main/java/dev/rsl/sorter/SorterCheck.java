package dev.rsl.sorter;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.farm.BatchLedger;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Offline, independent evaluation of the two terminal inventories and all intermediate stocks. */
public final class SorterCheck {
    private SorterCheck() {}
    private static final String BALL = "minecraft:slime_ball", STICK = "minecraft:stick";
    private static final Map<String,Integer> INPUT = Map.of(BALL,13, "minecraft:dirt",5, "minecraft:cobblestone",7);
    private static final List<String> CONTAINERS = List.of("feed","conveyor","filter","gate","drain","sorted","bypass");
    private static Map<String,Integer> items(JsonObject object) {
        var result = new TreeMap<String,Integer>();
        object.entrySet().forEach(e -> result.put(e.getKey(), e.getValue().getAsInt()));
        return result;
    }
    private static Map<String,Integer> total(JsonObject inventories) {
        var result = new TreeMap<String,Integer>();
        for (String container : CONTAINERS)
            items(inventories.getAsJsonObject(container)).forEach((id,count) -> result.merge(id,count,Integer::sum));
        return result;
    }

    public static JsonObject verify(Path trace) throws IOException {
        var data = Json.read(trace);
        int window = data.get("windowGt").getAsInt();
        var failures = new ArrayList<String>();
        var issued = new TreeMap<String,Integer>();
        int seq = 0;
        for (var entry : data.getAsJsonArray("events")) {
            var event = entry.getAsJsonObject();
            if (event.get("seq").getAsInt() != ++seq) throw new IOException("Missing observation at " + seq);
            if ("feed".equals(event.get("kind").getAsString()))
                issued.merge(event.get("id").getAsString(),event.get("count").getAsInt(),Integer::sum);
        }
        if (!INPUT.equals(issued)) throw new IOException("Test stimulus does not match the declared input");
        var initial = data.getAsJsonObject("initial");
        if (!initial.equals(data.get("baseline")) || !total(initial).equals(Map.of(BALL,41, STICK,4)))
            failures.add("The preloaded filter changed before the test");
        var expected = total(initial);
        issued.forEach((id,amount) -> expected.merge(id,amount,Integer::sum));
        var ledgers = new TreeMap<String,BatchLedger>();
        issued.forEach((id,amount) -> {
            var ledger = new BatchLedger(total(initial).getOrDefault(id,0));
            ledger.issue(id,0,window,amount);
            ledgers.put(id,ledger);
        });
        var rows = data.getAsJsonArray("samples");
        if (rows.size() != window + 1) throw new IOException("Incomplete sorter trace");
        var peaks = new TreeMap<String,Integer>();
        var strengths = new TreeSet<Integer>();
        var first = new TreeMap<String,Integer>();
        int enabledTicks = 0;
        for (int t = 0; t <= window; t++) {
            var row = rows.get(t).getAsJsonObject();
            if (row.get("gt").getAsInt()!=t) throw new IOException("Missing sample for tick " + t);
            if (row.get("enabled").getAsBoolean()) enabledTicks++;
            strengths.add(row.get("strength").getAsInt());
            JsonObject inv = row.getAsJsonObject("inventory");
            if (!expected.equals(total(inv))) failures.add("Item conservation at " + t);
            if (t == 0 && !items(inv.getAsJsonObject("feed")).equals(INPUT)) failures.add("Wrong initial feed");
            for (String name : CONTAINERS) {
                var map = items(inv.getAsJsonObject(name));
                int tick = t;
                map.forEach((id,count) -> {
                    peaks.merge(name+"/"+id,count,Math::max);
                    first.putIfAbsent(name+"/"+id,tick);
                });
            }
            for (var entry : ledgers.entrySet()) {
                String id = entry.getKey(), end = BALL.equals(id) ? "sorted" : "bypass";
                int delivered = items(inv.getAsJsonObject(end)).getOrDefault(id,0);
                entry.getValue().observe(t,delivered);
            }
        }
        var last = rows.get(window).getAsJsonObject().getAsJsonObject("inventory");
        if (!items(last.getAsJsonObject("sorted")).equals(Map.of(BALL,13))) failures.add("Incorrect sorted output");
        if (!items(last.getAsJsonObject("bypass")).equals(Map.of("minecraft:dirt",5,"minecraft:cobblestone",7)))
            failures.add("Incorrect bypass output");
        if (!data.get("filterSlots").equals(data.get("finalFilterSlots"))) failures.add("Filter slots not restored");
        if (enabledTicks == 0 || !strengths.containsAll(Set.of(2,3))) failures.add("Filter never crossed its switching threshold");
        var provenance = new TreeMap<String,Object>();
        ledgers.forEach((id,ledger) -> provenance.put(id,ledger.receipts()));
        return Json.obj("status",failures.isEmpty() ? "PASS" : "FAIL","failures",failures,
                "candidateId",data.get("candidateId"),"designId",data.get("designId"),"profileId",data.get("profileId"),
                "runId",data.get("runId"),"input",issued,"samples",rows.size(),"windowGt",window,
                "sorted",last.get("sorted"),"bypass",last.get("bypass"),"filter",last.get("filter"),
                "gateEnabledGt",enabledTicks,"measuredStrengths",strengths,"firstSeenGt",first,"peakStocks",peaks,
                "sourceBounds",provenance);
    }

    public static void main(String[] args) throws IOException {
        Path trace = Path.of(args[0]);
        var report = verify(trace);
        Json.write(trace.resolveSibling("sorter-check.json"),report);
        System.out.println(Json.PRETTY.toJson(report));
        if (!"PASS".equals(report.get("status").getAsString())) throw new IOException("Sorter acceptance failed");
    }
}
