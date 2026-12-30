package dev.rsl.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.space.PortOffset;
import java.util.*;

/** Acceptance retains the caller and the promised interface across implementation choices. */
public final class Obligations {
    private Obligations() {}

    private static String text(JsonObject row, String key) {
        return row.has(key) && !row.get(key).isJsonNull() ? row.get(key).getAsString() : "";
    }

    private static JsonObject select(JsonObject row, String... keys) {
        var selected = new JsonObject();
        for (String key : keys) if (row.has(key)) selected.add(key, row.get(key).deepCopy());
        return selected;
    }

    private static boolean fixed(JsonObject row) {
        return row.has("contactFixed") && row.get("contactFixed").getAsBoolean();
    }

    private static void detachContacts(JsonObject row) {
        row.remove("sourceContact");
        row.remove("destinationContact");
        row.remove("requestKeyContact");
        row.remove("responseKeyContact");
        row.remove("measuredValue");
        if(PortOffset.isOffset(row))row.remove("installedAxis");
    }

    /** Internal wire losses belong to the chosen receiver. The caller's explicit threshold is stable. */
    private static void detachReceiver(JsonObject row) {
        if (!"connection".equals(text(row,"operation")) || !row.has("protocol")) return;
        var protocol = row.getAsJsonObject("protocol");
        if (protocol.has("declaredMinimumPower"))
            protocol.add("minimumPower",protocol.remove("declaredMinimumPower"));
    }

    public static JsonArray freeze(JsonArray checks) {
        var result = new JsonArray();
        if (checks == null) return result;
        for (var item : checks) {
            var check = item.getAsJsonObject();
            String scope = check.get("scope").getAsString();
            if (scope.equals("IMPLEMENTATION") && !(check.has("requiredByAcceptance")
                    && check.get("requiredByAcceptance").getAsBoolean())) continue;
            var saved = check.deepCopy();
            if (!scope.equals("ACCEPTANCE")) {
                saved.addProperty("originalScope", scope);
                saved.addProperty("scope", "ACCEPTANCE");
                saved.add("originId", check.get("id"));
                saved.addProperty("id", "acceptance/" + check.get("id").getAsString());
            }
            // Keep fixed contacts in their declaring frame. All resolved world coordinates belong to a run.
            for (String key : List.of("worldPos","worldFace","candidateCheckId","basis","trials","receiverProof","layoutStatus",
                    "installationProof","initialState"))
                saved.remove(key);
            detachContacts(saved);
            detachReceiver(saved);
            if (saved.has("measurements")) for (var itemValue : saved.getAsJsonArray("measurements"))
                detachContacts(itemValue.getAsJsonObject());
            if ("port".equals(text(saved,"operation")) && !fixed(saved)) {
                for (String key : List.of("pos","face","owner")) saved.remove(key);
            }
            if ("placement".equals(text(saved,"operation")) && !"fixed".equals(text(saved,"mode")))
                saved.remove("transform");
            if ("environment".equals(text(saved,"operation"))) saved.remove("regions");
            if (!saved.has("originalStatus") && saved.has("status")) saved.add("originalStatus", saved.get("status"));
            saved.addProperty("status", "UNKNOWN");
            result.add(saved);
        }
        return result;
    }

    /** Only the predicate and its bound subject participate in matching a new static proof. */
    private static JsonObject predicate(JsonObject check) {
        var key = select(check,"path","part","operation","rule");
        key.addProperty("scope",text(check,check.has("originalScope") ? "originalScope" : "scope"));
        var fields = switch (text(check,"operation")) {
            case "port" -> fixed(check) ?
                    select(check,"name","direction","type","aggregate","lane","readonly","contactFixed","sourceLane","pos","face") :
                    select(check,"name","direction","type","aggregate","lane","readonly","contactFixed","sourceLane");
            case "placement" -> select(check,"target","mode","orientation","arrangement","readonly");
            case "installation" -> select(check,"dependency");
            case "connection" -> {
                var link = select(check,"operation","sourcePath","destinationPath","sourceLane","destinationLane","connector","explicitMapping","protocol");
                detachReceiver(link);
                link.remove("operation");
                yield link;
            }
            case "bind" -> select(check,"name","owner","pos","type");
            case "size" -> select(check,"value");
            case "timing" -> select(check,"clock","windowGt","inputs","outputs","model");
            case "behavior" -> select(check,"inputs","outputs","model","observation");
            case "transfer","startup","connector" -> select(check,"protocol");
            case "latency" -> {
                var measurement=select(check,"sourcePath","destinationPath","from","to","comparison","limitGt",
                        "requestKey","responseKey");
                if(check.has("pairing") && !"FIFO".equals(text(check,"pairing")))
                    measurement.add("pairing",check.get("pairing"));
                yield measurement;
            }
            default -> select(check,"definition","text","captures");
        };
        if ("port".equals(text(check,"operation")) && fixed(check) && check.has("relativePos"))
            fields.add("pos",check.get("relativePos").deepCopy());
        if ("event".equals(text(check,"observation"))) fields.add("observation",check.get("observation"));
        for (String field : List.of("predicate","measurements","dependencies","guards"))
            if (check.has(field)) fields.add(field,check.get(field).deepCopy());
        if (fields.has("measurements")) for (var item : fields.getAsJsonArray("measurements"))
            detachContacts(item.getAsJsonObject());
        key.add("fields",fields);
        if (check.has("indices")) {
            var indices = new JsonArray();
            for (var index : check.getAsJsonArray("indices"))
                indices.add(select(index.getAsJsonObject(),"path","name","ordinal","value"));
            key.add("indices",indices);
        }
        return key;
    }

    private static JsonObject contact(JsonObject port) {
        var resolved = select(port,"name","part","owner","direction","type","aggregate","lane","readonly","source");
        if (port.has("worldPos")) resolved.add("pos",port.get("worldPos").deepCopy());
        if (port.has("worldFace")) resolved.add("face",port.get("worldFace"));
        return resolved;
    }

    private static void rebind(JsonObject row, Map<String,JsonObject> ports) {
        for(String key:List.of("requestKey","responseKey"))if(row.has(key)) {
            var port=ports.get(text(row,key));
            if(port!=null)row.add(key+"Contact",contact(port));
        }
        for (String side : List.of("source","destination")) if (row.has(side+"Path")) {
            var port = ports.get(text(row,side+"Path"));
            if (port != null) row.add(side+"Contact",contact(port));
        }
    }

    /** A replacement may change its private checks. The remaining subjects and predicates stay intact. */
    public static boolean sameRequirements(JsonArray left, JsonArray right) {
        return Scenario.identity("requirements",predicates(left)).equals(Scenario.identity("requirements",predicates(right)));
    }

    /** Source locations, raw implementation expressions and transient results stay in the trace. */
    public static JsonArray predicates(JsonArray checks) {
        var predicates = new JsonArray();
        for (var item : freeze(checks)) predicates.add(predicate(item.getAsJsonObject()));
        return predicates;
    }

    /** A fresh run must supply its own evidence. Equal limits can still have different owners. */
    public static JsonArray merge(JsonArray frozen, JsonArray candidate) {
        var combined = freeze(frozen);
        if (candidate == null) return combined;
        var live = new LinkedHashMap<JsonObject,JsonObject>();
        var ports = new HashMap<String,JsonObject>();
        for (var item : candidate) {
            JsonObject check = item.getAsJsonObject();
            if ("ACCEPTANCE".equals(text(check,"scope"))) continue;
            live.put(predicate(check),check);
            if ("port".equals(text(check,"operation"))) {
                String name = text(check,"name");
                if ("IMPLEMENTATION".equals(text(check,"scope"))) ports.putIfAbsent(name,check);
                else ports.put(name,check);
            }
        }
        for (var item : combined) {
            JsonObject original = item.getAsJsonObject();
            rebind(original,ports);
            if (original.has("measurements")) for (var observation : original.getAsJsonArray("measurements"))
                rebind(observation.getAsJsonObject(),ports);
            var active = live.get(predicate(original));
            if (active == null) continue;
            original.add("candidateCheckId",active.get("id"));
            if ("connection".equals(text(active,"operation")) && active.has("protocol"))
                original.add("protocol",active.get("protocol").deepCopy());
            for (String field : List.of("worldPos","worldFace","regions","transform","installationProof"))
                if (active.has(field)) original.add(field,active.get(field).deepCopy());
            // The predicate matched including measurement order, names and units, but excludes observations.
            boolean verified=true;
            if (active.has("measurements")) {
                var observed = active.getAsJsonArray("measurements");
                var expected = original.getAsJsonArray("measurements");
                for (int i=0;i<observed.size();i++) {
                    var liveMeasurement=observed.get(i).getAsJsonObject();
                    var frozenMeasurement=expected.get(i).getAsJsonObject();
                    if(PortOffset.isOffset(liveMeasurement)) {
                        if(liveMeasurement.has("installedAxis"))
                            frozenMeasurement.add("installedAxis",liveMeasurement.get("installedAxis"));
                        var offset=PortOffset.read(frozenMeasurement);
                        if(offset!=null)frozenMeasurement.addProperty("measuredValue",offset);
                        verified=offset!=null && PortOffset.satisfies(original,offset);
                        if(offset!=null && !verified)original.addProperty("status","FAIL");
                        continue;
                    }
                    var reading=liveMeasurement.get("measuredValue");
                    if (reading!=null) expected.get(i).getAsJsonObject().add("measuredValue",reading.deepCopy());
                }
            }
            if ("require".equals(text(active,"operation")) && "WORLD".equals(text(active,"rule"))
                    && "PASS".equals(text(active,"status"))
                    && "assembled cells and partition bounds".equals(text(active,"basis"))) {
                original.add("basis",active.get("basis"));
                original.addProperty("status","PASS");
            }
            if (verified && Set.of("STATIC","LAYOUT").contains(text(active,"rule")) && "PASS".equals(text(active,"status")))
                original.addProperty("status","PASS");
        }
        for (var item : candidate) {
            var check = item.getAsJsonObject();
            if (!"ACCEPTANCE".equals(text(check,"scope"))) combined.add(check.deepCopy());
        }
        return combined;
    }
}
