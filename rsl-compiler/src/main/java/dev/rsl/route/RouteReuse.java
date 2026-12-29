package dev.rsl.route;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import java.util.*;
import static dev.rsl.route.Layout.*;
import static dev.rsl.route.LayoutWires.*;
import static dev.rsl.route.PlacementSearch.World;

/** Only unchanged, connected branches may bypass A*. Placement and receiver checks always run. */
final class RouteReuse {
    private final Map<String,List<Cell>> kept=new LinkedHashMap<>();
    private final Map<String,String> invalid=new LinkedHashMap<>();
    private final Set<String> all;

    RouteReuse(Layout layout,World placed,Map<String,List<Link>> trees,WorkBudget budget) {
        all=trees.keySet();
        Blueprint old=layout.incrementalFrom;
        JsonObject archive=old.metadata().getAsJsonObject("layout");
        if(archive==null || !old.name().equals(layout.name) || !archive.has("ports") || !archive.has("links")) {
            all.forEach(n->invalid.put(n,"no matching parent layout"));
            return;
        }
        if(!placed.site.id().equals(archive.get("site").getAsString())
                || !Json.GSON.toJsonTree(placed.site.facts()).equals(archive.get("facts"))
                || !Json.GSON.toJsonTree(new TreeSet<>(placed.site.occupied())).equals(archive.get("occupied"))
                || !Objects.equals(layout.bounds,Json.GSON.fromJson(archive.get("bounds"),Region.class))) {
            all.forEach(n->invalid.put(n,"site, surroundings or bounds changed"));
            return;
        }
        budget.spend(WorkBudget.Kind.RECOMPUTE,all.size(),"compare route dependencies");
        var oldPorts=archive.getAsJsonObject("ports");
        var oldLinks=new HashMap<String,Set<Link>>();
        for(Link prior:Json.GSON.fromJson(archive.get("links"),Link[].class))
            oldLinks.computeIfAbsent(prior.from(),k->new HashSet<>()).add(prior);
        var oldConnectors=archive.has("connectorChoices")?archive.getAsJsonObject("connectorChoices"):new JsonObject();
        var byOwner=new HashMap<String,String>();
        for(var entry:trees.entrySet()) {
            String n=entry.getKey();
            byOwner.put(routeOwner(n),n);
            kept.put(n,new ArrayList<>());
            if(!new HashSet<>(entry.getValue()).equals(oldLinks.get(n)))invalid.put(n,"branch, source or timing changed");
            for(var link:entry.getValue()) {
                for(String key:List.of(n,link.to())) {
                    if(!placed.port(key).equals(Json.GSON.fromJson(oldPorts.get(key),Port.class)))invalid.put(n,"terminal changed "+key);
                }
                String prior=oldConnectors.has(link.to())?oldConnectors.get(link.to()).getAsString():null;
                if(!Objects.equals(prior,layout.using.get(link.to())))invalid.put(n,"connector changed "+link.to());
            }
        }
        var changed=new LinkedHashSet<Pos>();
        var touchedOwners=new HashSet<String>();
        var unexamined=new HashMap<>(placed.cells);
        for(Cell before:old.cells()) {
            if(!Blueprint.MAIN.equals(before.part()))continue;
            String net=byOwner.get(before.owner());
            if(net!=null) {
                if(!signal(before) && !STONE.equals(before.block()))invalid.put(net,"other physical implementation");
                kept.get(net).add(before);
                continue;
            }
            Cell after=unexamined.remove(before.pos());
            if(after==null || !before.block().equals(after.block()) || !before.state().equals(after.state())
                    || !before.owner().equals(after.owner())) {
                changed.add(before.pos());
                touchedOwners.add(before.owner());
                if(after!=null)touchedOwners.add(after.owner());
            }
        }
        unexamined.forEach((p,c)->{changed.add(p);touchedOwners.add(c.owner());});
        for(var e:kept.entrySet())for(Cell cell:e.getValue()) {
            Pos pos=cell.pos();
            if(changed.contains(pos) || changed.contains(pos.add(DOWN)) || changed.contains(pos.add(UP)) || placed.motion.contains(pos)
                    || placed.entitySpace.stream().anyMatch(b->b.contains(pos)))invalid.putIfAbsent(e.getKey(),"occupied or support changed "+pos.key());
            for(var d:HORIZONTAL)for(int y=-1;y<=1;y++)if(changed.contains(pos.add(d).add(0,y,0)))
                invalid.putIfAbsent(e.getKey(),"electrical neighbor changed "+pos.key());
        }
        for(var group:trees.entrySet())for(var link:group.getValue()) {
            for(var endpoint:List.of(link.from(),link.to())) {
                String owner=owner(endpoint);
                if(touchedOwners.stream().anyMatch(key->owner.equals(key)||key.startsWith(owner+".")))
                    invalid.putIfAbsent(group.getKey(),"changed component "+owner);
            }
        }
        // A changed source can change the power at the next component's output. Follow it to a fixed point.
        var downstream=new ArrayDeque<>(invalid.keySet());
        while(!downstream.isEmpty()) {
            String source=downstream.removeFirst();
            for(var link:trees.get(source))for(String n:all) {
                if(owner(n).equals(owner(link.to())) && invalid.putIfAbsent(n,"timing downstream of "+source)==null)
                    downstream.addLast(n);
            }
        }
        kept.keySet().removeAll(invalid.keySet());
    }
    Set<String> reused() { return kept.keySet(); }
    World restore(World base) {
        World target=new World(base);
        for(var cells:kept.values())for(Cell c:cells)target.add(c,c.owner());
        return target;
    }
    JsonObject report(String fallback) {
        return Json.obj("reused",fallback==null?kept.keySet():List.of(),"rerouted",fallback==null?invalid.keySet():all,
                "causes",invalid,"fallback",fallback,"rechecked",all);
    }
}
