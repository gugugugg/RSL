package dev.rsl.core;

import com.google.gson.*;
import dev.rsl.space.Region;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** A probe names either a fixed local subject or a logical contact. Only the latter may follow a new layout. */
final class FrozenBindings {
    private FrozenBindings() {}
    private static String text(JsonObject o,String k) {
        return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";
    }
    private static JsonArray array(JsonObject o,String key) {
        return o.has(key)?o.getAsJsonArray(key):new JsonArray();
    }
    private static JsonObject select(JsonObject from,String... keys) {
        var out=new JsonObject();
        for (var k:keys) if (from.has(k)) out.add(k,from.get(k).deepCopy());
        return out;
    }
    private static JsonObject mount(Blueprint.Part part) {
        return obj("part",part.id(),"dimension",part.dimension(),"anchor",part.anchor());
    }
    private static JsonObject geometry(JsonObject entry) {
        return select(entry,"instance","part","transform","anchor","position","pose");
    }
    private static JsonObject contact(Blueprint.Port port) {
        return obj("part",port.part(),"pos",port.pos(),"face",port.face());
    }
    private static JsonObject holder(Blueprint bp,String part,Pos pos) {
        var cell=bp.cell(part,pos);
        var value=obj("part",part,"pos",pos);
        cell.ifPresent(c->{value.addProperty("block",c.block());value.addProperty("owner",c.owner());});
        var slots=new TreeSet<Integer>();
        for (var record:bp.blockEntities()) {
            if (!part.equals(text(record,"part")) || !pos.equals(Json.GSON.fromJson(record.get("pos"),Pos.class))) continue;
            value.addProperty("id",text(record,"id"));
            for (var slot:array(record,"inventory")) slots.add(slot.getAsJsonObject().get("slot").getAsInt());
        }
        value.add("slots",Json.GSON.toJsonTree(slots));
        return value;
    }
    private static void fixedSubject(Blueprint bp, JsonObject target, Map<String,JsonObject> subjects) {
        if (!target.has("pos") || !target.has("part")) return;
        var part=text(target,"part");
        var pos=Json.GSON.fromJson(target.get("pos"),Pos.class);
        var subject=holder(bp,part,pos);
        // A probe can intentionally ask for a different block or for air. Freeze the coordinate,
        // plus the holder identity only for an actual inventory target.
        if (subject.has("id") || target.has("slot") || target.has("slots"))
            subjects.put(part+"/"+pos.key(),subject);
    }

    static void capture(Scenario plan, Blueprint bp, JsonObject deps) {
        var required=new JsonObject();
        for (var p:bp.parts()) required.add(p.id(),mount(p));
        deps.add("fixedMounts",required);
        var originals=new JsonObject();
        for (var p:bp.ports()) originals.add(p.name(),contact(p));
        deps.add("originalContacts",originals);
        var terms=Obligations.freeze(bp.metadata().getAsJsonArray("obligations"));
        deps.add("obligations",terms);
        var attachments=new TreeMap<String,JsonObject>();
        for (var subject:array(deps,"fixedTargets")) fixedSubject(bp,subject.getAsJsonObject(),attachments);
        for (var subject:array(plan.conditions(),"probes")) fixedSubject(bp,subject.getAsJsonObject(),attachments);
        for (var trial:plan.trials()) for (var action:trial.actions())
            if (action.data()!=null && "inject".equals(action.kind()) && !action.data().has("selection"))
                fixedSubject(bp,action.data(),attachments);
        deps.add("fixedHolders",Json.GSON.toJsonTree(attachments.values()));
    }

    private static boolean sameArea(JsonObject a,JsonObject b) {
        if (b==null || !select(a,"part","owner","readonly").equals(select(b,"part","owner","readonly"))) return false;
        if (a.get("region").equals(b.get("region"))) return true;
        var x=Json.GSON.fromJson(a.get("region"),Region.class);
        var y=Json.GSON.fromJson(b.get("region"),Region.class);
        return x.subtract(y).isEmpty() && y.subtract(x).isEmpty();
    }

    static void check(Scenario plan,Blueprint bp) {
        var deps=plan.dependencies();
        for(var trial:plan.trials())for(var action:trial.actions())if(action.kind().equals("inject"))
            InjectionTarget.resolve(bp,action);
        if (deps.has("fixedMounts")) for (var e:deps.getAsJsonObject("fixedMounts").entrySet()) {
            var match=bp.parts().stream().filter(p->p.id().equals(e.getKey())).findFirst();
            if (match.isEmpty() || !mount(match.get()).equals(e.getValue()))
                throw new IllegalArgumentException("FIXED_MOUNT "+e.getKey()+" "+e.getValue());
        }
        if (deps.has("fixedAreas")) {
            var areas=bp.metadata().getAsJsonObject("publicAreas");
            for (var e:deps.getAsJsonObject("fixedAreas").entrySet())
                if (areas==null || !sameArea(e.getValue().getAsJsonObject(),areas.getAsJsonObject(e.getKey())))
                    throw new IllegalArgumentException("FIXED_AREA "+e.getKey()+" "+e.getValue());
        }
        if (deps.has("fixedAnchors")) {
            var all=bp.metadata().getAsJsonObject("anchors");
            var named=all!=null && all.has("")?all.getAsJsonObject("").getAsJsonObject("named"):null;
            for (var e:deps.getAsJsonObject("fixedAnchors").entrySet())
                if (named==null || !e.getValue().equals(named.get(e.getKey())))
                    throw new IllegalArgumentException("FIXED_ANCHOR "+e.getKey()+" "+e.getValue());
        }
        for (var placement:array(deps,"fixedPlacements")) {
            var fixed=geometry(placement.getAsJsonObject());
            if (array(bp.metadata(),"instancePlacements").asList().stream().noneMatch(e->geometry(e.getAsJsonObject()).equals(fixed)))
                throw new IllegalArgumentException("FIXED_PLACEMENT "+fixed);
        }
        for (var record:array(deps,"fixedHolders")) {
            var fixed=record.getAsJsonObject();
            var actual=holder(bp,text(fixed,"part"),Json.GSON.fromJson(fixed.get("pos"),Pos.class));
            if (!fixed.equals(actual)) throw new IllegalArgumentException("FIXED_HOLDER "+fixed+" / "+actual);
        }
        for (var item:array(deps,"obligations")) {
            var required=item.getAsJsonObject();
            String op=text(required,"operation");
            boolean fixed=op.equals("port") && required.has("contactFixed") && required.get("contactFixed").getAsBoolean();
            boolean ordered=op.equals("port") && required.has("sourceLane");
            if (!fixed && !ordered && !op.equals("timing")) continue;
            var fields=fixed?new String[]{"operation","name","path","part","pos","face","contactFixed","lane","sourceLane"}:
                    ordered?new String[]{"operation","name","path","part","lane","sourceLane"}:
                    new String[]{"operation","path","clock","windowGt"};
            var contract=select(required,fields);
            if (array(bp.metadata(),"obligations").asList().stream().noneMatch(e->contract.equals(select(e.getAsJsonObject(),fields))))
                throw new IllegalArgumentException((fixed?"FIXED_CONTACT ":ordered?"PORT_ORDER ":"TIMING_CONTRACT ")+contract);
        }
    }

    static JsonObject mapping(Scenario plan,Blueprint bp) {
        var result=new JsonObject();
        var saved=plan.dependencies().getAsJsonObject("originalContacts");
        if (saved!=null) for (var e:saved.entrySet()) {
            var mapped=contact(bp.port(e.getKey()));
            result.add(e.getKey(),obj("before",e.getValue(),"now",mapped,"moved",!e.getValue().equals(mapped)));
        }
        return result;
    }
}
