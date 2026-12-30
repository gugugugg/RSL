package dev.rsl.route;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.lang.Ast.Span;
import dev.rsl.lang.SyntaxError;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.route.LayoutWires.*;

/** Inspect the assembled cells in partition coordinates, including manually routed child instances. */
public final class PhysicalNetworks {
    private PhysicalNetworks() {}

    private record Wire(String name,List<Pos> points,Source source) {}
    private record Contact(Pos lower,Pos higher) {
        static Contact between(Pos a,Pos b) { return a.compareTo(b)<0?new Contact(a,b):new Contact(b,a); }
    }
    private static String text(JsonObject row,String key) {
        return row.has(key) && !row.get(key).isJsonNull()?row.get(key).getAsString():"";
    }
    private static Pos point(JsonElement value) { return Json.GSON.fromJson(value,Pos.class); }

    private static RuntimeException error(String code,Wire wire,Pos pos,String part,String detail) {
        String message=code+" "+wire.name()+" @ "+part+"/"+pos.key()+" "+detail;
        Source src=wire.source();
        if(src==null)return new IllegalArgumentException(message);
        return new SyntaxError(new Span(src.file(),src.start(),src.end(),src.line(),src.column(),src.line(),
                src.column()+src.end()-src.start()),message).atStage("physical");
    }

    public static JsonObject inspect(Collection<Cell> cells,JsonObject metadata,WorkBudget budget) {
        JsonObject trace=metadata.getAsJsonObject("traceData");
        var result=obj("method","assembled-blocks");
        var outputs=new JsonArray();
        result.add("manualWires",outputs);
        var routed=new JsonArray();
        result.add("automaticSignals",routed);
        if(trace==null || !trace.has("networks"))return result;
        var wires=new LinkedHashMap<String,List<Wire>>();
        var automatic=new LinkedHashMap<String,Map<String,Wire>>();
        var faces=new HashMap<Wire,Set<Contact>>();
        var joins=new LinkedHashMap<String,Set<Contact>>();
        var ports=new LinkedHashMap<String,JsonObject>();
        if(trace.has("ports"))for(var entry:trace.getAsJsonArray("ports")) {
            JsonObject port=entry.getAsJsonObject();
            if(port.has("pos"))ports.put(text(port,"name"),port);
        }
        for(var entry:trace.getAsJsonArray("networks")) {
            JsonObject net=entry.getAsJsonObject();
            String part=text(net,"part");
            if("wire".equals(text(net,"kind"))) {
                var points=net.getAsJsonArray("points").asList().stream().map(PhysicalNetworks::point).toList();
                wires.computeIfAbsent(part,k->new ArrayList<>()).add(new Wire(text(net,"name"),points,
                        Json.GSON.fromJson(net.get("source"),Source.class)));
            } else if("connect".equals(text(net,"kind"))) {
                var a=ports.get(text(net,"from"));
                var b=ports.get(text(net,"to"));
                if(a==null || b==null || !part.equals(text(a,"part")) || !part.equals(text(b,"part")))continue;
                String name=text(net,"name");
                var route=automatic.computeIfAbsent(part,k->new LinkedHashMap<>()).computeIfAbsent(name,
                        k->new Wire(k,List.of(),Json.GSON.fromJson(net.get("source"),Source.class)));
                var terminals=faces.computeIfAbsent(route,k->new HashSet<>());
                for(var port:List.of(a,b))if(port.has("face")) {
                    var at=point(port.get("pos"));
                    terminals.add(Contact.between(at,at.add(Pos.dir(text(port,"face")))));
                }
                var direct=Contact.between(point(a.get("pos")),point(b.get("pos")));
                if(terminals.contains(direct))joins.computeIfAbsent(part,k->new HashSet<>()).add(direct);
            }
        }
        if(wires.isEmpty() && automatic.isEmpty())return result;
        boolean checkPower=Semantics.isV4(metadata.has("semanticRevision")?Semantics.revision(metadata):Semantics.current());
        var parts=new HashMap<String,Map<Pos,Cell>>();
        for(var cell:cells)if(wires.containsKey(cell.part()) || automatic.containsKey(cell.part()))
            parts.computeIfAbsent(cell.part(),k->new HashMap<>()).put(cell.pos(),cell);
        // A placed child may be directly adjacent to a manual line or another child even if
        // neither local solver saw it. Only the declared terminal faces are allowed to touch.
        for(var part:automatic.keySet()) {
            var grid=parts.getOrDefault(part,Map.of());
            var counts=new TreeMap<String,Integer>();
            for(var cell:grid.values()) {
                var route=automatic.get(part).get(cell.owner());
                if(route==null || !signal(cell))continue;
                if(budget!=null)budget.spend(WorkBudget.Kind.VERIFY,"check assembled route "+route.name());
                counts.merge(route.name(),1,Integer::sum);
                Pos p=cell.pos();
                if(checkPower) {
                    String source=SignalAudit.foreignPower(grid,cell);
                    if(source!=null)throw error("WIRE_POWER",route,p,part,"from "+source);
                }
                for(var step:HORIZONTAL)for(int dy=-1;dy<=1;dy++) {
                    Pos q=p.add(step).add(0,dy,0);
                    var other=grid.get(q);
                    if(!signal(other) || route.name().equals(other.owner()) || faces.get(route).contains(Contact.between(p,q)))continue;
                    if(SignalAudit.touching(grid,cell,other,step,dy))
                        throw error("WIRE_SHORT",route,p,part,"unintended contact with "+other.owner()+" @ "+q.key());
                }
            }
            counts.forEach((name,count)->routed.add(obj("part",part,"name",name,"signalCells",count)));
        }
        for(var group:wires.entrySet()) {
            String part=group.getKey();
            var grid=parts.getOrDefault(part,Map.of());
            var allowed=joins.getOrDefault(part,Set.of());
            var claims=new LinkedHashMap<Pos,Wire>();
            var distance=new HashMap<Pos,Integer>();
            var queue=new ArrayDeque<Pos>();
            for(Wire wire:group.getValue()) {
                Pos last=null;
                int strength=15;
                for(Pos p:wire.points()) {
                    if(budget!=null)budget.spend(WorkBudget.Kind.VERIFY,"trace "+wire.name()+" @ "+p.key());
                    Cell current=grid.get(p),support=grid.get(p.add(DOWN));
                    if(current==null || !DUST.equals(current.block()))throw error("WIRE_OPEN",wire,p,part,"missing dust");
                    if(support==null || !support.material() || signal(support))throw error("SUPPORT",wire,p,part,"missing support");
                    if(checkPower) {
                        String source=SignalAudit.foreignPower(grid,current);
                        if(source!=null)throw error("WIRE_POWER",wire,p,part,"from "+source);
                    }
                    if(last!=null) {
                        Pos step=p.sub(last);
                        if(!HORIZONTAL.contains(step))throw error("WIRE_OPEN",wire,p,part,"previous "+last.key());
                        if(--strength<1)throw error("WIRE_STRENGTH",wire,p,part,"strength 0");
                    }
                    Wire prior=claims.putIfAbsent(p,wire);
                    if(prior!=null)throw error("WIRE_SHORT",wire,p,part,"shared with "+prior.name());
                    distance.put(p,0);
                    queue.addLast(p);
                    last=p;
                }
                outputs.add(obj("part",part,"name",wire.name(),"cells",wire.points().size(),
                        "inputPower",15,"endPower",strength,"source",wire.source()));
            }
            // A plain, unnamed dust cell can bridge two otherwise separate named lines.
            while(!queue.isEmpty()) {
                Pos p=queue.removeFirst();
                Wire wire=claims.get(p);
                for(Pos step:HORIZONTAL)for(int dy=-1;dy<=1;dy++) {
                    Pos q=p.add(step).add(0,dy,0);
                    Cell other=grid.get(q);
                    if(other==null || !DUST.equals(other.block()) || allowed.contains(Contact.between(p,q)))continue;
                    if(dy!=0) {
                        Cell cap=grid.get((dy>0?p:q).add(UP));
                        if(cap!=null && cap.material())continue;
                    }
                    Wire adjacent=claims.get(q);
                    if(adjacent==null) {
                        if(other.owner().startsWith("connect[") || other.owner().contains(".connect["))continue;
                        claims.put(q,wire);
                        distance.put(q,distance.get(p)+1);
                        queue.addLast(q);
                    } else if(adjacent!=wire) {
                        throw error("WIRE_SHORT",wire,p,part,"unintended contact with "+adjacent.name()+" @ "+q.key()
                                +" via "+(distance.get(p)+distance.get(q))+" intermediate dust cells");
                    }
                }
            }
        }
        return result;
    }
}
