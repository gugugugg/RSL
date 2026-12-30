package dev.rsl.route;

import com.google.gson.JsonObject;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Blueprint.Port;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.logic.PortContracts;
import java.util.*;

import static dev.rsl.route.Layout.*;
import static dev.rsl.route.LayoutWires.*;
import static dev.rsl.route.PlacementSearch.*;

/** Reconstruct connections using final block states. The A* trace never enters this audit. */
final class SignalAudit {
    private static final List<Pos> FACES=java.util.stream.Stream.concat(
            HORIZONTAL.stream(),java.util.stream.Stream.of(UP,DOWN)).toList();
    private record Arrival(int gt,int power,int longestStage) {}
    private record Visit(Pos pos,Arrival arrival) {}
    private record Edge(Pos a,Pos b) {
        static Edge of(Pos a,Pos b) { return a.compareTo(b)<0 ? new Edge(a,b) : new Edge(b,a); }
    }
    private final Layout layout;
    private final World world;
    private final Map<String,List<Link>> trees;
    private final Set<String> sinks;
    private final WorkBudget work;
    private final Set<Edge> allowed=new HashSet<>();

    SignalAudit(Layout layout,World world,Map<String,List<Link>> trees,Set<String> sinks,WorkBudget work) {
        this.layout=layout; this.world=world; this.trees=trees; this.sinks=sinks;
        this.work=work;
    }

    /** Reconstruct the world and contracts from an archive without the original placement search. */
    static Review recheck(Blueprint bp) {
        var info=bp.metadata().getAsJsonObject("layout");
        if (info==null) throw hard("No layout contract on " + bp.candidateId());
        Layout layout=new Layout(bp.name(),bp.designId(),bp.profileId());
        if(bp.metadata().has("supportFaces"))for(var row:bp.metadata().getAsJsonArray("supportFaces")){
            var face=Json.GSON.fromJson(row,dev.rsl.space.SpatialRules.ExternalSupport.class);
            if(face.part().equals(Blueprint.MAIN))layout.externalSupport(face.pos(),face.outside());
        }
        if (info.has("bounds")) layout.bounds=Json.GSON.fromJson(info.get("bounds"),Region.class);
        for (var e:info.getAsJsonObject("exposed").entrySet()) layout.expose(e.getValue().getAsString(),e.getKey());
        layout.latencies.addAll(List.of(Json.GSON.fromJson(info.get("latencies"),Latency[].class)));
        layout.links.addAll(List.of(Json.GSON.fromJson(info.get("links"),Link[].class)));
        if(info.has("connectorChoices"))info.getAsJsonObject("connectorChoices").entrySet()
                .forEach(e->layout.using.put(e.getKey(),e.getValue().getAsString()));
        World w=new World(new Site(info.get("site").getAsString(),Map.of(),Set.of()));
        w.links=layout.links;
        if(info.has("sharedMotion"))for(var row:info.getAsJsonArray("sharedMotion"))
            w.sharedMotion.add(Json.GSON.fromJson(row,SharedMotion.class));
        if (info.has("media")) info.getAsJsonObject("media").entrySet()
                .forEach(e->w.media.put(e.getKey(),Json.GSON.fromJson(e.getValue(),Connectors.Plan.class)));
        info.getAsJsonObject("ports").entrySet().forEach(e->w.ports.put(e.getKey(),Json.GSON.fromJson(e.getValue(),Port.class)));
        var owners=info.getAsJsonObject("placements").keySet().stream().sorted(Comparator.comparingInt(String::length).reversed()).toList();
        var part=bp.part(Blueprint.MAIN);
        Region initial=new Region(part.min(),part.max()), runtime=new Region(part.runMin(),part.runMax());
        for (Cell c:bp.cells()) {
            if (!runtime.contains(c.pos()) || c.material() && !initial.contains(c.pos())) throw hard("Declared bounds omit " + c.pos().key());
            String root=owners.stream().filter(s->c.owner().equals(s) || c.owner().startsWith(s+".")).findFirst().orElse(c.owner());
            w.add(c,root);
        }
        for(var entity:bp.entities())if(entity.has("width")&&entity.has("height")&&entity.get("pos").isJsonObject()) {
            var box=dev.rsl.space.SpatialRules.entityBounds(entity);
            if(!initial.contains(box.min())||!initial.contains(box.max()))throw hard("Entity extends outside its initial bounds");
            w.runtime=w.runtime==null?new Region(box.min(),box.max()):w.runtime.plus(box.min()).plus(box.max());
            for(String field:List.of("travel","clearance"))if(entity.has(field)) {
                for(var p:Json.GSON.fromJson(entity.get(field),dev.rsl.space.Region.class)) {
                    if(!runtime.contains(p))throw hard("Entity "+field+" outside runtime bounds at "+p.key());
                    var cell=w.cells.get(p);
                    if(cell!=null && cell.material() && cell.owner().startsWith("connect["))
                        throw hard(cell.owner()+" obstructs entity "+field+" at "+p.key());
                    w.runtime=w.runtime.plus(p);
                }
            }
        }
        if(info.has("manual"))for(var cell:Json.GSON.fromJson(info.get("manual"),Cell[].class)) {
            if(!cell.equals(w.cells.get(cell.pos())))throw hard("Manual cell changed at "+cell.pos().key());
        }
        if(info.has("unknown"))for(var note:info.getAsJsonArray("unknown"))w.unknown.add(note.getAsString());
        w.fits(layout.bounds,"readback");
        for (var region:Json.GSON.fromJson(info.get("reserved"),Reserved[].class)) {
            for (Pos p:dev.rsl.space.Region.box(region.box().min(),region.box().max())) {
                Cell c=w.cells.get(p);
                if (c==null || !Blueprint.RESERVED.equals(c.block())) throw hard("Missing " + region.reason() + " at " + p.key());
            }
        }
        for (var e:layout.exposed.entrySet()) {
            Port actual=bp.port(e.getKey()), expected=w.port(e.getValue());
            if (!expected.pos().equals(actual.pos()) || !expected.face().equals(actual.face())
                    || !expected.direction().equals(actual.direction()) || !expected.type().equals(actual.type())) {
                throw hard("Mismatched external port " + e.getKey());
            }
        }
        Map<String,List<Link>> trees=new LinkedHashMap<>();
        Set<String> sinks=new HashSet<>();
        for (Link link:layout.links) {
            if (!w.media.containsKey(link.to())) trees.computeIfAbsent(link.from(),k->new ArrayList<>()).add(link);
            if (!sinks.add(link.to())) throw hard("Multiple drivers for " + link.to());
        }
        WorkBudget active=WorkBudget.current();
        Routed checked=new SignalAudit(layout,w,trees,sinks,active==null?new WorkBudget():active).check();
        return new Review(true,"reconstructed from final cells",checked.evidence(),List.copyOf(w.unknown));
    }

    private JsonObject contract(Link link) {
        var protocol=PortContracts.contract(world.port(link.from()),world.port(link.to()),layout.using.get(link.to()));
        Json.GSON.toJsonTree(link.timing()).getAsJsonObject().entrySet().forEach(t->protocol.add(t.getKey(),t.getValue()));
        return protocol;
    }

    Routed check() {
        int maxGt=0;
        var evidence=Json.obj();
        var drivers=new HashMap<PortContracts.Pin,String>();
        var fanout=new HashMap<String,Integer>();
        for(var link:layout.links)fanout.merge(link.from(),1,Integer::sum);
        for (Link link:layout.links) {
            if(fanout.get(link.from())>link.timing().maxFanout())throw hard("Fanout exceeded "+link.from());
            Port src=world.port(link.from()), dst=world.port(link.to());
            String using=layout.using.get(link.to());
            try { LayoutWires.checkDriver(src,dst,drivers,link,using); }
            catch(IllegalArgumentException ex) { throw hard(ex.getMessage()); }
            var contract=contract(link);
            Connectors.Plan plan=world.media.get(link.to());
            if (plan!=null) {
                if (!src.type().equals(dst.type()) || !src.part().equals(dst.part())) throw hard("Invalid media endpoints " + link.to());
                if(Set.of("comparator-chain","hopper","rail","passage","water-channel","piston-push","aligned-space").contains(plan.implementation())) {
                    try {
                        var renewed=layout.connectors.plan(new Connectors.Request(src,dst,using,world.cells,
                                layout.bounds,link.timing(),work));
                        if(!renewed.equals(plan))throw hard("Changed media geometry "+link.to());
                    } catch(IllegalArgumentException ex) { throw hard("Media endpoints "+link.to()+" "+ex.getMessage()); }
                }
                for (Connectors.Piece piece:plan.pieces()) {
                    Cell cell=world.cells.get(piece.pos());
                    if (cell!=null && piece.role()==Connectors.Role.CLEARANCE && Blueprint.AIR.equals(cell.block())) continue;
                    if (cell==null || !cell.block().equals(piece.block()) || !cell.state().entrySet().containsAll(piece.state().entrySet())) {
                        throw hard("Broken " + plan.implementation() + " " + piece.role() + " at " + piece.pos().key());
                    }
                    if("minecraft:comparator".equals(cell.block())) {
                        Pos side=Pos.dir(cell.state().get("facing")).cross(UP);
                        for(Pos p:List.of(piece.pos().add(side),piece.pos().sub(side))) {
                            Cell other=world.cells.get(p);
                            if(other!=null && (signal(other) || Set.of("minecraft:redstone_block","minecraft:comparator").contains(other.block())))
                                throw hard("Analog side input at "+p.key()+" affects "+link.to());
                        }
                    }
                }
                Integer estimate=plan.estimatedGt();
                if (estimate!=null) {
                    if (estimate<link.timing().earliestGt() || estimate>link.timing().latestGt()) {
                        throw hard("Media delay outside window for " + link.to());
                    }
                    maxGt=Math.max(maxGt,estimate);
                } else if (link.timing().earliestGt()!=0 || link.timing().latestGt()!=Integer.MAX_VALUE) {
                    world.unknown.add("measure delay of "+link.to()+" in ["+link.timing().earliestGt()+","+link.timing().latestGt()+"]gt");
                }
                for (String condition:plan.conditions()) world.unknown.add(link.to() + " " + condition);
                evidence.add(link.to(),Json.obj("driver",link.from(),"implementation",plan.implementation(),
                        "estimatedGt",estimate,"pieces",plan.pieces().size(),"conditions",plan.conditions(),"protocol",contract,
                        "fanout",fanout.get(link.from()),
                        "occupation",plan.pieces().stream().map(Connectors.Piece::pos).toList(),
                        "materials",materials(plan.pieces().stream().map(p->world.cells.get(p.pos())).toList())));
                continue;
            }
            if(contract.has("threshold")) {
                var diode=world.cells.get(src.outside());
                if(diode==null || !DIODE.equals(diode.block()) || !"1".equals(diode.state().get("delay"))
                        || !Pos.dir(src.face()).scale(-1).equals(Pos.dir(diode.state().get("facing"))))
                    throw hard("Threshold(1) requires a one-tick repeater adjacent to "+src.name());
            }
            if (src.outside().equals(dst.pos()) && dst.outside().equals(src.pos())) allowed.add(Edge.of(src.pos(),dst.pos()));
            else {
                String owner=routeOwner(link.from());
                for (Port p:List.of(src,dst)) {
                    if (!owner.equals(world.root.get(p.outside()))) throw stalled("Disconnected terminal " + p.name());
                    allowed.add(Edge.of(p.pos(),p.outside()));
                }
            }
        }
        inspectPhysical();
        for (var group:trees.entrySet()) {
            Port src=world.port(group.getKey());
            int strength=drivenPower(world,sinks,src);
            Map<Pos,Arrival> reachable=propagate(world,src.pos(),strength);
            String expectedOwner=routeOwner(group.getKey());
            List<Cell> installed=world.cells.values().stream().filter(c->expectedOwner.equals(c.owner())).toList();
            for (Cell c:world.cells.values()) {
                if (signal(c) && expectedOwner.equals(c.owner()) && !reachable.containsKey(c.pos())) {
                    throw stalled("Orphan or unpowered segment " + c.pos().key() + " in " + expectedOwner);
                }
            }
            int min=Integer.MAX_VALUE,max=0;
            for (Link link:group.getValue()) {
                Timing timing=link.timing();
                if (group.getValue().size()>timing.maxFanout()) throw hard("Fanout exceeded " + group.getKey());
                Arrival arrival=reachable.get(world.port(link.to()).pos());
                if (arrival==null) throw stalled("Unpowered receiver " + link.to());
                if (arrival.power<timing.minimumPower()) throw stalled("Power " + arrival.power + " at " + link.to()
                        + " (" + world.port(link.to()).pos().key() + "), minimum "+timing.minimumPower());
                if (arrival.longestStage>timing.pulseGt()) throw stalled("Pulse too short for " + link.to());
                if (arrival.gt<timing.earliestGt() || arrival.gt>timing.latestGt()) {
                    throw stalled("Arrival " + arrival.gt + "gt outside window for " + link.to());
                }
                min=Math.min(min,arrival.gt);
                max=Math.max(max,arrival.gt);
                var contract=contract(link);
                evidence.add(link.to(),Json.obj("driver",group.getKey(),"gt",arrival.gt,"power",arrival.power,
                        "protocol",contract,"implementation",contract.has("threshold")?"Threshold(1)":installed.isEmpty()?"direct":"redstone",
                        "occupation",installed.stream().map(Cell::pos).toList(),"materials",materials(installed),
                        "minimumPulseGt",arrival.longestStage,"fanout",fanout.get(link.from())));
            }
            int skew=max-min;
            if (group.getValue().stream().anyMatch(link->skew>link.timing().maxSkewGt())) {
                throw stalled("Branch skew " + skew + "gt exceeds limit for " + group.getKey());
            }
            for (Link link:group.getValue()) evidence.getAsJsonObject(link.to()).addProperty("skewGt",skew);
            maxGt=Math.max(maxGt,max);
        }
        for (Latency latency:layout.latencies) {
            Port src=world.port(layout.exposed.getOrDefault(latency.from(),latency.from()));
            Port dst=world.port(layout.exposed.getOrDefault(latency.to(),latency.to()));
            Arrival arrival=propagate(world,src.pos(),15).get(dst.pos());
            String path=latency.from()+"->"+latency.to();
            if (arrival==null) throw stalled("No proven arrival on " + path);
            if (arrival.gt>latency.limitGt()) {
                if(Semantics.isV4()) {
                    long bound=fixedDelay(src.pos(),dst.pos());
                    if(bound>latency.limitGt())throw hard(path+" needs at least "+bound+
                            "gt in fixed repeaters even with zero-delay links, limit "+latency.limitGt()+"gt");
                }
                throw stalled(path + " took " + arrival.gt + "gt, limit " + latency.limitGt() + "gt");
            }
            evidence.add(path,Json.obj("gt",arrival.gt,"latestGt",latency.limitGt(),"power",arrival.power));
            maxGt=Math.max(maxGt,arrival.gt);
        }
        return new Routed(world,evidence,maxGt);
    }

    // Relax every auto tree to bidirectional links. Ignore strength, direction and
    // headroom, so the bound cannot depend on a detour chosen by the router.
    private long fixedDelay(Pos src,Pos dst) {
        if(!world.media.isEmpty() || !world.entities.isEmpty() || !world.motion.isEmpty()
                || !world.unknown.isEmpty() || !world.site.occupied().isEmpty())return 0;
        work.spend(WorkBudget.Kind.VERIFY,world.cells.size(),"bound fixed repeater delay");
        for(Cell c:world.cells.values()) {
            if(c.material() && !signal(c) && !STONE.equals(c.block()) && !"minecraft:glass".equals(c.block()))return 0;
            if(DIODE.equals(c.block())) {
                // Exclude circuits using a repeater to read or drive a solid block.
                Pos d=Pos.dir(c.state().get("facing"));
                if(!signal(world.cells.get(c.pos().add(d))) || !signal(world.cells.get(c.pos().sub(d))))return 0;
            }
        }
        var jumps=new HashMap<Pos,List<Pos>>();
        for(Link l:layout.links) {
            Pos a=world.port(l.from()).pos(), b=world.port(l.to()).pos();
            jumps.computeIfAbsent(a,k->new ArrayList<>()).add(b);
            jumps.computeIfAbsent(b,k->new ArrayList<>()).add(a);
        }
        record Step(Pos p,long gt) {}
        var open=new PriorityQueue<>(Comparator.comparingLong(Step::gt));
        var seen=new HashSet<Pos>();
        open.add(new Step(src,0));
        while(!open.isEmpty()) {
            Step here=open.remove();
            if(!seen.add(here.p()))continue;
            if(here.p().equals(dst))return here.gt();
            var neighbors=new ArrayList<>(jumps.getOrDefault(here.p(),List.of()));
            for(Pos d:HORIZONTAL)for(int y=-1;y<=1;y++)neighbors.add(here.p().add(d).add(0,y,0));
            for(Pos next:neighbors) {
                Cell cell=world.cells.get(next);
                if(!signal(cell) || seen.contains(next) || world.root.get(next).startsWith("connect["))continue;
                int delay=DIODE.equals(cell.block())?2*Integer.parseInt(cell.state().getOrDefault("delay","1")):0;
                open.add(new Step(next,here.gt()+delay));
            }
        }
        return 0;
    }

    // A redstone block directly powers adjacent dust. Stone can relay a signal
    // from a repeater whose output points into it, including from another net.
    static Cell powerSource(Map<Pos,Cell> grid,Cell neighbor,String owner) {
        if(neighbor==null)return null;
        if("minecraft:redstone_block".equals(neighbor.block()) && !neighbor.owner().equals(owner))return neighbor;
        if(STONE.equals(neighbor.block()))for(Pos d:HORIZONTAL) {
            Cell driver=grid.get(neighbor.pos().add(d));
            if(driver!=null && DIODE.equals(driver.block()) && !driver.owner().equals(owner)
                    && driver.state().containsKey("facing") && d.equals(Pos.dir(driver.state().get("facing"))))return driver;
        }
        return null;
    }

    static String foreignPower(Map<Pos,Cell> grid,Cell wire) {
        for(Pos d:FACES) {
            if(DIODE.equals(wire.block()) && !d.equals(Pos.dir(wire.state().get("facing"))))continue;
            Pos q=wire.pos().add(d);
            Cell driver=powerSource(grid,grid.get(q),wire.owner());
            if(driver!=null)return driver.block()+" "+driver.owner()+" @ "+driver.pos().key()+
                    (q.equals(driver.pos())?"":" through stone @ "+q.key());
        }
        return null;
    }

    private static Map<String,Integer> materials(List<Cell> installed) {
        var counts=new TreeMap<String,Integer>();
        for(var c:installed)if(c!=null && c.material())counts.merge(c.block(),1,Integer::sum);
        return counts;
    }

    private void inspectPhysical() {
        work.spend(WorkBudget.Kind.VERIFY,world.cells.size(),"verify assembled network contacts");
        for (Pos p:world.motion) {
            Cell item=world.cells.get(p);
            if(item!=null && item.owner().startsWith("connect[") && signal(item)) throw hard("Generated wire in piston stroke at " + p.key());
        }
        for (Cell c:world.cells.values()) {
            if (!signal(c)) continue;
            Pos p=c.pos();
            Cell below=world.cells.get(p.add(DOWN));
            boolean external=below==null && (layout.nestedAssembly && !c.owner().startsWith("connect[") ||
                    layout.supportFixtures.contains(new dev.rsl.space.SpatialRules.ExternalSupport(Blueprint.MAIN,p,p.add(DOWN))));
            if (!external && (below==null || !below.material() || signal(below)))
                throw hard("Missing support under " + p.key() + " (" + c.owner() + ")");
            if (external || (!STONE.equals(below.block()) && layout.profile==null))
                world.unknown.add("support of " + c.owner() + " at " + p.key());
            if (DIODE.equals(c.block())) {
                int delay=Integer.parseInt(c.state().getOrDefault("delay","1"));
                if (delay<1 || delay>4 || !c.state().containsKey("facing") || Pos.dir(c.state().get("facing")).y()!=0) {
                    throw hard("Invalid repeater at " + p.key());
                }
            }
            if (world.root.get(p).startsWith("connect[")) {
                Cell above=world.cells.get(p.add(UP));
                if (above!=null && !Blueprint.AIR.equals(above.block())) throw stalled("Wire clearance at " + p.key());
                if(Semantics.isV4()) {
                    String power=foreignPower(world.cells,c);
                    if(power!=null)throw stalled("WIRE_POWER "+c.owner()+" @ "+p.key()+" from "+power);
                }
            }
            for (Pos horizontal:HORIZONTAL) {
                for (int y=-1;y<=1;y++) {
                    Pos q=p.add(horizontal).add(0,y,0);
                    Cell other=world.cells.get(q);
                    if (!signal(other) || p.compareTo(q)>=0 || Objects.equals(world.root.get(p),world.root.get(q))) continue;
                    if (!allowed.contains(Edge.of(p,q)) && touching(world.cells,c,other,horizontal,y))
                        throw stalled("Unintended contact " + c.owner()+" @ "+p.key() + " / " + other.owner()+" @ "+q.key());
                }
            }
        }
    }

    static int drivenPower(World w,Set<String> sinks,Port source) {
        int measured=0;
        for (Port p:w.ports.values()) {
            if (!p.direction().equals("input") || sinks.contains(p.name()) || !signal(w.cells.get(p.pos()))) continue;
            Arrival arrival=propagate(w,p.pos(),15).get(source.pos());
            if (arrival!=null) measured=Math.max(measured,arrival.power);
        }
        if (measured>0) return measured;
        w.unknown.add("external driver strength of " + source.name());
        return 15;
    }

    private static boolean canTravel(World w,Cell from,Cell to,Pos step,int dy) {
        return canTravel(w.cells,from,to,step,dy);
    }
    static boolean touching(Map<Pos,Cell> grid,Cell from,Cell to,Pos step,int dy) {
        return canTravel(grid,from,to,step,dy) || canTravel(grid,to,from,step.scale(-1),-dy);
    }
    private static boolean canTravel(Map<Pos,Cell> grid,Cell from,Cell to,Pos step,int dy) {
        if (dy!=0) {
            if (!DUST.equals(from.block()) || !DUST.equals(to.block())) return false;
            Pos low=dy>0 ? from.pos() : to.pos();
            Cell cap=grid.get(low.add(UP));
            return cap==null || Blueprint.AIR.equals(cap.block());
        }
        if (DIODE.equals(from.block()) && !Pos.dir(from.state().get("facing")).scale(-1).equals(step)) return false;
        return !DIODE.equals(to.block()) || Pos.dir(to.state().get("facing")).scale(-1).equals(step);
    }

    private static Map<Pos,Arrival> propagate(World w,Pos input,int strength) {
        Map<Pos,Arrival> best=new HashMap<>();
        if (!signal(w.cells.get(input))) return best;
        Deque<Visit> queue=new ArrayDeque<>();
        Arrival initial=new Arrival(0,strength,0);
        best.put(input,initial);
        queue.add(new Visit(input,initial));
        while (!queue.isEmpty()) {
            Visit current=queue.removeFirst();
            if (current.arrival!=best.get(current.pos)) continue;
            Cell from=w.cells.get(current.pos);
            for (Pos step:HORIZONTAL) {
                for (int dy=-1;dy<=1;dy++) {
                    Pos next=current.pos.add(step).add(0,dy,0);
                    Cell to=w.cells.get(next);
                    if (!signal(to) || !canTravel(w,from,to,step,dy)) continue;
                    int delay=DIODE.equals(to.block()) ? 2*Integer.parseInt(to.state().getOrDefault("delay","1")) : 0;
                    int power=delay>0 || DIODE.equals(from.block()) ? 15 : current.arrival.power-1;
                    if (power<1) continue;
                    int gt=current.arrival.gt+delay;
                    Arrival seen=best.get(next);
                    if (seen!=null && (seen.gt<gt || seen.gt==gt && seen.power>=power)) continue;
                    Arrival arrival=new Arrival(gt,power,Math.max(current.arrival.longestStage,delay));
                    best.put(next,arrival);
                    queue.add(new Visit(next,arrival));
                }
            }
        }
        return best;
    }
}
