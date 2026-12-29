package dev.rsl.route;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** A partial order. Equal outer goals admit a comparison of their children. Tradeoffs do not. */
public final class PlacementOrder {
    public record Interval(double low,double high) {
        public Interval {
            if(!Double.isFinite(low) || !Double.isFinite(high) || low>high)
                throw new IllegalArgumentException("METRIC_INTERVAL "+low+".."+high);
        }
        public static Interval read(JsonElement value) {
            if(value==null || value.isJsonNull())return null;
            if(value.isJsonPrimitive())return new Interval(value.getAsDouble(),value.getAsDouble());
            if(value.isJsonArray())return new Interval(value.getAsJsonArray().get(0).getAsDouble(),value.getAsJsonArray().get(1).getAsDouble());
            var o=value.getAsJsonObject();
            if(o.has("minimum"))return new Interval(o.get("minimum").getAsDouble(),o.get("maximum").getAsDouble());
            return new Interval(o.get("low").getAsDouble(),o.get("high").getAsDouble());
        }
        Interval add(Interval b) { return new Interval(low+b.low,high+b.high); }
        Interval max(Interval b) { return new Interval(Math.max(low,b.low),Math.max(high,b.high)); }
        Interval times(double factor) {
            return factor<0?new Interval(high*factor,low*factor):new Interval(low*factor,high*factor);
        }
        int compare(Interval b) {
            if(high<b.low)return -1;
            if(low>b.high)return 1;
            return low==high && low==b.low && low==b.high?0:2;
        }
    }
    private final JsonObject input;
    private final Map<String,JsonObject> scores=new TreeMap<>();
    private final NavigableMap<Integer,NavigableMap<Integer,Map<String,Interval>>> levels=new TreeMap<>();
    private final JsonArray groups=new JsonArray();
    private final Set<String> unknown;
    private boolean usesEstimates;
    private final boolean projectedYield;
    private final PlacementMetrics physical;
    private final JsonObject root;
    private final TreeSet<String> instances=new TreeSet<>();
    private static final String ROOT="";
    private static int depth(String path) { return path.isEmpty()?0:1+(int)path.chars().filter(c->c=='.').count(); }
    private static String parent(String path) { int i=path.lastIndexOf('.'); return i<0?ROOT:path.substring(0,i); }
    private static JsonObject fields(JsonObject o,String key) { return o.has(key)?o.getAsJsonObject(key):obj(); }

    private static String str(JsonObject o,String key,String fallback) {
        return o.has(key) && !o.get(key).isJsonNull()?o.get(key).getAsString():fallback;
    }
    private static String require(JsonObject o,String key) {
        String value=str(o,key,null);
        if(value==null || value.isBlank())throw new IllegalArgumentException("OBJECTIVE 缺少 "+key);
        return value;
    }
    public static PlacementOrder assembly(JsonObject metadata,PlacementMetrics physical) {
        var row=obj("metrics",physical.at("",""));
        if(metadata.has("layout")) {
            var estimates=metadata.getAsJsonObject("layout").getAsJsonObject("estimates");
            if(estimates!=null)for(String key:List.of("delay","latency"))
                if(estimates.has(key))row.getAsJsonObject("metrics").add(key,estimates.get(key));
        }
        return new PlacementOrder(obj(),metadata,physical,row,new LinkedHashSet<>());
    }
    public PlacementOrder(JsonObject input,Blueprint bp,JsonObject row,Set<String> unknown) {
        this(input,bp.metadata(),new PlacementMetrics(bp),row,unknown);
    }
    private PlacementOrder(JsonObject input,JsonObject metadata,PlacementMetrics physical,JsonObject row,Set<String> unknown) {
        this.input=input;
        this.unknown=unknown;
        projectedYield="declared values".equals(str(row,"yieldBasis",""));
        this.physical=physical;
        root=row.getAsJsonObject("metrics");
        var trace=metadata.getAsJsonObject("traceData");
        if(trace!=null && trace.has("instances"))for(var value:trace.getAsJsonArray("instances")) {
            String path=str(value.getAsJsonObject(),"path","");
            if(!path.isEmpty())instances.add(path);
        }
        var preferences=metadata.has("preferences")?metadata.getAsJsonArray("preferences"):new JsonArray();
        var objectives=input.has("objectives")?input.getAsJsonArray("objectives").asList().stream()
                .map(JsonElement::getAsString).toList():List.<String>of();
        if(objectives.isEmpty() && preferences.isEmpty())objectives=List.of("blocks","volume");
        if(!objectives.isEmpty())requested(objectives);
        var positions=new HashMap<String,Integer>();
        for(var e:preferences) {
            var pref=e.getAsJsonObject();
            if(!pref.has("terms"))continue;
            String path=str(pref,"path","");
            int order=positions.merge(path,1,Integer::sum)-1;
            add(depth(path),order,path,str(pref,"kind","priority"),pref.getAsJsonArray("terms"));
        }
        row.add("preferenceGroups",groups);
        row.add("scopeMetrics",Json.GSON.toJsonTree(scores));
    }
    private void requested(List<String> keys) {
        String mode=str(input,"ranking",input.has("weights")?"weighted":"priority");
        if(!Set.of("priority","pareto","weighted").contains(mode))throw new IllegalArgumentException("RANKING "+mode);
        var terms=new JsonArray();
        int i=0;
        for(String name:keys) {
            String direction=str(fields(input,"directions"),name,name.equals("yield")?"maximize":"minimize");
            var term=obj("objective",name,"direction",direction);
            if(fields(input,"aggregates").has(name))term.add("aggregate",fields(input,"aggregates").get(name));
            if(mode.equals("weighted")) {
                term.add("weight",fields(input,"weights").get(name));
                term.add("scale",fields(input,"scales").get(name));
            }
            terms.add(term);
            if(mode.equals("priority")) {
                add(-1,i++,ROOT,mode,terms);
                terms=new JsonArray();
            }
        }
        if(!terms.isEmpty())add(-1,0,ROOT,mode,terms);
    }
    private Interval metric(String path,String key) {
        if(path.isEmpty()) {
            if(Set.of("delay","latency").contains(key) || projectedYield && key.equals("yield"))usesEstimates=true;
            return Interval.read(root.get(key));
        }
        var data=scores.computeIfAbsent(path,k->Json.GSON.toJsonTree(physical.at(k,"")).getAsJsonObject());
        return Interval.read(data.get(key));
    }
    public boolean usesEstimates() { return usesEstimates; }
    private Interval metric(String path,JsonObject term) {
        String key=require(term,"objective");
        if(!term.has("aggregate"))return metric(path,key);
        String op=require(term,"aggregate");
        if(!Set.of("sum","max").contains(op))throw new IllegalArgumentException("AGGREGATE "+op);
        Interval total=null;
        for(String nested:instances)if(parent(nested).equals(path)) {
            Interval value=metric(nested,key);
            if(value==null)return null;
            total=total==null?value:op.equals("sum")?total.add(value):total.max(value);
        }
        return total;
    }
    private void add(int depth,int ordinal,String path,String mode,JsonArray terms) {
        var vectors=levels.computeIfAbsent(depth,i->new TreeMap<>()).computeIfAbsent(ordinal,i->new TreeMap<>());
        var info=obj("scope",path,"depth",depth,"ordinal",ordinal,"mode",mode,"terms",terms);
        groups.add(info);
        boolean weighted=mode.equals("weighted"),positive=false;
        Interval total=new Interval(0,0);
        for(var item:terms) {
            var term=item.getAsJsonObject();
            String key=require(term,"objective"),dir=require(term,"direction");
            if(!Set.of("minimize","maximize").contains(dir))throw new IllegalArgumentException("OBJECTIVE_DIRECTION "+dir);
            double sign=dir.equals("maximize")?-1:1;
            double factor=1;
            if(weighted) {
                if(!term.has("weight") || term.get("weight").isJsonNull() || !term.has("scale") || term.get("scale").isJsonNull())
                    throw new IllegalArgumentException("OBJECTIVE_SCALE "+key+" 需要权重和正参考尺度");
                double weight=term.get("weight").getAsDouble(),scale=term.get("scale").getAsDouble();
                if(!Double.isFinite(weight) || weight<0 || !Double.isFinite(scale) || scale<=0)
                    throw new IllegalArgumentException("OBJECTIVE_SCALE "+key);
                positive|=weight>0;
                if(weight==0)continue;
                factor=weight/scale;
            }
            var value=metric(path,term);
            if(value==null) { unknown.add((path.isEmpty()?"":path+".")+key); continue; }
            var score=value.times(factor*sign);
            if(weighted)total=total.add(score);
            else vectors.put(path+"/"+dir+"/"+key+"/"+str(term,"aggregate",""),score);
        }
        if(weighted) {
            if(!positive)throw new IllegalArgumentException("OBJECTIVE_WEIGHT 至少一个权重须为正");
            vectors.put(path+"/weighted",total);
            info.add("score",Json.GSON.toJsonTree(total));
        }
    }
    public int compare(PlacementOrder other) {
        if(!unknown.isEmpty() || !other.unknown.isEmpty())return 2;
        var depths=new TreeSet<>(levels.keySet());
        depths.addAll(other.levels.keySet());
        for(int depth:depths) {
            var left=levels.get(depth);
            var right=other.levels.get(depth);
            if(left==null || right==null)return 2;
            var positions=new TreeSet<>(left.keySet());
            positions.addAll(right.keySet());
            for(int position:positions) {
                var a=left.get(position);
                var b=right.get(position);
                if(a==null || b==null || !a.keySet().equals(b.keySet()))return 2;
                int verdict=0;
                for(String key:a.keySet()) {
                    int sign=a.get(key).compare(b.get(key));
                    if(sign==2 || sign!=0 && verdict!=0 && sign!=verdict)return 2;
                    if(sign!=0)verdict=sign;
                }
                if(verdict!=0)return verdict;
            }
        }
        return 0;
    }
}
