package dev.rsl.route;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.route.Layout.*;
import static dev.rsl.route.LayoutWires.*;
import static dev.rsl.route.PlacementSearch.World;
import static dev.rsl.route.WorkBudget.Kind.*;

/**
 * A cache of completed redstone searches. Replay follows the same priority and
 * reconstructs the same prefix as a fresh solve. The footprint covers rejected
 * alternatives and clipped queries too: freeing an obstacle off the winning path
 * can change the deterministic answer even when that path is still legal.
 */
final class RouteReuse {
    private static final String FORMAT="redstone-search-1";
    private record Decision(String driver,Region scope,Region probes,int power,List<String> receivers,
                            List<Integer> cells,long searches,long expansions) {}
    private final Layout layout;
    private final WorkBudget work;
    private final Map<String,List<Link>> trees,oldTrees=new LinkedHashMap<>();
    private final Map<String,Decision> prior=new LinkedHashMap<>();
    private final Map<String,Integer> rank=new HashMap<>();
    private final Map<String,List<Cell>> routes=new HashMap<>();
    private final Map<String,Port> oldPorts=new HashMap<>();
    private final Map<String,Set<String>> downstream=new LinkedHashMap<>();
    private final Map<String,String> invalid=new LinkedHashMap<>();
    private final Set<Pos> changedApproaches=new LinkedHashSet<>();
    private final List<Decision> decisions=new ArrayList<>();
    private final Set<String> reused=new LinkedHashSet<>();
    private final long startSearch,startExpansion;
    private final JsonObject archive;
    private String fallback;
    private boolean retried;
    private long prefixReads,sliceVisits;

    // Sparse, part-local search input. The old side retains all trees with their
    // original rank. The live side starts at placement and grows in cold order.
    // Empty spans between distant components cost no work.
    private static final class Slice {
        final List<Cell> old=new ArrayList<>();
        final List<Pos> live=new ArrayList<>();
    }
    private final TreeMap<Integer,TreeMap<Integer,TreeMap<Integer,Slice>>> slices=new TreeMap<>();
    private int sliceCount;
    private Slice slice(Pos pos) {
        return slices.computeIfAbsent(pos.x()>>4,k->new TreeMap<>())
                .computeIfAbsent(pos.y()>>4,k->new TreeMap<>())
                .computeIfAbsent(pos.z()>>4,k->{sliceCount++; return new Slice();});
    }
    void installed(Pos pos) {
        if(!prior.isEmpty() && fallback==null)slice(pos).live.add(pos);
    }

    RouteReuse(Layout layout,World base,Map<String,List<Link>> trees,Map<Pos,String> approaches,WorkBudget work) {
        this.layout=layout;
        this.work=work;
        this.trees=trees;
        startSearch=work.count(PLACEMENT);
        startExpansion=work.count(EXPANSION);
        var parent=layout.incrementalFrom;
        archive=parent==null?null:parent.metadata().getAsJsonObject("layout");
        if(parent==null)return;
        if(archive==null || !parent.name().equals(layout.name) || !archive.has("ports") || !archive.has("links")) {
            fallback="no matching parent layout";
            return;
        }
        work.spend(RECOMPUTE,trees.size(),"compare old and new redstone dependencies");
        archive.getAsJsonObject("ports").entrySet().forEach(e->oldPorts.put(e.getKey(),Json.GSON.fromJson(e.getValue(),Port.class)));
        var media=archive.getAsJsonObject("media");
        for(Link link:Json.GSON.fromJson(archive.get("links"),Link[].class))
            if(media==null || !media.has(link.to()))oldTrees.computeIfAbsent(link.from(),k->new ArrayList<>()).add(link);

        var cache=archive.getAsJsonObject("incrementalRoutes");
        if(cache==null || !new JsonPrimitive(FORMAT).equals(cache.get("format")) || !cache.has("decisions")
                || !new JsonPrimitive(true).equals(cache.get("replayable"))) {
            fallback="missing or incompatible redstone search checkpoint";
            return;
        }
        if(materialFirst(layout)!=(cache.has("materialFirst") && cache.get("materialFirst").getAsBoolean())) {
            fallback="routing material preference changed";
            return;
        }
        if(!base.site.id().equals(archive.get("site").getAsString())
                || !Json.GSON.toJsonTree(base.site.facts()).equals(archive.get("facts"))
                || !Json.GSON.toJsonTree(new TreeSet<>(base.site.occupied())).equals(archive.get("occupied"))
                || !Objects.equals(layout.bounds,Json.GSON.fromJson(archive.get("bounds"),Region.class))
                || !Json.GSON.toJsonTree(layout.requirements).equals(archive.get("requirements"))
                || !Json.GSON.toJsonTree(layout.reserved).equals(archive.get("reserved"))
                || !Json.GSON.toJsonTree(layout.latencies).equals(archive.get("latencies"))
                || !Json.GSON.toJsonTree(new TreeSet<>(base.motion)).equals(archive.get("motion"))
                || !Json.GSON.toJsonTree(base.entitySpace).equals(cache.get("entitySpace"))) {
            fallback="site, bounds, motion, entity area or global constraints changed";
            return;
        }
        // A generated medium can own cells with the same owner as a digital tree.
        // Until the two implementations can be separated, never import those cells.
        if(media!=null || !base.media.isEmpty()) {
            fallback="mixed connector implementations";
            return;
        }
        for(var item:cache.getAsJsonArray("decisions")) {
            var d=Json.GSON.fromJson(item,Decision.class);
            if(!oldTrees.containsKey(d.driver()) || prior.put(d.driver(),d)!=null)
                throw new IllegalArgumentException("CANDIDATE_MISMATCH redstone search order");
            rank.put(routeOwner(d.driver()),rank.size());
            routes.put(routeOwner(d.driver()),new ArrayList<>());
        }
        if(!prior.keySet().equals(oldTrees.keySet()))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH redstone search trees");

        var remaining=new HashMap<>(base.cells);
        base.cells.keySet().forEach(this::installed);
        var touched=new HashSet<String>();
        for(var cell:parent.cells())if(Blueprint.MAIN.equals(cell.part())) {
            slice(cell.pos()).old.add(cell);
            var tree=routes.get(cell.owner());
            if(tree!=null) {
                tree.add(cell);
                continue;
            }
            var after=remaining.remove(cell.pos());
            if(!same(cell,after)) {
                touched.add(cell.owner());
                if(after!=null)touched.add(after.owner());
            }
        }
        remaining.values().forEach(c->touched.add(c.owner()));
        var oldApproaches=new HashMap<Pos,String>();
        for(var links:oldTrees.values())for(var link:links) {
            Port src=oldPorts.get(link.from()),dst=oldPorts.get(link.to());
            if(src==null || dst==null)throw new IllegalArgumentException("CANDIDATE_MISMATCH redstone endpoints");
            if(!src.outside().equals(dst.pos()) || !dst.outside().equals(src.pos())) {
                oldApproaches.put(src.outside(),link.from());
                oldApproaches.put(dst.outside(),link.from());
            }
        }
        oldApproaches.forEach((p,n)->{if(!n.equals(approaches.get(p)))changedApproaches.add(p);});
        approaches.forEach((p,n)->{if(!n.equals(oldApproaches.get(p)))changedApproaches.add(p);});

        // Join by instance across BOTH versions. Removing the sole incoming edge
        // must still invalidate a retained output, even through feedback loops.
        var drivers=new LinkedHashSet<>(oldTrees.keySet());
        drivers.addAll(trees.keySet());
        var outputs=new HashMap<String,List<String>>();
        for(var net:drivers)outputs.computeIfAbsent(owner(net),k->new ArrayList<>()).add(net);
        for(var graph:List.of(oldTrees,trees))graph.forEach((net,links)->{
            var edges=downstream.computeIfAbsent(net,k->new LinkedHashSet<>());
            for(var link:links)edges.addAll(outputs.getOrDefault(owner(link.to()),List.of()));
        });
        var connectors=archive.getAsJsonObject("connectorChoices");
        var poses=archive.getAsJsonObject("placements");
        var transforms=archive.getAsJsonObject("transforms");
        for(var net:drivers) {
            if(!trees.containsKey(net)) { invalidate(net,"driver removed");continue; }
            if(!oldTrees.containsKey(net)) { invalidate(net,"driver added");continue; }
            var before=oldTrees.get(net);
            var after=trees.get(net);
            if(before.size()!=after.size() || !prior.get(net).receivers().equals(after.stream().map(Link::to).toList()))
                invalidate(net,"receiver set or search order changed");
            var timings=new HashMap<String,Timing>();
            before.forEach(link->timings.put(link.to(),link.timing()));
            for(var link:after) {
                if(!link.timing().equals(timings.get(link.to())))invalidate(net,"timing or branch changed "+link.to());
                String previous=connectors!=null && connectors.has(link.to())?connectors.get(link.to()).getAsString():null;
                if(!Objects.equals(previous,layout.using.get(link.to())))invalidate(net,"connector changed "+link.to());
                for(var endpoint:List.of(net,link.to())) {
                    String id=owner(endpoint);
                    if(!base.port(endpoint).equals(oldPorts.get(endpoint)))invalidate(net,"terminal changed "+endpoint);
                    else if(!Json.GSON.toJsonTree(base.poses.get(id)).equals(poses.get(id))
                            || !Json.GSON.toJsonTree(base.transforms.get(id)).equals(transforms.get(id))
                            || touched.stream().anyMatch(key->key.equals(id) || key.startsWith(id+".")))
                        invalidate(net,"changed component "+id);
                }
            }
        }
    }

    private static boolean same(Cell before,Cell after) {
        return after!=null && before.block().equals(after.block()) && before.state().equals(after.state())
                && before.owner().equals(after.owner());
    }

    private void invalidate(String network,String reason) {
        if(invalid.putIfAbsent(network,reason)!=null)return;
        var pending=new ArrayDeque<String>();
        pending.add(network);
        while(!pending.isEmpty()) {
            var next=pending.removeFirst();
            for(var target:downstream.getOrDefault(next,Set.of()))
                if(invalid.putIfAbsent(target,"timing downstream of "+next)==null)pending.addLast(target);
        }
    }

    void cycle(List<String> unresolved) {
        for(var net:unresolved)invalidate(net,"cyclic routing dependency");
    }

    void retry(String reason) {
        // Congestion penalties and reversed branch order belong to this attempt.
        // Preserve the common ledger and continue through the normal cold rip-up.
        retried=true;
        fallback=reason;
        decisions.clear();
        reused.clear();
    }

    private String driver;
    private Region scope;
    private int power,previousSize;
    private int minX,minY,minZ,maxX,maxY,maxZ;
    private long searches,expansions;
    private final List<String> receivers=new ArrayList<>();
    private final List<Integer> counts=new ArrayList<>();

    void probe(Pos p) {
        minX=Math.min(minX,p.x()); maxX=Math.max(maxX,p.x());
        minY=Math.min(minY,p.y()); maxY=Math.max(maxY,p.y());
        minZ=Math.min(minZ,p.z()); maxZ=Math.max(maxZ,p.z());
    }

    boolean begin(World w,String net,List<Link> branches,int initialPower) {
        driver=net;
        scope=layout.bounds==null?w.runtime:layout.bounds;
        power=initialPower;
        if(fallback==null && !invalid.containsKey(net) && prior.containsKey(net) && prior.get(net).searches()>0) {
            var d=prior.get(net);
            String change=boundary(w,d);
            if(change==null) {
                var saved=routes.get(routeOwner(net));
                if(d.cells().size()!=branches.size() || d.cells().stream().mapToInt(Integer::intValue).sum()!=saved.size())
                    throw new IllegalArgumentException("CANDIDATE_MISMATCH redstone search cells "+net);
                int index=0;
                for(int i=0;i<branches.size();i++)for(int j=0;j<d.cells().get(i);j++) {
                    var cell=saved.get(index++);
                    // Regenerate origin spans and the full derivation chain from this
                    // revision. An inserted declaration can shift all later sources.
                    LayoutWires.add(w,cell.pos(),cell.block(),cell.state(),cell.owner(),branches.get(i),cell.origin().reason(),this);
                }
                decisions.add(new Decision(net,scope,d.probes(),power,d.receivers(),d.cells(),d.searches(),d.expansions()));
                reused.add(net);
                return true;
            }
            invalidate(net,change);
        }
        receivers.clear();
        counts.clear();
        previousSize=w.cells.size();
        minX=minY=minZ=Integer.MAX_VALUE;
        maxX=maxY=maxZ=Integer.MIN_VALUE;
        searches=work.count(PLACEMENT);
        expansions=work.count(EXPANSION);
        return false;
    }

    void branch(World w,Link branch) {
        receivers.add(branch.to());
        counts.add(w.cells.size()-previousSize);
        previousSize=w.cells.size();
    }

    void finish() {
        Region probes=minX>maxX?null:new Region(new Pos(minX,minY,minZ),new Pos(maxX,maxY,maxZ));
        decisions.add(new Decision(driver,scope,probes,power,List.copyOf(receivers),List.copyOf(counts),
                work.count(PLACEMENT)-searches,work.count(EXPANSION)-expansions));
    }

    private static boolean shiftedFace(int old,int now,int query,boolean low) {
        return old!=now && (low?query<Math.max(old,now):query>Math.min(old,now));
    }
    private String boundary(World w,Decision d) {
        if(d.power()!=power)return "driver input strength changed";
        if(d.probes()==null)return "missing search footprint";
        var min=d.probes().min();
        var max=d.probes().max();
        if(!scope.equals(d.scope())) {
            // Implicit shells can move when a remote component moves. If all
            // probes stayed on the common side of each moved face, no clipping
            // decision changed. Otherwise re-run the full tree, including taps.
            var a=d.scope().min(); var b=scope.min();
            var c=d.scope().max(); var e=scope.max();
            if(shiftedFace(a.x(),b.x(),min.x(),true) || shiftedFace(a.y(),b.y(),min.y(),true)
                    || shiftedFace(a.z(),b.z(),min.z(),true) || shiftedFace(c.x(),e.x(),max.x(),false)
                    || shiftedFace(c.y(),e.y(),max.y(),false) || shiftedFace(c.z(),e.z(),max.z(),false))
                return "search bounds changed";
        }
        // open() reads the floor, headroom, two levels vertically and the
        // immediately adjacent horizontal columns. Its centres span every A*
        // trial, including abandoned taps. Compare the complete occupied prefix.
        var area=new Region(min.add(-1,-2,-1),max.add(1,2,1));
        for(var pos:changedApproaches)if(area.contains(pos))return "mandatory contact changed "+pos.key();
        int stop=rank.get(routeOwner(driver));
        var lo=area.min(); var hi=area.max();
        for(var ys:slices.subMap(lo.x()>>4,true,hi.x()>>4,true).values())
            for(var zs:ys.subMap(lo.y()>>4,true,hi.y()>>4,true).values())
                for(var tile:zs.subMap(lo.z()>>4,true,hi.z()>>4,true).values()) {
                    sliceVisits++;
                    work.spend(RECOMPUTE,"compare route footprint of "+driver);
                    int occupied=0;
                    for(var before:tile.old) {
                        prefixReads++;
                        if(!area.contains(before.pos()) || rank.getOrDefault(before.owner(),-1)>=stop)continue;
                        if(!same(before,w.cells.get(before.pos())))return "prior occupancy changed "+before.pos().key();
                        occupied++;
                    }
                    for(var pos:tile.live) {
                        prefixReads++;
                        if(area.contains(pos) && --occupied<0)return "new occupancy in search footprint";
                    }
                }
        return null;
    }

    private static JsonObject endpoints(String driver,List<Link> links,Map<String,Port> ports,JsonObject timing) {
        if(links==null)return null;
        var receivers=new JsonObject();
        for(var link:links) {
            var arrival=timing.getAsJsonObject(link.to());
            var row=obj("at",ports.get(link.to()).pos(),"face",ports.get(link.to()).face(),"window",link.timing());
            if(arrival!=null)for(var key:List.of("gt","power","skewGt","minimumPulseGt"))
                if(arrival.has(key))row.add(key,arrival.get(key));
            receivers.add(link.to(),row);
        }
        return obj("at",ports.get(driver).pos(),"face",ports.get(driver).face(),"fanout",links.size(),"receivers",receivers);
    }

    JsonObject report(Routed checked) {
        var rerouted=new LinkedHashSet<>(trees.keySet());
        rerouted.removeAll(reused);
        var removed=new LinkedHashSet<>(oldTrees.keySet());
        removed.removeAll(trees.keySet());
        var audit=checked.world();
        var result=obj("format",FORMAT,"replayable",!retried,"entitySpace",audit.entitySpace,
                "decisions",decisions,"reused",reused,"rerouted",rerouted,"removed",removed,
                "rechecked",trees.keySet(),"causes",invalid,"fallback",fallback,
                "work",obj("searches",work.count(PLACEMENT)-startSearch,"expansions",work.count(EXPANSION)-startExpansion,
                        "reusedSearches",reused.stream().mapToLong(n->prior.get(n).searches()).sum(),
                        "reusedExpansions",reused.stream().mapToLong(n->prior.get(n).expansions()).sum(),
                        "indexedSlices",sliceCount,"sliceVisits",sliceVisits,"prefixCellsExamined",prefixReads,
                        "checkedCells",audit.cells.size(),
                        "checkedReceivers",layout.links.size()));
        if(materialFirst(layout))result.addProperty("materialFirst",true);
        if(layout.incrementalFrom!=null) {
            var affected=new JsonObject();
            for(var driver:List.of(rerouted,removed))for(var net:driver) {
                var before=oldTrees.containsKey(net)?endpoints(net,oldTrees.get(net),oldPorts,archive.getAsJsonObject("timing")):null;
                var after=endpoints(net,trees.get(net),audit.ports,checked.evidence());
                affected.add(net,obj("before",before,"after",after));
            }
            result.add("affected",affected);
        }
        return result;
    }
}
