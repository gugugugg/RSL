package dev.rsl.core;

import com.google.gson.*;
import java.util.*;

/** Equality of initial installations. A run, grant or verdict is never part of this value. */
public final class CandidateReuse {
    private CandidateReuse() {}

    /** Keep exact numeric tokens, including long inventory and component values beyond double precision. */
    public static String key(JsonElement value) {
        var out=new StringBuilder();
        append(value,out);
        return out.toString();
    }
    private static void append(JsonElement value,StringBuilder out) {
        if (value==null || value.isJsonNull()) out.append("null");
        else if (value.isJsonPrimitive()) out.append(value);
        else if (value.isJsonArray()) {
            out.append('[');
            for (var item:value.getAsJsonArray()) { append(item,out);out.append(','); }
            out.append(']');
        } else {
            out.append('{');
            for (var entry:new TreeMap<>(value.getAsJsonObject().asMap()).entrySet()) {
                out.append(new JsonPrimitive(entry.getKey())).append(':');
                append(entry.getValue(),out);
                out.append(',');
            }
            out.append('}');
        }
    }

    private static void remove(JsonObject obj,String... fields) {
        for (String field:fields) obj.remove(field);
    }
    private static void layout(JsonObject value) {
        if (value==null) return;
        remove(value,"ranking","work","atGeneration","outcome","physicalCandidates","estimates","measurements",
                "priority","objectives","scales","maximize","specId","repair","incrementalRoutes");
    }

    /** Ignore authoring spans only in compiler metadata. Payloads, components and NBT are opaque. */
    private static JsonElement origins(JsonElement value,Map<String,JsonElement> checks) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString())
            return checks.getOrDefault(value.getAsString(),value);
        if (value.isJsonArray()) {
            var entries=value.getAsJsonArray();
            for (int i=0;i<entries.size();i++) entries.set(i,origins(entries.get(i),checks));
        }
        if (!value.isJsonObject()) return value;
        var object=value.getAsJsonObject();
        for (var it=object.entrySet().iterator();it.hasNext();) {
            var entry=it.next();
            var node=entry.getValue();
            if (Set.of("nbt","components","data","targetRules").contains(entry.getKey())) continue;
            if (entry.getKey().equals("captureOrigins")) { it.remove();continue; }
            if (entry.getKey().equals("source") && node.isJsonObject()) {
                var span=node.getAsJsonObject();
                if (span.has("file") && span.has("line") && span.has("column") && span.has("start")) {
                    it.remove();
                    continue;
                }
            }
            entry.setValue(origins(node,checks));
        }
        return value;
    }
    public static JsonObject conditions(Blueprint bp) {
        var result=bp.metadata().deepCopy();
        // New, unrecognised constraints stay in the key. Only output bookkeeping is discarded.
        remove(result,"revision","sourceRevision","parentCandidateId","parameterOrigins","parameterDeclarations",
                "compiler","compilerBuild","parameters","generation","tests","specId","profileId",
                "incremental","implementationBacktracks");
        if (result.has("traceData")) remove(result.getAsJsonObject("traceData"),"instances","chains","slots","entities");
        if (result.has("partTable")) for (var row:result.getAsJsonArray("partTable")) row.getAsJsonObject().remove("source");
        var rules=result.getAsJsonObject("targetRules");
        if (rules!=null && rules.has("rules")) rules.remove("profileId");
        else result.addProperty("profileId",bp.profileId());
        layout(result.getAsJsonObject("layout"));
        if (result.has("partLayouts")) for (var row:result.getAsJsonObject("partLayouts").entrySet())
            layout(row.getValue().getAsJsonObject());
        if (result.has("instancePlacements")) for (var row:result.getAsJsonArray("instancePlacements")) {
            var placement=row.getAsJsonObject();
            if (placement.has("solver")) {
                placement.remove("work");
                layout(placement.getAsJsonObject("solver").getAsJsonObject("layout"));
            }
        }
        if (result.has("crossbar")) result.getAsJsonObject("crossbar").remove("work");
        // Requirement IDs include the source span. Keep every predicate and every edge to it,
        // replacing only the generated labels with their order in this candidate's table.
        var checks=new HashMap<String,JsonElement>();
        if (result.has("obligations")) for (var item:result.getAsJsonArray("obligations")) {
            var row=item.getAsJsonObject();
            if (row.has("id") && row.get("id").getAsString().startsWith("requirement-"))
                checks.put(row.get("id").getAsString(),new JsonPrimitive("requirement#"+checks.size()));
        }
        origins(result,checks);
        return result;
    }

    public record Grid(String part,Pos pos,String block,Map<String,String> state,String owner) {}
    public record Physical(List<Blueprint.Part> parts,List<Grid> cells,List<Blueprint.Port> ports,
                           String entities,String blockEntities,String conditions) {}
    public static String records(List<JsonObject> records) {
        var rows=new JsonArray();
        for (var record:records) {
            var row=record.deepCopy();
            var source=row.get("source");
            if (source!=null && source.isJsonObject() && source.getAsJsonObject().has("file")
                    && source.getAsJsonObject().has("line") && source.getAsJsonObject().has("start")) row.remove("source");
            rows.add(row);
        }
        return key(rows);
    }
    public static Physical physical(Blueprint bp) {
        var cells=bp.cells().stream().map(c->new Grid(c.part(),c.pos(),c.block(),c.state(),c.owner())).toList();
        return new Physical(bp.parts(),cells,bp.ports(),records(bp.entities()),records(bp.blockEntities()),key(conditions(bp)));
    }

    public static List<String> differences(Physical a,Physical b) {
        var changed=new ArrayList<String>();
        if (!a.parts.equals(b.parts)) changed.add("parts");
        if (!a.cells.equals(b.cells)) changed.add("cells");
        if (!a.ports.equals(b.ports)) changed.add("ports");
        if (!a.entities.equals(b.entities)) changed.add("entities");
        if (!a.blockEntities.equals(b.blockEntities)) changed.add("blockEntities");
        if (!a.conditions.equals(b.conditions)) changed.add("conditions");
        return List.copyOf(changed);
    }
}
