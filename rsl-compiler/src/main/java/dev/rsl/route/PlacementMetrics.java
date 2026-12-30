package dev.rsl.route;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.space.PortOffset;
import java.util.*;

/** Metric evaluation is shared by layout pruning, final verification and variant selection. */
public final class PlacementMetrics {
    private final Collection<Part> parts;
    private final Collection<Cell> cells;
    private final Map<String,Map<String,Long>> cache=new HashMap<>();
    private final String scope;

    public PlacementMetrics(Collection<Part> parts,Collection<Cell> cells,String scope) {
        this.parts=parts;
        this.cells=cells;
        this.scope=scope;
    }
    public PlacementMetrics(Blueprint bp) { this(bp.parts(),bp.cells(),""); }

    private static boolean within(String path,String owner) {
        return path.isEmpty() || path.equals(owner) || owner.startsWith(path+".");
    }
    public Map<String,Long> at(String path,String part) {
        return cache.computeIfAbsent(path+"/"+part,k->measure(path,part));
    }
    private Map<String,Long> measure(String path,String part) {
        var boxes=new LinkedHashMap<String,Layout.Region>();
        if(path.equals(scope))for(var p:parts)if(part.isEmpty() || part.equals(p.id()))
            boxes.put(p.id(),new Layout.Region(p.min(),p.max()));
        long blocks=0,dust=0,repeaters=0;
        for(var c:cells) {
            if(!c.material() || !part.isEmpty() && !part.equals(c.part())
                    || !path.equals(scope) && !within(path,c.owner()))continue;
            blocks++;
            if(c.block().equals("minecraft:redstone_wire"))dust++;
            if(c.block().equals("minecraft:repeater"))repeaters++;
            boxes.compute(c.part(),(name,box)->box==null?new Layout.Region(c.pos(),c.pos()):box.plus(c.pos()));
        }
        if(boxes.isEmpty())return Map.of();
        long volume=0,height=0,footprint=0;
        for(var box:boxes.values()) {
            var d=box.max().sub(box.min());
            long area=Math.multiplyExact(d.x()+1L,d.z()+1L);
            footprint=Math.addExact(footprint,area);
            volume=Math.addExact(volume,Math.multiplyExact(area,d.y()+1L));
            height=Math.max(height,d.y()+1L);
        }
        return Map.of("volume",volume,"blocks",blocks,"materials",blocks,"height",height,"area",footprint,
                "footprint",footprint,"wireLength",dust,"wire",dust,"repeaters",repeaters,"parts",(long)boxes.size());
    }

    private Long value(JsonObject m) {
        if(PortOffset.isOffset(m))return PortOffset.read(m);
        String name=m.get("kind").getAsString();
        String path=m.has("target")?m.get("target").getAsString():m.get("path").getAsString();
        String part=m.get("part").getAsString();
        if(m.has("arguments"))for(var arg:m.getAsJsonArray("arguments")) {
            var e=arg.getAsJsonObject().getAsJsonObject("expression");
            if(e.has("subject"))path=e.get("subject").getAsString();
            else if(e.has("value") && e.get("value").isJsonObject() && e.getAsJsonObject("value").has("path"))
                path=e.getAsJsonObject("value").get("path").getAsString();
            else return null;
        }
        return at(path,part).get(name);
    }
    private static Object expression(JsonObject e,JsonArray observations) {
        if(e.has("value"))return Aggregates.decode(e.get("value"));
        if(e.has("measurement")) {
            var m=observations.get(e.get("measurement").getAsInt()).getAsJsonObject();
            return m.has("measuredValue")?Aggregates.decode(m.get("measuredValue")):null;
        }
        if(e.has("condition")) {
            Object test=expression(e.getAsJsonObject("condition"),observations);
            return test==null?null:expression(e.getAsJsonObject(Numbers.bool(test)?"ifTrue":"ifFalse"),observations);
        }
        if(!e.has("operator"))return null;
        String op=e.get("operator").getAsString();
        if(e.has("operand")) {
            Object value=expression(e.getAsJsonObject("operand"),observations);
            return value==null?null:Numbers.unary(op,value);
        }
        Object a=expression(e.getAsJsonObject("left"),observations);
        if(a==null)return null;
        if(op.equals("&&") && !Numbers.bool(a))return false;
        if(op.equals("||") && Numbers.bool(a))return true;
        Object b=expression(e.getAsJsonObject("right"),observations);
        return b==null?null:Numbers.binary(op,a,b);
    }
    private Boolean test(JsonObject check) {
        var observations=check.getAsJsonArray("measurements");
        if(observations==null || !check.has("predicate"))return null;
        boolean found=false;
        for(var e:observations) {
            var m=e.getAsJsonObject();
            m.remove("measuredValue");
            Long value=value(m);
            if(value==null)continue;
            found=true;
            m.addProperty("measuredValue",value);
            if(PortOffset.isOffset(m))return PortOffset.satisfies(check,value);
        }
        if(!found)return null;
        Object pass=expression(check.getAsJsonObject("predicate"),observations);
        return pass==null?null:Numbers.bool(pass);
    }
    public void check(JsonObject metadata,boolean commit) {
        if(!metadata.has("obligations"))return;
        var done=new HashSet<String>();
        var partial=new HashMap<String,JsonObject>();
        for(var item:metadata.getAsJsonArray("obligations")) {
            var check=item.getAsJsonObject();
            if(!check.has("measurements") || !check.has("predicate"))continue;
            if(!commit)check=check.deepCopy();
            String id=check.get("id").getAsString();
            var result=test(check);
            if(Boolean.FALSE.equals(result)) {
                var src=Json.GSON.fromJson(check.get("source"),Source.class);
                var span=new Ast.Span(src.file(),src.start(),src.end(),src.line(),src.column(),src.line(),src.column()+src.end()-src.start());
                throw new SyntaxError(span,"NO_SOLUTION "+proof(check));
            }
            if(result==null) { partial.put(id,check); continue; }
            done.add(id);
            check.addProperty("status","PASS");
            check.addProperty("basis",check.has("awaits") && check.getAsJsonArray("awaits").contains(new JsonPrimitive("portOffset"))
                    ?"assembled port contacts projected on declaring axis":"assembled cells and partition bounds");
        }
        if(commit && metadata.has("pendingChecks")) {
            var remaining=new JsonArray();
            for(var item:metadata.getAsJsonArray("pendingChecks")) {
                var check=item.getAsJsonObject();
                String id=check.has("id")?check.get("id").getAsString():"";
                if(!done.contains(id))remaining.add(partial.getOrDefault(id,check));
            }
            metadata.add("pendingChecks",remaining);
        }
    }
    private static String proof(JsonObject check) {
        var instance=new StringBuilder(check.get("instance").getAsString());
        if(check.has("indices"))for(var index:check.getAsJsonArray("indices")) {
            var loop=index.getAsJsonObject();
            var value=loop.get("value");
            if(value.isJsonObject() && value.getAsJsonObject().has("value"))value=value.getAsJsonObject().get("value");
            instance.append('[').append(loop.get("name").getAsString()).append('=')
                    .append(value.isJsonPrimitive()?value.getAsString():loop.get("ordinal").getAsString()).append(']');
        }
        return instance+" "+check.get("text").getAsString()+" "+check.get("captures")+" "+check.get("measurements");
    }
    void filter(List<JsonObject> checks) {
        for(var check:checks) {
            var local=check.deepCopy();
            if(Boolean.FALSE.equals(test(local)))throw PlacementSearch.hard(proof(local));
        }
    }
}
