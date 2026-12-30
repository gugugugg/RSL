package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.*;
import java.util.*;

import static dev.rsl.compiler.Expansion.*;
import static dev.rsl.core.Json.obj;

/** Compare the actual initial cells, entity shapes and runtime clearances in each
 * receiving partition. Bounds are useful for rejection but do not fill holes. */
final class SpaceUsage {
    private record Claim(String kind,String owner,String name,Region cells,Blueprint.Source source) {}
    private final Frame root;
    private final TargetProfile profile;
    private final String part;
    private final List<Pos> materials=new ArrayList<>(), air=new ArrayList<>(), reserved=new ArrayList<>();
    private final List<Claim> dynamic=new ArrayList<>(), initial=new ArrayList<>();
    private final JsonArray entities=new JsonArray(),transit=new JsonArray(),mechanical=new JsonArray(),clearance=new JsonArray();

    private SpaceUsage(Frame frame,TargetProfile profile,String part) {
        root=frame;
        this.profile=profile;
        this.part=part;
    }

    static void capture(Frame root,TargetProfile profile,JsonObject metadata) {
        var parts=new JsonObject();
        for(String part:root.occupied.keySet())parts.add(part,new SpaceUsage(root,profile,part).inspect());
        metadata.add("spaceUsage",parts);
    }

    private JsonObject inspect() {
        for(var cell:root.cells.values())if(cell.part().equals(part)) {
            if(cell.material())materials.add(cell.pos());
            else if(Blueprint.AIR.equals(cell.block()))air.add(cell.pos());
            else if(Blueprint.RESERVED.equals(cell.block()))reserved.add(cell.pos());
            var sweep=SpatialRules.motionEnvelope(cell);
            if(sweep.isEmpty())continue;
            var claim=new Claim("motion",cell.owner(),cell.block(),sweep,cell.origin());
            dynamic.add(claim);
            var record=obj("owner",cell.owner(),"from",cell.pos(),"direction",cell.state().get("facing"),
                    "cells",sweep,"source",cell.origin());
            if(Semantics.isV3())stroke(record,cell,sweep);
            mechanical.add(record);
        }
        if(!reserved.isEmpty())clearance.add(obj("kind","reserve","cells",Region.of(reserved)));
        for(var entity:root.entities)if(part.equals(entity.get("part").getAsString()))entity(entity);
        for(var claim:initial)checkFixed(claim);
        for(int i=0;i<dynamic.size();i++) {
            var moving=dynamic.get(i);
            checkFixed(moving);
            for(int j=0;j<i;j++)checkShared(moving,dynamic.get(j));
            for(var placed:initial)if(!moving.name.equals(placed.name))checkShared(moving,placed);
        }
        var bound=root.occupied.get(part);
        var run=root.running.getOrDefault(part,Region.EMPTY).union(bound);
        return obj("initial",obj("materials",Occupancy.encode(materials),"air",Occupancy.encode(air),
                        "min",bound.min(),"max",bound.max(),"fixedBounds",Assembly.fixedBounds(root,part)),
                "entities",entities,"transit",transit,"mechanical",mechanical,"clearance",clearance,
                "runMin",run.min(),"runMax",run.max());
    }

    /** Only an explicit mechanical connection authorizes a load in the head's sweep. */
    private void stroke(JsonObject record,Blueprint.Cell piston,Region head) {
        Pos axis=Pos.dir(piston.state().get("facing"));
        Region before=Region.EMPTY;
        for(var permit:root.assembly.motionSharing) {
            if(permit.kind().equals("pistonPayload") && permit.part().equals(part) &&
                    permit.left().equals(piston.owner()) && permit.first().contains(head.min())) {
                before=permit.second();
                break;
            }
        }
        var after=before.translate(axis);
        var extended=head.union(after);
        var payload=new JsonArray();
        var effects=new LinkedHashSet<String>();
        var possible=new JsonArray();
        for(Pos p:before) {
            var load=root.cells.get(new Address(part,p));
            if(load==null || !load.material())
                throw issue("MOTION_CONFLICT",new Claim("motion",piston.owner(),piston.block(),head,piston.origin()),
                        p,"缺少声明的负载",load==null?null:load.origin());
            payload.add(obj("from",p,"to",p.add(axis),"owner",load.owner(),"block",load.block(),"source",load.origin()));
            if(load.block().endsWith("_concrete_powder") || Set.of("minecraft:sand","minecraft:red_sand",
                    "minecraft:gravel").contains(load.block()))effects.add("gravity");
            if(Set.of("minecraft:slime_block","minecraft:honey_block").contains(load.block())) {
                effects.add("adhesion");
                for(String side:List.of("+X","-X","+Y","-Y","+Z","-Z")) {
                    var lateral=Pos.dir(side);
                    if(lateral.dot(axis)!=0)continue;
                    var neighbor=root.cells.get(new Address(part,p.add(lateral)));
                    if(neighbor==null || !neighbor.material())continue;
                    var at=neighbor.pos().add(axis);
                    var other=root.cells.get(new Address(part,at));
                    if(other!=null && !Blueprint.AIR.equals(other.block()))
                        possible.add(obj("kind","adhesion","at",at,"owner",neighbor.owner(),"source",neighbor.origin(),
                                "otherOwner",other.owner(),"otherSource",other.origin(),"status","POSSIBLE"));
                }
            }
        }
        var retract=obj("phase","retract","cells",head);
        if(piston.block().equals("minecraft:sticky_piston")) {
            effects.add("pull");
            retract.add("possibleCells",Json.GSON.toJsonTree(head.union(head.translate(axis))));
        }
        record.add("phases",Json.GSON.toJsonTree(List.of(
                obj("phase","extend","cells",before.union(extended),"payloadBefore",before,"payloadAfter",after),
                obj("phase","hold","cells",extended),retract)));
        record.add("payload",payload);
        record.add("unverifiedEffects",Json.GSON.toJsonTree(effects));
        if(!possible.isEmpty())record.add("possibleConflicts",possible);
        record.addProperty("basis","declared geometry");
        record.addProperty("safety","UNKNOWN");
    }

    private void entity(JsonObject entity) {
        var area=SpatialRules.entityBounds(entity);
        String name=entity.get("name").getAsString(),owner=entity.get("owner").getAsString();
        var source=Json.GSON.fromJson(entity.get("source"),Blueprint.Source.class);
        initial.add(new Claim("entity",owner,name,area,source));
        var p=entity.getAsJsonObject("pos");
        double x=p.get("x").getAsDouble(), y=p.get("y").getAsDouble(), z=p.get("z").getAsDouble();
        double r=entity.get("width").getAsDouble()/2, h=entity.get("height").getAsDouble();
        var record=obj("name",name,"owner",owner,"min",List.of(x-r,y,z-r),"maxExclusive",List.of(x+r,y+h,z+r),
                "cells",area,"shape",entity.has("shape")?entity.get("shape").getAsString():"default","source",source);
        if(entity.get("id").getAsString().endsWith("minecart")) {
            var at=Region.floor(x,y,z);
            var rail=root.cells.get(new Address(part,at));
            if(rail==null || !rail.block().endsWith("rail"))rail=root.cells.get(new Address(part,at.add(0,-1,0)));
            if(rail!=null && rail.block().endsWith("rail"))record.add("rail",Json.GSON.toJsonTree(rail.pos()));
            else record.addProperty("rail","unbound");
        }
        entities.add(record);
        for(String kind:List.of("travel","clearance"))if(entity.has(kind)) {
            var cells=Json.GSON.fromJson(entity.get(kind),Region.class);
            dynamic.add(new Claim(kind,owner,name,cells,source));
            (kind.equals("travel")?transit:clearance).add(obj("kind",kind,"owner",owner,"name",name,"cells",cells,"source",source));
        }
    }

    private void checkFixed(Claim claim) {
        // Never enumerate a large declared travel box just to look for a handful of cells.
        if(claim.cells.size()>root.cells.size()) {
            for(var cell:root.cells.values())
                if(cell.part().equals(part) && claim.cells.contains(cell.pos()))interference(claim,cell);
        } else for(var point:claim.cells) {
            var cell=root.cells.get(new Address(part,point));
            if(cell!=null)interference(claim,cell);
        }
    }

    private void interference(Claim claim,Blueprint.Cell cell) {
        if(cell.block().equals(Blueprint.AIR))return;
        if(cell.block().equals(Blueprint.RESERVED)) {
            if(!claim.kind.equals("entity") && (claim.owner.equals(cell.owner()) || shared(claim.owner,cell.owner(),cell.pos())))return;
        } else if(claim.kind.equals("motion")) {
            if(cell.block().equals("minecraft:piston_head"))return;
            for(var permit:root.assembly.motionSharing)
                if(permit.kind().equals("pistonPayload") && permit.part().equals(part)
                        && permit.left().equals(claim.owner) && permit.right().equals(cell.owner())
                        && permit.first().contains(cell.pos()) && permit.second().contains(cell.pos()))return;
        } else if(claim.kind.equals("entity") || claim.kind.equals("travel")) {
            if(SpatialRules.traversable(profile,cell))return;
        }
        String code=switch(claim.kind) {
            case "entity" -> "ENTITY_COLLISION";
            case "clearance" -> "CLEARANCE";
            default -> "MOTION_CONFLICT";
        };
        throw issue(code,claim,cell.pos(),cell.owner()+" "+cell.block(),cell.origin());
    }

    private void checkShared(Claim left,Claim right) {
        if(!left.kind.equals("motion") && left.name.equals(right.name))return;
        var overlap=left.cells.intersect(right.cells);
        if(overlap.isEmpty())return;
        for(var permit:root.assembly.motionSharing)
            if(agrees(permit,left.owner,right.owner))overlap=overlap.subtract(permit.first().intersect(permit.second()));
        if(!overlap.isEmpty())throw issue("MOTION_CONFLICT",left,overlap.min(),right.owner+" "+right.name,right.source);
    }

    private boolean shared(String left,String right,Pos at) {
        for(var permit:root.assembly.motionSharing)
            if(agrees(permit,left,right) && permit.first().contains(at) && permit.second().contains(at))return true;
        return false;
    }

    private boolean agrees(Assembly.Consent permit,String a,String b) {
        return !permit.kind().equals("pistonPayload") && permit.part().equals(part) && (permit.left().equals(a) && permit.right().equals(b)
                || permit.left().equals(b) && permit.right().equals(a));
    }

    private SyntaxError issue(String code,Claim claim,Pos at,String other,Blueprint.Source where) {
        var source=claim.source;
        var span=source==null?root.decl.span():new Ast.Span(source.file(),source.start(),source.end(),
                source.line(),source.column(),source.line(),source.column()+source.end()-source.start());
        String location=where==null?"":" "+where.file()+":"+where.line()+":"+where.column();
        return new SyntaxError(span,code+" "+part+"/"+at.key()+" "+claim.owner+" "+claim.name+" 与 "+other+location+" 空间冲突");
    }
}
