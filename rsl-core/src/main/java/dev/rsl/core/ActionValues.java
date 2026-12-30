package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import java.util.function.Function;
import static dev.rsl.core.Json.obj;

/** Evaluate values at the exact action in a fixed schedule. The judge replays the same
 * expressions from the contacts actually read, never from a requested drive strength. */
public final class ActionValues extends ValueProgram {
    public static final class Missing extends RuntimeException {
        public Missing(String message) { super(message); }
    }

    private final Blueprint bp;
    private final Map<Integer,Object> values=new HashMap<>();
    private final Set<Integer> skipped=new HashSet<>();
    private final Map<Integer,String> gaps=new HashMap<>();
    private String gap;

    public String gap(int slot) { return gaps.get(slot); }
    public boolean skipped(int slot) { return skipped.contains(slot); }
    private void depend(String reason) { if (gap==null) gap=reason; }
    private final Set<Integer> uses=new LinkedHashSet<>();
    private final Map<String,Integer> reads=new LinkedHashMap<>();
    private Function<String,Integer> reader;
    private java.util.function.Supplier<JsonArray> spatialReader;
    private JsonArray spatialReads;
    private AssertionRead spatial;
    private final Map<String,Map<String,Integer>> samples=new HashMap<>();
    private JsonArray historyReads=new JsonArray();
    private JsonObject history;

    public void history(JsonObject evidence) { history=evidence; }
    public void beginTimeline() { samples.clear(); }

    /** Branch guards refer only to slots evaluated earlier, never to live world values. */
    public boolean enabled(JsonObject when,int gt,String phase) {
        if (when==null) return true;
        gap=null;
        try { return Numbers.bool(evaluate(when,gt,phase)) && gap==null; }
        catch (Missing missing) { depend(missing.getMessage()); return false; }
    }
    String conditionGap() { return gap; }

    public void sample(int gt,String phase,Map<String,Integer> values) {
        samples.put(gt+"/"+phase,values);
    }

    private int previous(int gt,String phase,String port) {
        var value=samples.getOrDefault(gt+"/"+phase,Map.of()).get(port);
        if (value==null || value<0 || value>15) throw new Missing("历史样本缺失 "+port+" @ "+gt+" "+phase);
        historyReads.add(obj("gt",gt,"phase",phase,"port",port,"value",value));
        return value;
    }

    public ActionValues(Blueprint bp) { this.bp=bp; }

    public Object value(int slot) {
        Object v=values.get(slot);
        if (v==null) throw new Missing("需要尚未取得的试验值 "+slot);
        return v;
    }

    private int level(String port) {
        Integer n=reader.apply(port);
        if (n==null || n<0 || n>15) throw new Missing("动作阶段缺少实读值 "+port);
        reads.put(port,n);
        return n;
    }

    @Override protected Object observation(JsonObject e,int gt,String phase) {
        String op=e.get("op").getAsString();
        if (op.equals("slot")) {
            int slot=e.get("slot").getAsInt();
            uses.add(slot);
            depend(gap(slot));
            return value(slot);
        }
        if (op.equals("value")) return Signals.read(bp,e,this::level);
        if(Set.of("blockAt","stateAt","quantity","entityCount","loaded","blockTicking","entityTicking").contains(op)) {
            if(spatial==null) {
                spatialReads=spatialReader==null?null:spatialReader.get();
                if(spatialReads==null)throw new Missing("缺少动作位置的空间实读");
                spatial=new AssertionRead(bp,this);
                if(observer!=null)spatial.observeWith(observer);
                for(var point:spatialReads)spatial.spatial(gt,phase,point.getAsJsonObject());
            }
            return spatial.capturedSpatial(e,gt,phase);
        }
        if (op.equals("logistics")) {
            if (history==null) throw new Missing("缺少物流观测");
            var result=LogisticsWait.evaluate(e,history,gt,0);
            if (result==null || !result.has("value") || "INCONCLUSIVE".equals(result.get("status").getAsString()))
                throw new Missing("缺少事件读取 "+e);
            return Aggregates.decode(result.get("value"));
        }
        SignalHistory.Reader history=(at,when)->Signals.read(bp,e,name->previous(at,when,name));
        try {
            if (op.equals("firstRise") || op.equals("firstFall"))
                return SignalHistory.result(SignalHistory.first(op.equals("firstRise"),gt,phase,history));
            if (op.equals("history") || op.equals("lastChange") || op.equals("held"))
                return SignalHistory.query(e,gt,phase,history,ignored->{});
        } catch (Missing missing) {
            if (op.equals("held")) throw missing;
            depend(missing.getMessage());
            return SignalHistory.missing(missing.getMessage());
        }
        throw new IllegalArgumentException("TEST_PHASE 动作阶段无法读取 "+op);
    }

    public JsonObject capture(Scenario.Action action,Function<String,Integer> sample) {
        return capture(action,sample,null);
    }
    public JsonObject capture(Scenario.Action action,Function<String,Integer> sample,
                              java.util.function.Supplier<JsonArray> points) {
        var data=action.data();
        int id=data.get("slot").getAsInt();
        reader=sample;
        spatialReader=points;
        spatialReads=null;
        spatial=null;
        gap=null;
        uses.clear();
        reads.clear();
        historyReads=new JsonArray();
        String phase=data.has("phase")?data.get("phase").getAsString():"action";
        var trace=obj("slot",id,"gt",action.gt(),"phase",phase);
        try {
            boolean enabled=!data.has("when") || Numbers.bool(evaluate(data.getAsJsonObject("when"),action.gt(),phase));
            if (gap!=null) throw new Missing(gap);
            if (!enabled) {
                skipped.add(id);
                trace.addProperty("status","SKIPPED");
            } else {
                Object result=evaluate(data.getAsJsonObject("expression"),action.gt(),phase);
                values.put(id,result);
                trace.addProperty("status","OK");
                trace.add("value",Json.GSON.toJsonTree(result));
            }
        } catch (Missing missing) {
            depend(missing.getMessage());
        } catch (IllegalArgumentException | ArithmeticException | UnsupportedOperationException | IndexOutOfBoundsException err) {
            trace.addProperty("status","ERROR");
            trace.addProperty("message",err.getMessage());
        } finally {
            reader=null;
            spatialReader=null;
            spatial=null;
        }
        if (gap!=null) {
            gaps.put(id,gap);
            trace.addProperty("status","INCONCLUSIVE");
            trace.addProperty("message",gap);
        }
        if (!historyReads.isEmpty()) trace.add("history",historyReads);
        if (spatialReads!=null) trace.add("spatialReads",spatialReads);
        trace.add("reads",Json.GSON.toJsonTree(reads));
        trace.add("uses",Json.GSON.toJsonTree(uses));
        return trace;
    }

    /** Resolve one pre-checked action from its value. Missing or unselected inputs never write. */
    public Scenario.Action resolve(Scenario.Action action) {
        if(action.kind().equals("inject"))return InjectionTarget.resolve(bp,action);
        if (!action.kind().equals("drive") || !action.data().has("slot")) return action;
        var data=action.data();
        int id=data.get("slot").getAsInt();
        if (skipped(id) || gap(id)!=null || !values.containsKey(id)) return null;
        Object v=values.get(id);
        if (data.has("lane")) {
            int lane=data.get("lane").getAsInt();
            v=Signals.laneGroup(v,data.get("width").getAsInt()).slice(lane,lane+1);
        }
        int strength=Signals.strength(bp.port(action.port()),v);
        var request=data.deepCopy();
        request.addProperty("value",strength);
        return new Scenario.Action(action.gt(),action.kind(),action.port(),request,action.source());
    }
}
