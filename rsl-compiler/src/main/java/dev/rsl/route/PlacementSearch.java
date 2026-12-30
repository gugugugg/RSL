package dev.rsl.route;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.CandidateReuse;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.space.Transform;
import dev.rsl.space.SpatialRules;
import dev.rsl.profile.TargetProfile;
import java.util.*;

import static dev.rsl.route.Layout.*;
import static dev.rsl.route.WorkBudget.Kind.*;

/** Finite anchor domains are exhaustive. A free site expands around its placed components. */
final class PlacementSearch {
    static final class Conflict extends RuntimeException {
        final boolean heuristic;
        Conflict(String message, boolean heuristic) { super(message); this.heuristic=heuristic; }
    }
    static Conflict hard(String reason) { return new Conflict(reason,false); }
    static Conflict stalled(String reason) { return new Conflict(reason,true); }

    record SharedMotion(String first,String second,Pos at) {}
    static final class World {
        final Map<Pos,Cell> cells=new LinkedHashMap<>();
        final Map<String,Connectors.Plan> media=new LinkedHashMap<>();
        final Set<Pos> motion=new HashSet<>();
        final Map<Pos,String> motionOwners=new HashMap<>();
        List<Link> links=List.of();
        Layout.CellClaims claims;
        TargetProfile profile;
        final Set<SharedMotion> sharedMotion=new LinkedHashSet<>();
        final List<Region> entitySpace=new ArrayList<>();
        JsonObject reuse;
        final Map<Pos,String> root=new HashMap<>();
        final Map<String,Port> ports=new LinkedHashMap<>();
        final Map<String,Pose> poses=new LinkedHashMap<>();
        final Map<String,Transform> transforms=new LinkedHashMap<>();
        final List<JsonObject> entities=new ArrayList<>(), tiles=new ArrayList<>();
        final Set<String> unknown=new LinkedHashSet<>();
        final Site site;
        Region initial, runtime;
        String dimension;
        World(Site site) { this.site=site; }
        World(World other) {
            site=other.site;
            initial=other.initial;
            runtime=other.runtime;
            dimension=other.dimension;
            cells.putAll(other.cells);
            root.putAll(other.root);
            ports.putAll(other.ports);
            poses.putAll(other.poses);
            transforms.putAll(other.transforms);
            entities.addAll(other.entities);
            tiles.addAll(other.tiles);
            unknown.addAll(other.unknown);
            media.putAll(other.media);
            motion.addAll(other.motion);
            motionOwners.putAll(other.motionOwners);
            links=other.links;
            claims=other.claims;
            profile=other.profile;
            sharedMotion.addAll(other.sharedMotion);
            entitySpace.addAll(other.entitySpace);
        }
        boolean payload(String actuator,Pos at,String load) {
            for(var link:links) {
                Port from=ports.get(link.from()),to=ports.get(link.to());
                if(from==null || to==null || !actuator.equals(from.owner()) || !at.equals(from.outside()))continue;
                if(!Set.of("Mechanical","Motion","Piston").contains(from.type().split("<",2)[0]))continue;
                var piston=cells.get(from.pos());
                if(piston==null || !dev.rsl.space.SpatialRules.motionEnvelope(piston).contains(at))continue;
                Pos axis=Pos.dir(from.face()),span=to.pos().sub(at);
                if(!axis.scale(-1).equals(Pos.dir(to.face())) || span.dot(axis)<0 || !axis.scale(span.dot(axis)).equals(span))
                    continue;
                return at.equals(to.pos())?to.owner().equals(load):LayoutWires.routeOwner(link.from()).equals(load);
            }
            return false;
        }
        boolean common(String first,String second,Pos at) {
            if(claims!=null && claims.shareRegion(first,second,at,transforms)) {
                sharedMotion.add(new SharedMotion(first,second,at));
                return true;
            }
            return !sharedMotion.isEmpty() && (sharedMotion.contains(new SharedMotion(first,second,at)) ||
                    sharedMotion.contains(new SharedMotion(second,first,at)));
        }
        private static String location(Source source) {
            if(source==null)return "";
            String path=source.path().isEmpty()?"":source.path()+" ";
            return path+source.file()+":"+source.line()+":"+source.column();
        }
        String conflict(Source first,Pos at,boolean motion) {
            if(!Semantics.isV3())return "";
            Source other=null;
            if(!motion && cells.containsKey(at))other=cells.get(at).origin();
            if(motion)for(var c:cells.values())
                if(Objects.equals(motionOwners.get(at),root.get(c.pos())) && SpatialRules.motionEnvelope(c).contains(at)) {
                    other=c.origin();
                    break;
                }
            if(other==null)for(var entity:entities) {
                if(!entity.has("source"))continue;
                if(SpatialRules.entityBounds(entity).contains(at) || List.of("travel","clearance").stream().anyMatch(field->
                        entity.has(field) && Json.GSON.fromJson(entity.get(field),dev.rsl.space.Region.class).contains(at))) {
                    other=Json.GSON.fromJson(entity.get("source"),Source.class);
                    break;
                }
            }
            if(first==null && other==null)return "";
            return " ["+location(first)+(first!=null && other!=null?" ↔ ":"")+location(other)+"]";
        }
        void add(Cell c, String owner) {
            if (site.occupied().contains(c.pos())) throw hard("Site " + site.id() + " occupied at " + c.pos().key());
            String moving=motionOwners.get(c.pos());
            if(c.material() && moving!=null && !owner.equals(moving) && !payload(moving,c.pos(),owner) && !common(moving,owner,c.pos()))
                throw hard("Motion of "+moving+" intersects "+owner+" at "+c.pos().key()+conflict(c.origin(),c.pos(),true));
            if(entitySpace.stream().anyMatch(r->r.contains(c.pos())) && !SpatialRules.traversable(profile,c))
                throw hard("Entity space intersects "+owner+" at "+c.pos().key()+conflict(c.origin(),c.pos(),false));
            Cell old=cells.putIfAbsent(c.pos(),c);
            if(old!=null && claims!=null && old.block().equals(c.block()) &&
                    (Blueprint.AIR.equals(old.block()) || Blueprint.RESERVED.equals(old.block()) &&
                            claims.shareRegion(root.get(c.pos()),owner,c.pos(),transforms)))return;
            if (old!=null) throw hard("Collision " + old.owner() + " and " + owner + " at " + c.pos().key()
                    +conflict(c.origin(),c.pos(),false));
            root.put(c.pos(),owner);
            if (c.material()) initial=include(initial,c.pos());
            runtime=include(runtime,c.pos());
            for(Pos head:dev.rsl.space.SpatialRules.motionEnvelope(c)) {
                var oldHead=cells.get(head);
                if(site.occupied().contains(head) || oldHead!=null && oldHead.material() && !owner.equals(root.get(head))
                        && !payload(owner,head,root.get(head)) && !common(owner,root.get(head),head)
                        || motionOwners.containsKey(head) && !owner.equals(motionOwners.get(head))
                        && !common(owner,motionOwners.get(head),head)
                        || entitySpace.stream().anyMatch(r->r.contains(head)))
                    throw hard("Motion of "+owner+" blocked at "+head.key()+conflict(c.origin(),head,
                            oldHead==null && motionOwners.containsKey(head)));
                motionOwners.put(head,owner);
                motion.add(head);
                runtime=include(runtime,head);
            }
        }
        Port port(String name) {
            Port p=ports.get(name);
            if (p==null) throw hard("Unknown port " + name);
            return p;
        }
        void fits(Region box, String reason) {
            if (box!=null && runtime!=null && (!box.contains(runtime.min()) || !box.contains(runtime.max()))) {
                throw hard(reason + " requires " + runtime.min().key() + ".." + runtime.max().key()
                        + " outside " + box.min().key() + ".." + box.max().key());
            }
        }
        static Region include(Region r, Pos p) { return r==null ? new Region(p,p) : r.plus(p); }
    }

    private record Candidate(Blueprint bp, Map<String,Double> scores) {}
    private record Physical(Pos pos,String block,Map<String,String> state,String owner) {}
    private record Signature(Site site,Part part,Map<String,Port> ports,Map<String,Transform> transforms,
                             List<Physical> cells,Map<String,Connectors.Plan> media,String entities,String tiles,String selected) {}
    private final Layout layout;
    private final WorkBudget work;
    private final Blueprint parent;
    private final Feedback feedback;
    private final Set<String> rewire;
    private final Map<String,Pose> previous=new LinkedHashMap<>();
    private final List<Candidate> candidates=new ArrayList<>();
    private final Set<Signature> seen=new HashSet<>();
    private final Set<String> diagnostics=new LinkedHashSet<>();
    private boolean uncertain;

    PlacementSearch(Layout layout,WorkBudget work,Blueprint parent,Feedback feedback) {
        this(layout,work,parent,feedback,feedback==null?Set.of():Set.of(feedback.network()));
    }
    PlacementSearch(Layout layout,WorkBudget work,Blueprint parent,Feedback feedback,Set<String> rewire) {
        this.layout=layout; this.work=work; this.parent=parent; this.feedback=feedback; this.rewire=Set.copyOf(rewire);
        if (parent!=null) {
            JsonObject info=parent.metadata().getAsJsonObject("layout");
            if (info==null || !info.has("specId") || !layout.specId.equals(info.get("specId").getAsString())) {
                throw new IllegalArgumentException("Parent is not bound to this specification");
            }
            work.resume(Json.GSON.fromJson(info.get("work"),WorkBudget.Progress.class));
            info.getAsJsonObject("placements").entrySet().forEach(e->previous.put(e.getKey(),Json.GSON.fromJson(e.getValue(),Pose.class)));
        }
    }

    Result solve() {
        try {
            List<Site> sites=layout.sites.isEmpty() ? List.of(new Site("local",Map.of(),Set.of())) : layout.sites;
            for (Site site:sites) {
                try {
                    if (parent!=null && !site.id().equals(parent.metadata().getAsJsonObject("layout").get("site").getAsString())) continue;
                    World base=prepare(site);
                    boolean expand=parent==null && layout.bounds==null && layout.instances.values().stream()
                            .anyMatch(i->i.anchors==null && i.relative==null && i.dock==null && i.inside==null);
                    int reach=0, prior=candidates.size();
                    do {
                        work.spend(WIDEN,"placement shell " + reach);
                        search(base,reach);
                        if (!expand || prior!=candidates.size()) break;
                        reach = reach==0 ? 1 : reach*2;
                    } while (true);
                } catch (Conflict e) { reject(e); }
            }
        } catch (WorkBudget.Stop stop) {
            return result(stop.cancelled() ? Status.CANCELLED : Status.BUDGET_EXHAUSTED,stop.getMessage());
        }
        if (!candidates.isEmpty()) return result(Status.STATIC_OK,"physical checks passed for " + candidates.size() + " distinct candidate(s)");
        return result(uncertain ? Status.SEARCH_STALLED : Status.NO_SOLUTION,
                diagnostics.isEmpty() ? "No admissible placement" : diagnostics.iterator().next());
    }

    private void reject(Conflict e) {
        uncertain|=e.heuristic;
        diagnostics.add(e.getMessage());
    }

    private World prepare(Site site) {
        World w=new World(site);
        w.links=layout.links;
        w.claims=layout.claims;
        w.profile=layout.profile;
        for(Cell c:layout.fixedCells) {
            work.spend(PLACEMENT,"lock manual cell");
            w.add(c,c.owner());
        }
        w.tiles.addAll(layout.fixedTiles);
        for(var fixed:layout.fixedEntities) {
            work.spend(PLACEMENT,"lock manual entity");
            placeEntity(w,null,null,fixed,fixed.get("owner").getAsString());
        }
        for (var rule:layout.requirements.entrySet()) {
            Boolean fact=site.facts().get(rule.getKey());
            if (fact==null) w.unknown.add("site." + rule.getKey());
            else if (!fact.equals(rule.getValue())) throw hard("Site " + site.id() + " violates " + rule);
        }
        for (Reserved r:layout.reserved) {
            Source origin=new Source("<layout>",1,1,0,0,layout.name,r.reason(),List.of(layout.name,r.reason()));
            for (Pos p:dev.rsl.space.Region.box(r.box().min(),r.box().max())) {
                work.spend(PLACEMENT,r.reason());
                w.add(new Cell(Blueprint.MAIN,p,Blueprint.RESERVED,Map.of(),r.reason(),Map.of("block",origin)),r.reason());
            }
        }
        w.fits(layout.bounds,"reserved motion");
        return w;
    }

    private void search(World w,int reach) {
        if (w.poses.size()==layout.instances.size()) {
            work.spend(ITERATION,"evaluate placement");
            materialize(w);
            return;
        }
        Instance next=layout.instances.values().stream().filter(i->!w.poses.containsKey(i.id))
                .filter(i->i.relative==null || w.poses.containsKey(i.relative))
                .filter(i->i.dock==null || w.ports.containsKey(i.dock.fixed()))
                .min(Comparator.comparingDouble(this::options)).orElseThrow(()->hard("Unresolved or cyclic placement dependency"));
        Pose restored=previous.get(next.id);
        for (int implementation=0;implementation<next.choices.size();implementation++) {
            Blueprint bp=next.choices.get(implementation);
            if (restored!=null && implementation!=restored.implementation()) continue;
            if (bp.parts().size()!=1 || !bp.profileId().equals(layout.profileId)) throw hard("Part or target mismatch for " + next.id);
            for (int yaw:next.turns) {
                if (restored!=null && yaw!=restored.yaw()) continue;
                Transform rotation=transform(next,bp,Pos.ZERO,yaw);
                Region domain=domain(w,next,bp,rotation,reach,restored);
                if (domain==null) continue;
                LinkedHashSet<Pos> preferred=new LinkedHashSet<>();
                if (next.at!=null) preferred.add(next.at);
                for (Link link:layout.links) {
                    String other,local;
                    if (owner(link.to()).equals(next.id)) { other=link.from(); local=local(link.to()); }
                    else if (owner(link.from()).equals(next.id)) { other=link.to(); local=local(link.from()); }
                    else continue;
                    Port attached=w.ports.get(other);
                    if (attached==null) continue;
                    for (Port p:bp.ports()) if (p.name().equals(local)) preferred.add(attached.outside().sub(rotation.at(p.pos())));
                }
                for (Pos at:preferred) if (domain.contains(at) && attempt(w,next,new Pose(at,yaw,implementation),reach)) return;
                var points=dev.rsl.space.Region.box(domain.min(),domain.max());
                if(next.exactAnchors!=null)points=points.intersect(next.exactAnchors);
                for (Pos at:points) {
                    if (preferred.contains(at)) continue;
                    if (attempt(w,next,new Pose(at,yaw,implementation),reach)) return;
                }
            }
        }
    }

    private boolean attempt(World w,Instance i,Pose pose,int reach) {
        work.spend(PLACEMENT,"place " + i.id);
        int before=candidates.size();
        try {
            World branch=place(w,i,pose);
            search(branch,reach);
            if (!layout.allPlacements && layout.objectives.isEmpty() && candidates.size()>before) return true;
        } catch (Conflict e) { reject(e); }
        work.spend(BACKTRACK,"backtrack " + i.id);
        return false;
    }
    private double options(Instance i) {
        long domain=i.relative!=null || i.dock!=null ? 1 : i.exactAnchors!=null?i.exactAnchors.size():i.anchors!=null ? i.anchors.volume()
                : i.inside!=null ? i.inside.volume() : layout.bounds!=null ? layout.bounds.volume() : Long.MAX_VALUE;
        return ((double)domain)*i.turns.size()*i.choices.size();
    }
    private Region domain(World w,Instance i,Blueprint bp,Transform rotation,int reach,Pose restored) {
        Pos fixed=restored==null ? null : restored.at();
        if (i.relative!=null) fixed=w.poses.get(i.relative).at().add(w.transforms.get(i.relative).vector(i.offset));
        if (i.dock!=null) {
            Port a=w.port(i.dock.fixed());
            Port b=bp.port(local(i.dock.moving()));
            if (!Pos.dir(rotation.direction(b.face())).equals(Pos.dir(a.face()).scale(-1))) {
                diagnostics.add("Dock faces do not oppose " + a.name() + " and " + b.name());
                return null;
            }
            Pos aligned=a.outside().sub(rotation.at(b.pos()));
            if (fixed!=null && !fixed.equals(aligned)) { diagnostics.add("Conflicting dock " + i.id); return null; }
            fixed=aligned;
        }
        if (fixed!=null) {
            if (i.anchors!=null && !i.anchors.contains(fixed)) { diagnostics.add("Anchor outside allowed range for " + i.id); return null; }
            return new Region(fixed,fixed);
        }
        if (i.anchors!=null) return i.anchors;
        Region box=i.inside!=null ? i.inside : layout.bounds;
        if (box!=null) {
            Region local=envelope(bp,rotation,true);
            Pos low=box.min().sub(local.min()), high=box.max().sub(local.max());
            if (low.x()>high.x() || low.y()>high.y() || low.z()>high.z()) {
                diagnostics.add("No room for " + i.id + " up " + rotation.direction("+Y") + " forward " + rotation.direction("+Z")
                        + ": requires " + local.max().sub(local.min()).add(1,1,1).key()
                        + ", available " + box.max().sub(box.min()).add(1,1,1).key()
                        + " in " + box.min().key() + ".." + box.max().key());
                return null;
            }
            return new Region(low,high);
        }
        Region known=w.runtime==null ? new Region(Pos.ZERO,Pos.ZERO) : w.runtime;
        return new Region(known.min().add(-reach,-reach,-reach),known.max().add(reach,reach,reach));
    }
    private static Transform transform(Instance instance,Blueprint bp,Pos at,int yaw) {
        Transform rotation;
        if(yaw<0)rotation=Transform.rotations().get(-1-yaw);
        else {
            String forward=switch (yaw) { case 0 -> "+Z"; case 90 -> "-X"; case 180 -> "-Z"; case 270 -> "+X"; default -> throw new AssertionError(); };
            rotation=Transform.placement(Pos.ZERO,Pos.ZERO,"+Y",forward,null);
        }
        Transform basis=rotation.compose(instance.basis);
        return new Transform(basis.xAxis(),basis.yAxis(),basis.zAxis(),at.sub(basis.vector(bp.parts().getFirst().anchor())));
    }
    private static Region entityBounds(JsonObject entity) {
        if(!entity.has("width")||!entity.has("height")||!entity.get("pos").isJsonObject())return null;
        var area=dev.rsl.space.SpatialRules.entityBounds(entity);
        return new Region(area.min(),area.max());
    }
    /** Rotate continuous positions before deriving an upright entity's occupied half-open interval. */
    private static Region envelope(Blueprint bp,Transform t,boolean running) {
        Part part=bp.parts().getFirst();
        Region result=bp.metadata().has("entityOnly")&&bp.metadata().get("entityOnly").getAsBoolean()?null:
                running?Region.of(t.at(part.runMin()),t.at(part.runMax())):Region.of(t.at(part.min()),t.at(part.max()));
        for(JsonObject e:bp.entities()) {
            var placed=move(e,t,false);
            Region shape=entityBounds(placed);
            if(shape!=null)result=result==null?shape:result.plus(shape);
            if(running)for(String key:List.of("travel","clearance"))if(placed.has(key)) {
                var area=Json.GSON.fromJson(placed.get(key),dev.rsl.space.Region.class);
                if(area.isEmpty())continue;
                var sweep=new Region(area.min(),area.max());
                result=result==null?sweep:result.plus(sweep);
            }
        }
        if(result==null)throw hard("Missing entity shape for "+bp.name());
        return result;
    }
    private World place(World old,Instance instance,Pose pose) {
        Blueprint bp=instance.choices.get(pose.implementation());
        String key=instance.id;
        if(instance.exactAnchors!=null && !instance.exactAnchors.contains(pose.at()))
            throw hard(key+" anchor outside allowed region at "+pose.at().key());
        Part part=bp.parts().getFirst();
        if (old.dimension!=null && !old.dimension.equals(part.dimension())) throw hard("Cannot wire across dimensions " + key);
        Transform t=transform(instance,bp,pose.at(),pose.yaw());
        Region runtime=envelope(bp,t,true);
        if (instance.inside!=null && (!instance.inside.contains(runtime.min()) || !instance.inside.contains(runtime.max()))) {
            throw hard(key + " requires " + runtime.min().key() + ".." + runtime.max().key() + " outside " + instance.inside);
        }
        if(instance.exactInside!=null && bp.metadata().has("fixedBounds")) {
            var fixed=Json.GSON.fromJson(bp.metadata().get("fixedBounds"),dev.rsl.space.Region.class).transform(t);
            var conflict=fixed.subtract(instance.exactInside);
            if(!conflict.isEmpty())throw hard(key+" declared size outside allowed region at "+conflict.min().key());
        }
        World w=new World(old);
        w.dimension=part.dimension();
        w.poses.put(key,pose);
        w.transforms.put(key,t);
        if(layout.claims!=null) {
            try { layout.claims.check(w.transforms); }
            catch(IllegalArgumentException ex) { throw hard(ex.getMessage()); }
        }
        Region initial=envelope(bp,t,false);
        w.initial=w.initial==null ? initial : w.initial.plus(initial);
        w.runtime=w.runtime==null ? runtime : w.runtime.plus(runtime);
        w.fits(layout.bounds,key);
        for (Port p:bp.ports()) {
            String name=key + "." + p.name();
            w.ports.put(name,new Port(name,p.direction(),p.type(),Blueprint.MAIN,t.at(p.pos()),t.direction(p.face()),
                    key,p.aggregate(),p.lane(),p.readonly()));
        }
        for (Cell c:bp.cells()) {
            if(layout.claims!=null && layout.claims.omitted(key,c.pos()))continue;
            Map<String,String> state=rotate(key,c,t);
            String owner=c.owner()==null || c.owner().isEmpty() ? key : prefix(key,c.owner());
            Map<String,Source> sources=new LinkedHashMap<>();
            c.sources().forEach((field,s)->{
                var chain=new ArrayList<>(s.chain());
                chain.add(key + " at " + pose.at().key() + " up " + t.direction("+Y")+" forward "+t.direction("+Z"));
                sources.put(rotateKey(field,t),new Source(s.file(),s.line(),s.column(),s.start(),s.end(),
                        prefix(key,s.path()),s.reason(),chain));
            });
            var placed=new Cell(Blueprint.MAIN,t.at(c.pos()),c.block(),state,owner,sources);
            if(instance.exactInside!=null) {
                if(!instance.exactInside.contains(placed.pos()))
                    throw hard(key+" cell outside allowed region at "+placed.pos().key());
                for(var p:dev.rsl.space.SpatialRules.motionEnvelope(placed))if(!instance.exactInside.contains(p))
                    throw hard(key+" motion outside allowed region at "+p.key());
            }
            w.add(placed,key);
        }
        for(JsonObject entity:bp.entities())placeEntity(w,old,instance,move(entity,t,false),key);
        for (JsonObject tile:bp.blockEntities()) w.tiles.add(move(tile,t,true));
        w.fits(layout.bounds,key);
        return w;
    }

    /** Lock manual bodies as well as fragment bodies before exploring later placements.
     * A fragment's own track, load and endpoints are checked on its assembled grid. */
    private void placeEntity(World world,World previous,Instance instance,JsonObject placed,String owner) {
        world.entities.add(placed);
        Region box=entityBounds(placed);
        if(box!=null) {
            for(var p:dev.rsl.space.Region.box(box.min(),box.max())) {
                work.spend(REGION,"entity "+owner+" body");
                checkEntityPoint(world,previous,instance,p,"body");
            }
            world.entitySpace.add(box);
            world.initial=world.initial==null?box:world.initial.plus(box);
            world.runtime=world.runtime==null?box:world.runtime.plus(box);
        }
        for(String field:List.of("travel","clearance"))if(placed.has(field)) {
            var area=Json.GSON.fromJson(placed.get(field),dev.rsl.space.Region.class);
            for(var p:area) {
                work.spend(REGION,"entity "+owner+" "+field);
                checkEntityPoint(world,previous,instance,p,field);
                world.motion.add(p);
                world.motionOwners.put(p,owner);
                world.runtime=World.include(world.runtime,p);
            }
        }
    }

    private static void checkEntityPoint(World world,World previous,Instance instance,Pos p,String field) {
        if(world.site.occupied().contains(p))throw hard("Entity "+field+" overlaps site at "+p.key());
        if(instance==null)return;
        if(instance.exactInside!=null && !instance.exactInside.contains(p))
            throw hard(instance.id+" entity "+field+" outside allowed region at "+p.key());
        var other=previous.cells.get(p);
        boolean blocked=other!=null && ("clearance".equals(field)
                ?!Blueprint.AIR.equals(other.block()):!SpatialRules.traversable(world.profile,other));
        boolean sweep=previous.motion.contains(p);
        if(!"body".equals(field)) {
            if(blocked && Blueprint.RESERVED.equals(other.block()) && world.common(instance.id,previous.root.get(p),p))blocked=false;
            if(sweep && world.common(instance.id,previous.motionOwners.get(p),p))sweep=false;
        }
        if(blocked || sweep || previous.entitySpace.stream().anyMatch(r->r.contains(p)))
            throw hard("Entity "+instance.id+" "+field+" overlaps "+previous.root.getOrDefault(p,"site, entity or motion")+" at "+p.key());
    }
    private static JsonObject move(JsonObject item,Transform t,boolean block) {
        if(block && item.has("pos") && item.get("pos").isJsonObject()) {
            JsonObject transformed=dev.rsl.space.SpatialRules.transformBlockEntity(item,t);
            transformed.addProperty("part",Blueprint.MAIN);
            return transformed;
        }
        if (!block && item.has("pos") && item.get("pos").isJsonObject() && item.has("nbt")) {
            JsonObject transformed=dev.rsl.space.SpatialRules.transformEntity(item,t);
            transformed.addProperty("part",Blueprint.MAIN);
            return transformed;
        }
        JsonObject result=item.deepCopy();
        result.addProperty("part",Blueprint.MAIN);
        if (!item.has("pos")) return result;
        if (item.get("pos").isJsonArray()) {
            JsonArray arr=item.getAsJsonArray("pos");
            if (block) {
                Pos p=t.at(new Pos(arr.get(0).getAsInt(),arr.get(1).getAsInt(),arr.get(2).getAsInt()));
                result.add("pos",Json.GSON.toJsonTree(new int[]{p.x(),p.y(),p.z()}));
            } else result.add("pos",Json.GSON.toJsonTree(t.point(arr.get(0).getAsDouble(),arr.get(1).getAsDouble(),arr.get(2).getAsDouble())));
        } else {
            JsonObject p=item.getAsJsonObject("pos");
            if (block) result.add("pos",Json.GSON.toJsonTree(t.at(Json.GSON.fromJson(p,Pos.class))));
            else {
                double[] coords=t.point(p.get("x").getAsDouble(),p.get("y").getAsDouble(),p.get("z").getAsDouble());
                result.add("pos",Json.obj("x",coords[0],"y",coords[1],"z",coords[2]));
            }
        }
        return result;
    }
    private static String prefix(String key,String local) {
        return key.equals(local)||local.startsWith(key+".") ? local : key + "." + local;
    }
    private Map<String,String> rotate(String owner,Cell c,Transform t) {
        if(layout.cellOrientation!=null) {
            try { return layout.cellOrientation.resolve(owner,c,t); }
            catch(IllegalArgumentException e) { throw hard(e.getMessage()); }
        }
        if (!c.material() || t.xAxis().equals(Transform.IDENTITY.xAxis())&&t.yAxis().equals(Transform.IDENTITY.yAxis())
                &&t.zAxis().equals(Transform.IDENTITY.zAxis())) return c.state();
        if (layout.profile!=null) {
            try { return layout.profile.transform(c.block(),c.state(),t::vector); }
            catch (IllegalArgumentException e) { throw hard(e.getMessage()); }
        }
        var state=new LinkedHashMap<String,String>();
        c.state().forEach((k,v)->state.put(rotateKey(k,t),switch(k) {
            case "facing" -> rotateKey(v,t);
            case "axis" -> t.direction("+"+v.toUpperCase(Locale.ROOT)).substring(1).toLowerCase(Locale.ROOT);
            default -> v;
        }));
        return state;
    }
    private static String rotateKey(String k,Transform t) {
        if (!Set.of("north","south","west","east").contains(k)) return k;
        return switch (t.direction(k)) {case "+X" -> "east"; case "-X" -> "west"; case "+Z" -> "south"; default -> "north";};
    }

    private void materialize(World placed) {
        LayoutWires.Routed routed=new LayoutWires(layout,work,parent,feedback,rewire).route(placed);
        World w=routed.world();
        w.fits(layout.bounds,"generated routing");
        // A still-nested assembly may receive another turn or adjacent supports from its parent.
        // Network audits run at this level. Structure checks run on the installed union.
        if(layout.profile!=null && !layout.nestedAssembly) {
            var issue=dev.rsl.space.SpatialRules.validateStructure(layout.profile,w.cells.values(),layout.supportFixtures);
            if(issue!=null)throw hard(issue.code()+" "+issue.cell().pos().key()+" "+issue.detail());
        }
        List<Port> ports=new ArrayList<>();
        for (var entry:layout.exposed.entrySet()) {
            Port p=w.port(entry.getValue());
            ports.add(new Port(entry.getKey(),p.direction(),p.type(),p.part(),p.pos(),p.face(),p.owner(),
                    p.aggregate(),p.lane(),p.readonly()));
        }
        if (parent!=null && !ports.equals(parent.ports())) throw hard("Repair changed exposed ports");
        Region initial=w.initial!=null ? w.initial : w.runtime;
        if (initial==null) throw hard("No physical region for " + layout.name);
        var part=new Part(Blueprint.MAIN,w.dimension==null ? "minecraft:overworld" : w.dimension,
                Pos.ZERO,initial.min(),initial.max(),w.runtime.min(),w.runtime.max());
        List<Cell> cells=new ArrayList<>(w.cells.values());
        // The order in which trees were solved or recovered must not renumber obligations.
        var declarations=new LinkedHashMap<String,Integer>();
        for(Link link:layout.links)declarations.putIfAbsent(LayoutWires.routeOwner(link.from()),declarations.size());
        if(!declarations.isEmpty())cells.sort(Comparator.comparingInt(c->declarations.getOrDefault(c.owner(),-1)));
        var measured=new PlacementMetrics(List.of(part),cells,layout.metricScope);
        if(!layout.hardMetrics.isEmpty())measured.filter(layout.hardMetrics);
        Map<String,Double> scores=new LinkedHashMap<>();
        measured.at(layout.metricScope,Blueprint.MAIN).forEach((key,value)->scores.put(key,value.doubleValue()));
        scores.put("volume",(double)initial.volume());
        scores.put("materials",(double)cells.stream().filter(Cell::material).count());
        scores.put("repeaters",(double)cells.stream().filter(c->c.block().equals("minecraft:repeater")).count());
        scores.put("delay",(double)routed.maxGt());
        scores.put("latency",(double)routed.maxGt());
        scores.put("wire",(double)cells.stream().filter(c->c.block().equals("minecraft:redstone_wire")).count());
        for(var group:layout.preferences)for(var term:group.terms())if(!term.aggregate().isEmpty()) {
            Long total=null;
            for(String child:layout.instances.keySet()) {
                var value=measured.at(child,Blueprint.MAIN).get(term.metric());
                if(value==null)throw hard("Unmeasured objective "+term.metric()+" for "+child);
                total=total==null?value:term.aggregate().equals("sum")?Math.addExact(total,value):Math.max(total,value);
            }
            if(total!=null)scores.put(term.name(),total.doubleValue());
        }
        for (String term:layout.objectives.keySet()) if (!scores.containsKey(term)) throw hard("Unknown objective " + term);
        // Domains and hard constraints are common to this search, but a selected implementation can
        // carry different restrictions, including on otherwise identical installed cells.
        var selected=new JsonObject();
        w.poses.forEach((name,pose)->selected.add(name,
                CandidateReuse.conditions(layout.instance(name).choices.get(pose.implementation()))));
        // With one site, first-feasible search unwinds at its first accepted
        // layout. Only multi-solution and repair searches can revisit it.
        if (layout.allPlacements || !layout.objectives.isEmpty() || layout.sites.size()>1 || parent!=null) {
            Signature signature=new Signature(w.site,part,Map.copyOf(w.ports),Map.copyOf(w.transforms),cells.stream()
                    .map(c->new Physical(c.pos(),c.block(),c.state(),c.owner())).sorted(Comparator.comparing(Physical::pos)).toList(),
                    Map.copyOf(w.media),CandidateReuse.records(w.entities),CandidateReuse.records(w.tiles),CandidateReuse.key(selected));
            if (!seen.add(signature)) return;
        }
        JsonObject info=Json.obj("placements",w.poses,"ports",w.ports,"site",w.site.id(),"facts",w.site.facts(),
                "bounds",layout.bounds,"exposed",layout.exposed,"latencies",layout.latencies,"reserved",layout.reserved,
                "links",layout.links,"timing",routed.evidence(),"estimates",scores,"measurements",Map.of(),"unknown",w.unknown,
                "priority",layout.order,"objectives",layout.objectives,"specId",layout.specId);
        if (!w.media.isEmpty()) info.add("media",Json.GSON.toJsonTree(w.media));
        if(w.reuse!=null)info.add("incrementalRoutes",w.reuse);
        var domains=new JsonObject();
        layout.instances.forEach((name,i)->domains.add(name,Json.obj("anchors",i.anchors,"inside",i.inside,
                "anchorRegion",i.exactAnchors,"placementRegion",i.exactInside,
                "turns",i.turns,"basis",i.basis,"relative",i.relative,"offset",i.offset,"dock",i.dock,
                "choices",i.choices.stream().map(Blueprint::designId).toList())));
        info.add("domains",domains);
        info.add("selectedConditions",selected);
        info.add("requirements",Json.GSON.toJsonTree(layout.requirements));
        info.add("occupied",Json.GSON.toJsonTree(new TreeSet<>(w.site.occupied())));
        info.add("motion",Json.GSON.toJsonTree(new TreeSet<>(w.motion)));
        if(!w.sharedMotion.isEmpty())info.add("sharedMotion",Json.GSON.toJsonTree(w.sharedMotion));
        info.add("connectorChoices",Json.GSON.toJsonTree(layout.using));
        if(!layout.fixedCells.isEmpty())info.add("manual",Json.GSON.toJsonTree(layout.fixedCells));
        info.add("transforms",Json.GSON.toJsonTree(w.transforms));
        if (!layout.scales.isEmpty()) info.add("scales",Json.GSON.toJsonTree(layout.scales));
        if (!layout.maximize.isEmpty()) info.add("maximize",Json.GSON.toJsonTree(layout.maximize));
        if (feedback!=null) {
            List<Pos> diff=new ArrayList<>();
            Map<Pos,Cell> previousCells=new LinkedHashMap<>();
            for (Cell c:parent.cells()) previousCells.put(c.pos(),c);
            Set<Pos> all=new TreeSet<>(previousCells.keySet());
            all.addAll(w.cells.keySet());
            Set<Pos> touchedSections=new TreeSet<>();
            Set<String> authorized=new HashSet<>();
            for(String name:rewire)authorized.add(LayoutWires.routeOwner(name));
            for (Pos p:all) {
                Cell old=previousCells.get(p), now=w.cells.get(p);
                if (old!=null && now!=null && old.block().equals(now.block()) && old.state().equals(now.state())) continue;
                if (old!=null && !authorized.contains(old.owner()) || now!=null && !authorized.contains(now.owner())) {
                    throw hard("Repair escapes authorized network at " + p.key());
                }
                diff.add(p);
                touchedSections.add(new Pos(p.x()>>4,p.y()>>4,p.z()>>4));
            }
            if (diff.isEmpty()) throw stalled("No distinct physical repair");
            info.add("repair",Json.obj("feedback",feedback,"changedCells",diff,"changedSections",touchedSections,
                    "rerouted",new TreeSet<>(rewire),"rechecked",layout.links.stream().map(Link::to).toList()));
            // Keep unchanged cell indices stable so the archive can reuse entire origin sections.
            cells=retainIndices(parent.cells(),w.cells);
        }
        // A child or partition is still an input to assembly. Charge the complete machine once.
        if(!layout.partialLayout)work.spend(CANDIDATE,"accept physical layout");
        info.add("atGeneration",Json.GSON.toJsonTree(work.progress()));
        JsonObject metadata=Json.obj("layout",info);
        if (w.poses.size()==1) {
            var e=w.poses.entrySet().iterator().next();
            Blueprint bp=layout.instance(e.getKey()).choices.get(e.getValue().implementation());
            if (bp.metadata().has("crossbar") && e.getValue().at().equals(Pos.ZERO) && e.getValue().yaw()==0) {
                JsonObject cb=bp.metadata().getAsJsonObject("crossbar").deepCopy();
                WorkBudget.Progress prior=Json.GSON.fromJson(cb.get("work"),WorkBudget.Progress.class);
                if (prior.used()<=work.used()) cb.add("work",Json.GSON.toJsonTree(work.progress()));
                metadata.add("crossbar",cb);
            }
        }
        var bp=new Blueprint(Json.id("candidate"),layout.designId,layout.profileId,layout.name,List.of(part),cells,ports,
                w.entities,w.tiles,metadata);
        candidates.add(new Candidate(bp,scores));
    }

    private static List<Cell> retainIndices(List<Cell> before,Map<Pos,Cell> now) {
        List<Cell> out=new ArrayList<>(before);
        Map<Pos,Cell> left=new LinkedHashMap<>(now);
        Deque<Integer> holes=new ArrayDeque<>();
        for (int i=0;i<before.size();i++) {
            Cell value=left.remove(before.get(i).pos());
            if (value==null) holes.add(i);
            else if (!before.get(i).equals(value)) out.set(i,value);
        }
        for (Cell value:left.values()) {
            if (holes.isEmpty()) out.add(value);
            else out.set(holes.removeFirst(),value);
        }
        while (!holes.isEmpty()) out.remove((int)holes.removeLast());
        return out;
    }
    private Result result(Status status,String reason) {
        List<Candidate> ranked=new ArrayList<>(candidates);
        if (ranked.size()>1 && !layout.objectives.isEmpty()) {
            if(!layout.preferences.isEmpty()) {
                if(layout.preferences.stream().anyMatch(group->group.mode()==Order.PARETO)) {
                    if(!layout.allPlacements)
                        ranked.removeIf(c->candidates.stream().anyMatch(other->compare(other,c)==-1));
                } else ranked.sort(this::compare);
            } else if (layout.order==Order.PARETO) {
                ranked.removeIf(c->candidates.stream().anyMatch(other->dominates(other,c)));
            } else if (layout.order==Order.WEIGHTED) {
                Map<String,DoubleSummaryStatistics> ranges=new HashMap<>();
                for (String key:layout.objectives.keySet()) {
                    ranges.put(key,ranked.stream().mapToDouble(c->c.scores.get(key)).summaryStatistics());
                }
                ranked.sort(Comparator.comparingDouble(c->{
                    double cost=0;
                    for (var term:layout.objectives.entrySet()) {
                        var range=ranges.get(term.getKey());
                        double scale=layout.scales.getOrDefault(term.getKey(),range.getMax()-range.getMin());
                        if (scale>0) cost+=term.getValue()*direction(term.getKey())*(c.scores.get(term.getKey())-range.getMin())/scale;
                    }
                    return cost;
                }));
            } else {
                Comparator<Candidate> comparator=(a,b)->0;
                for (String key:layout.objectives.keySet()) comparator=comparator.thenComparingDouble(c->direction(key)*c.scores.get(key));
                ranked.sort(comparator);
            }
        }
        List<Blueprint> alternatives=ranked.stream().map(Candidate::bp).toList();
        var frontier=ranked.stream().map(c->Json.obj("candidateId",c.bp.candidateId(),"estimates",c.scores,
                "site",c.bp.metadata().getAsJsonObject("layout").get("site"),
                "placements",c.bp.metadata().getAsJsonObject("layout").get("placements"))).toList();
        for (Blueprint item:alternatives) {
            var info=item.metadata().getAsJsonObject("layout");
            if(item==alternatives.getFirst() && alternatives.size()>1)info.add("ranking",Json.GSON.toJsonTree(frontier));
            info.add("work",Json.GSON.toJsonTree(work.progress()));
            info.addProperty("outcome",status.name());
            info.addProperty("physicalCandidates",candidates.size());
        }
        return new Result(status,alternatives.isEmpty()?null:alternatives.getFirst(),reason,alternatives,
                work.progress(),List.copyOf(diagnostics));
    }
    private int compare(Candidate a,Candidate b) {
        for(var group:layout.preferences) {
            int sign=group.compare(a.scores,b.scores);
            if(sign!=0)return sign;
        }
        return 0;
    }
    private boolean dominates(Candidate a,Candidate b) {
        boolean better=false;
        for (String key:layout.objectives.keySet()) {
            int compare=direction(key)*Double.compare(a.scores.get(key),b.scores.get(key));
            if (compare>0) return false;
            if (compare<0) better=true;
        }
        return better;
    }
    private int direction(String key) { return layout.maximize.contains(key) ? -1 : 1; }
}
