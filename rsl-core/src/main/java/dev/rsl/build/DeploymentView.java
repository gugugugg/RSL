package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;
import dev.rsl.space.*;

import java.util.*;

import static dev.rsl.core.Json.*;

/** An offline deployment has its own candidate and specification. World positions are already expanded. */
public final class DeploymentView {
    private final BuildPlan design;
    private final JsonObject source;
    private final TargetProfile active;
    private final Map<String,Transform> transforms=new TreeMap<>();

    public DeploymentView(BuildPlan design,JsonObject source,TargetProfile active) {
        this.design=design;
        this.source=source.deepCopy();
        this.active=active;
        design.mounts().forEach((id,m)->transforms.put(id,m.transform()));
    }

    private String part(JsonObject record) {
        for (var key:List.of("part","partId","destinationPart")) if (record.has(key)) return record.get(key).getAsString();
        return transforms.size()==1?transforms.keySet().iterator().next():Blueprint.MAIN;
    }
    private Transform transform(String part) {
        var value=transforms.get(part);
        if (value==null) throw new IllegalArgumentException("MISSING_DEPLOYMENT_PART "+part);
        return value;
    }
    private Transform transform(JsonObject record) { return transform(part(record)); }
    private static JsonArray entries(JsonObject o,String key) {
        return o!=null && o.has(key)?o.getAsJsonArray(key):new JsonArray();
    }
    private static JsonObject dict(JsonObject o,String key) {
        return o!=null && o.has(key)?o.getAsJsonObject(key):new JsonObject();
    }
    private static Pos grid(JsonElement e) { return GSON.fromJson(e,Pos.class); }
    private static void position(JsonObject row,String key,Transform t) {
        if (row.has(key)) row.add(key,GSON.toJsonTree(t.at(grid(row.get(key)))));
    }
    private static void direction(JsonObject row,String key,Transform t) {
        if (row.has(key)) row.addProperty(key,t.direction(row.get(key).getAsString()));
    }
    private static void compose(JsonObject row,String key,Transform t) {
        if (row.has(key)) row.add(key,GSON.toJsonTree(t.compose(GSON.fromJson(row.get(key),Transform.class))));
    }
    private static Region bounds(Pos a,Pos b,Transform t) {
        return a==null || b==null?Region.EMPTY:Region.box(a,b).transform(t);
    }
    private static void bounds(JsonObject data,String min,String max,Transform t) {
        if (!data.has(min)||!data.has(max)) return;
        var b=bounds(grid(data.get(min)),grid(data.get(max)),t);
        data.add(min,GSON.toJsonTree(b.min()));
        data.add(max,GSON.toJsonTree(b.max()));
    }
    /** Only geometry tables use this walk. Source spans and captured local constraints stay local. */
    private static void area(JsonElement value,Transform t) {
        if (value==null) return;
        if (value.isJsonArray()) for (var child:value.getAsJsonArray()) area(child,t);
        if (!value.isJsonObject()) return;
        var o=value.getAsJsonObject();
        if (o.has("sectionMasks")) {
            Occupancy.project(o,t);
            return;
        }
        if (o.has("boxes")) {
            var next=GSON.fromJson(o,Region.class).transform(t);
            o.add("boxes",GSON.toJsonTree(next).getAsJsonObject().get("boxes"));
            return;
        }
        bounds(o,"min","max",t);
        bounds(o,"runMin","runMax",t);
        if(o.has("partitionPoint") || o.has("partitionPoints"))WorldCondition.project(o,t);
        for (var field:o.entrySet()) if(!Set.of("source","local","localPoint","capturedRegions").contains(field.getKey()))
            area(field.getValue(),t);
    }
    private static void anchors(JsonObject record,Transform t) {
        for (var key:List.of("anchor","default")) position(record,key,t);
        direction(record,"up",t);
        var names=dict(record,"named");
        for (var key:names.keySet()) position(names,key,t);
    }
    private void contacts(JsonObject check) {
        for(String side:List.of("sourceContact","destinationContact","requestKeyContact","responseKeyContact")) {
            var pin=check.getAsJsonObject(side);
            if(pin==null || !pin.has("part"))continue;
            var t=transform(pin);
            position(pin,"pos",t);
            direction(pin,"face",t);
        }
    }
    private void installedChecks(JsonObject meta) {
        for(var item:entries(meta,"obligations")) {
            var check=item.getAsJsonObject();
            if(check.has("worldPos"))position(check,"worldPos",transform(check));
            if(check.has("worldFace"))direction(check,"worldFace",transform(check));
            contacts(check);
            for(var value:entries(check,"measurements")) {
                var reading=value.getAsJsonObject();
                contacts(reading);
                if(!PortOffset.isOffset(reading))continue;
                direction(reading,"installedAxis",transform(check));
                var distance=PortOffset.read(reading);
                if(distance==null || !PortOffset.satisfies(check,distance))
                    throw new IllegalArgumentException("PORT_OFFSET "+check.get("text")+" 部署后未能核实");
                reading.addProperty("measuredValue",distance);
            }
        }
    }
    private void metadata(JsonObject meta,List<Blueprint.Part> parts) {
        if(Semantics.isV3(Semantics.revision(meta)))installedChecks(meta);
        for (var p:parts) {
            var t=transform(p.id());
            var binding=dict(dict(meta,"partBindings"),p.id());
            anchors(binding,t);
            if (p.min()!=null) binding.add("origin",GSON.toJsonTree(p.min().scale(-1)));
            for (var item:entries(binding,"mappings")) compose(item.getAsJsonObject(),"transform",t);
            var usage=dict(dict(meta,"spaceUsage"),p.id());
            area(usage,t);
            if(Semantics.isV3(Semantics.revision(meta)))for(var entry:entries(usage,"mechanical")) {
                var stroke=entry.getAsJsonObject();
                position(stroke,"from",t);
                direction(stroke,"direction",t);
                for(var load:entries(stroke,"payload")) {
                    position(load.getAsJsonObject(),"from",t);
                    position(load.getAsJsonObject(),"to",t);
                }
                for(var overlap:entries(stroke,"possibleConflicts"))position(overlap.getAsJsonObject(),"at",t);
            }
        }
        if (parts.size()==1) anchors(dict(dict(meta,"anchors"),""),transform(parts.getFirst().id()));
        for (var item:entries(meta,"partTable")) {
            var table=item.getAsJsonObject();
            anchors(table,transform(table));
        }
        for (var item:entries(meta,"requires")) {
            var r=item.getAsJsonObject();
            area(r.get("regions"),transform(r));
            area(r.get("predicates"),transform(r));
        }
        for (var e:dict(meta,"publicAreas").entrySet()) {
            var r=e.getValue().getAsJsonObject();
            area(r.get("region"),transform(r));
        }
        var trace=dict(meta,"traceData");
        for (var table:List.of(entries(meta,"instancePlacements"),entries(trace,"transforms")))
            for (var item:table) {
                var r=item.getAsJsonObject();
                if(r.has("worldTransform"))compose(r,"worldTransform",transform(r));
            }
        for (var item:entries(meta,"shared")) {
            var r=item.getAsJsonObject();
            if (r.has("worldPos"))position(r,"worldPos",transform(r));
        }
        for (var table:List.of(entries(meta,"temporary"),entries(trace,"ports"),entries(trace,"entities"),entries(trace,"slots")))
            for (var item:table) {
                var r=item.getAsJsonObject();
                if (!r.has("pos")) continue;
                var t=transform(r);
                if (table==trace.get("entities")) point(r,"pos",t);
                else position(r,"pos",t);
                direction(r,"face",t);
            }
    }
    private static void point(JsonObject object,String key,Transform t) {
        var value=object.get(key);
        if (value==null) return;
        if (value.isJsonArray()) {
            var p=value.getAsJsonArray();
            object.add(key,GSON.toJsonTree(t.point(p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble())));
        } else {
            var p=value.getAsJsonObject();
            var a=t.point(p.get("x").getAsDouble(),p.get("y").getAsDouble(),p.get("z").getAsDouble());
            object.add(key,obj("x",a[0],"y",a[1],"z",a[2]));
        }
    }

    public Blueprint project(Blueprint original) {
        if (!original.candidateId().equals(design.candidateId()) || !original.designId().equals(design.designId())
                || !original.profileId().equals(design.compiledProfile()) || !active.id().equals(design.profileId()))
            throw new IllegalArgumentException("DEPLOYMENT_BINDING_MISMATCH");
        var parts=new ArrayList<Blueprint.Part>();
        for(var p:original.parts()) {
            var t=transform(p.id());
            var mount=design.mounts().get(p.id());
            var a=bounds(p.min(),p.max(),t);
            var b=bounds(p.runMin(),p.runMax(),t);
            parts.add(new Blueprint.Part(p.id(),mount.dimension(),mount.target(),a.isEmpty()?null:a.min(),a.isEmpty()?null:a.max(),
                    b.isEmpty()?null:b.min(),b.isEmpty()?null:b.max()));
        }
        var cells=original.cells().stream().map(c->{
            var t=transform(c.part());
            var state=c.material()?active.transform(c.block(),c.state(),t::vector):c.state();
            return new Blueprint.Cell(c.part(),t.at(c.pos()),c.block(),state,c.owner(),c.sources());
        }).toList();
        var ports=original.ports().stream().map(p->{
            var t=transform(p.part());
            return new Blueprint.Port(p.name(),p.direction(),p.type(),p.part(),t.at(p.pos()),t.direction(p.face()),p.owner(),
                    p.aggregate(),p.lane(),p.readonly());
        }).toList();
        var entities=original.entities().stream().map(e->{
            var data=e.deepCopy();
            if (!data.has("nbt")) data.add("nbt",new JsonObject());
            return SpatialRules.transformEntity(data,transform(e));
        }).toList();
        var blockEntities=original.blockEntities().stream().map(e->SpatialRules.transformBlockEntity(e,transform(e))).toList();
        var meta=original.metadata().deepCopy();
        metadata(meta,parts);
        meta.addProperty("profileId",active.id());
        meta.addProperty("parentCandidateId",original.candidateId());
        meta.addProperty("buildable",false);
        meta.add("deploymentSnapshot",source.deepCopy());
        var id=Scenario.identity("candidate",source);
        var projected=new Blueprint(id,original.designId(),active.id(),original.name(),parts,cells,ports,entities,blockEntities,meta);
        ProfileComparison.stamp(projected,active);
        return projected;
    }

    /** Expressions may refer to different partitions. Translate only explicitly addressed subjects. */
    private void subjects(JsonElement value) {
        if (value==null) return;
        if (value.isJsonArray()) for (var child:value.getAsJsonArray()) subjects(child);
        if (!value.isJsonObject()) return;
        var row=value.getAsJsonObject();
        if (row.has("part") && row.get("part").isJsonPrimitive()) {
            var t=transform(row);
            position(row,"pos",t);
            point(row,"point",t);
            if (row.has("positions")) {
                var points=row.getAsJsonArray("positions");
                for (int i=0;i<points.size();i++) points.set(i,GSON.toJsonTree(t.at(grid(points.get(i)))));
            }
            if (row.has("pos") || row.has("point")) direction(row,"face",t);
            if (row.has("region")) area(row.get("region"),t);
        }
        for (var field:row.entrySet()) if (!Set.of("source","local","nbt","components","selectionSource").contains(field.getKey()))
            subjects(field.getValue());
    }

    public Scenario scenario(Scenario original, Blueprint projected) {
        var deps=original.dependencies().deepCopy();
        deps.remove("memberSpecId");
        deps.remove("memberIndex");
        deps.remove("worldBaseline");
        deps.addProperty("parentSpecId",original.specId());
        deps.addProperty("profileId",active.id());
        deps.add("deploymentSnapshot",source.deepCopy());
        var mounts=new TreeMap<String,Pos>();
        var dimensions=new JsonObject();
        design.mounts().forEach((id,m)->{
            mounts.put(id,m.target());
            dimensions.addProperty(id,m.dimension());
        });
        var conditions=original.conditions().deepCopy();
        conditions.add("dimensions",dimensions);
        for(var key:List.of("probes","scripts","script","setup","teardown","observations","actions"))
            subjects(conditions.get(key));
        for (var e:dict(deps,"fixedAreas").entrySet()) {
            var r=e.getValue().getAsJsonObject();
            area(r.get("region"),transform(r));
        }
        if(transforms.size()==1) {
            var names=dict(deps,"fixedAnchors");
            for(var key:names.keySet())position(names,key,transforms.values().iterator().next());
        }
        subjects(deps.get("fixedTargets"));
        var trials=new ArrayList<Scenario.Trial>();
        for(var trial:original.trials()) {
            var record=GSON.toJsonTree(trial);
            subjects(record);
            trials.add(GSON.fromJson(record,Scenario.Trial.class));
        }
        return new Scenario("",original.name(),original.target(),original.environment(),mounts,conditions,trials,deps).freeze(projected);
    }
}
