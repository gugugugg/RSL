package dev.rsl.core;

import com.google.gson.*;
import dev.rsl.space.Transform;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** A historical part ID selects a row in the original table. It never selects a new public name. */
public final class MountMigration {
    private MountMigration() {}

    public static void stamp(Blueprint bp) {
        var table=new JsonArray();
        for (var part:bp.parts()) {
            var origins=new JsonArray();
            var poses=new JsonArray();
            var placements=bp.metadata().getAsJsonArray("instancePlacements");
            if (placements!=null) for (var element:placements) {
                var row=element.getAsJsonObject();
                if (!row.has("part") || !part.id().equals(row.get("part").getAsString())) continue;
                if (row.has("source") && row.has("transform")) {
                    origins.add(row.get("source").deepCopy());
                    poses.add(row.get("transform").deepCopy());
                }
                if (row.has("solver")) {
                    var solver=row.getAsJsonObject("solver").getAsJsonObject("layout");
                    if (solver!=null && solver.has("transforms")) poses.add(solver.get("transforms").deepCopy());
                }
            }
            if (origins.isEmpty())literalOrigins(bp,part.id(),origins,null);
            if (origins.isEmpty()) bp.cells().stream().filter(c->c.part().equals(part.id())).map(Blueprint.Cell::origin)
                    .filter(Objects::nonNull).distinct().forEach(s->origins.add(obj("file",s.file(),"line",s.line(),
                            "column",s.column(),"start",s.start(),"end",s.end())));
            if (poses.isEmpty()) poses.add(Json.GSON.toJsonTree(Transform.IDENTITY));
            table.add(obj("partId",part.id(),"publicName",part.id(),"dimension",part.dimension(),
                    "anchor",part.anchor(),"source",origins,"transform",poses));
        }
        bp.metadata().add("partTable",table);
    }

    // A whole literal run is one independently located construction operation.
    // Per-property and per-cell spans remain in the blueprint section tables.
    private static void literalOrigins(Blueprint bp,String id,JsonArray spans,JsonArray handles) {
        var rows=bp.metadata().getAsJsonArray("operations");
        if(rows==null || rows.isEmpty())return;
        for(var item:rows) {
            var row=item.getAsJsonObject();
            if(!row.has("kind") || !"cellbatch".equals(row.get("kind").getAsString()) ||
                    !row.has("part") || !id.equals(row.get("part").getAsString()) || !row.has("source"))return;
        }
        for(var item:rows) {
            var row=item.getAsJsonObject();
            var source=row.getAsJsonObject("source");
            spans.add(source.deepCopy());
            if(handles!=null)handles.add(obj("file",source.get("file"),"path",row.get("path"),
                    "reason","cellbatch","ordinal",row.get("ordinal")));
        }
    }

    private static List<JsonObject> rows(Blueprint bp,boolean historical,List<String> gaps) {
        var table=bp.metadata().getAsJsonArray("partTable");
        String which=historical?"original":"current";
        if (table==null) { gaps.add("MISSING_PART_TABLE "+which);return List.of(); }
        var ids=new HashSet<String>();
        var names=new HashSet<String>();
        var result=new ArrayList<JsonObject>();
        for (var element:table) {
            var row=element.getAsJsonObject();
            boolean valid=true;
            for (var key:List.of("partId","source","transform","dimension","anchor")) {
                var value=row.get(key);
                if (value==null || value.isJsonNull() || value.isJsonArray() && value.getAsJsonArray().isEmpty()
                        || value.isJsonObject() && value.getAsJsonObject().isEmpty()
                        || value.isJsonPrimitive() && value.getAsString().isBlank()) {
                    gaps.add("MISSING_PART_FIELD "+which+" "+key);
                    valid=false;
                }
            }
            if (!valid) continue;
            String id=row.get("partId").getAsString();
            if (!historical && (!row.has("publicName") || row.get("publicName").getAsString().isBlank()
                    || !names.add(row.get("publicName").getAsString()))) gaps.add("INVALID_PUBLIC_NAME "+id);
            if (!ids.add(id) || bp.parts().stream().noneMatch(p->p.id().equals(id)
                    && p.dimension().equals(row.get("dimension").getAsString()) && Json.GSON.toJsonTree(p.anchor()).equals(row.get("anchor"))))
                gaps.add("PART_TABLE_MISMATCH "+which+" "+id);
            result.add(row);
        }
        if (ids.size()!=bp.parts().size() || ids.isEmpty()) gaps.add("INCOMPLETE_PART_TABLE "+which);
        return result;
    }

    /** A test edited earlier in the file can shift every placement. Resolve the saved spans
     * against that blueprint's own placement table, never against the current workspace. */
    private static JsonArray origins(Blueprint bp,JsonObject part) {
        var spans=new JsonArray();
        var handles=new JsonArray();
        String id=part.get("partId").getAsString();
        var placements=bp.metadata().getAsJsonArray("instancePlacements");
        if (placements!=null) for (var item:placements) {
            var placement=item.getAsJsonObject();
            if (!placement.has("part") || !id.equals(placement.get("part").getAsString())
                    || !placement.has("source") || !placement.has("transform")) continue;
            var span=placement.getAsJsonObject("source");
            if (!span.has("file") || !placement.has("instance")) return null;
            spans.add(span);
            handles.add(obj("file",span.get("file"),"parent",placement.get("parent"),
                    "instance",placement.get("instance"),"indices",placement.get("indices")));
        }
        if (spans.isEmpty())literalOrigins(bp,id,spans,handles);
        if (spans.isEmpty()) bp.cells().stream().filter(c->id.equals(c.part())).map(Blueprint.Cell::origin)
                .filter(Objects::nonNull).distinct().forEach(s->{
                    spans.add(obj("file",s.file(),"line",s.line(),"column",s.column(),"start",s.start(),"end",s.end()));
                    handles.add(obj("file",s.file(),"path",s.path(),"reason",s.reason()));
                });
        return !handles.isEmpty() && spans.equals(part.get("source"))?handles:null;
    }

    private static boolean sameOrigin(Blueprint original,JsonObject a,Blueprint current,JsonObject b) {
        if (a.get("source").equals(b.get("source"))) return true;
        if (!original.designId().equals(current.designId())) return false;
        var handles=origins(original,a);
        return handles!=null && handles.equals(origins(current,b));
    }

    public static JsonObject inspect(Blueprint original,Blueprint current) {
        var gaps=new ArrayList<String>();
        if (Semantics.revision(original.metadata())==null) gaps.add("MISSING_ORIGINAL_SEMANTIC_REVISION");
        gaps.addAll(Semantics.gaps(current,null));
        var before=rows(original,true,gaps);
        var after=rows(current,false,gaps);
        var matches=new TreeMap<String,String>();
        var mapped=new HashSet<String>();
        if (gaps.isEmpty()) for (var row:before) {
            String id=row.get("partId").getAsString();
            var names=after.stream().filter(newRow->List.of("dimension","anchor","transform")
                    .stream().allMatch(k->row.get(k).equals(newRow.get(k))) && sameOrigin(original,row,current,newRow))
                    .map(newRow->newRow.get("publicName").getAsString()).toList();
            if (names.size()!=1 || !mapped.add(names.getFirst())) gaps.add("NON_UNIQUE_MOUNT "+id+" "+names);
            else matches.put(id,names.getFirst());
        }
        return obj("status",gaps.isEmpty()?"MAPPED":"UNRESOLVED","originalRevision",Semantics.revision(original.metadata()),
                "currentRevision",Semantics.revision(current.metadata()),"mapping",gaps.isEmpty()?matches:Map.of(),"missing",gaps);
    }
}
