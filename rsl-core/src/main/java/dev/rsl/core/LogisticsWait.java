package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Shared online/offline interpretation. Inputs contain observations, never conclusions. */
public final class LogisticsWait {
    private LogisticsWait() {}

    static String str(JsonObject o,String key,String fallback) {
        return o!=null && o.has(key) && !o.get(key).isJsonNull()?o.get(key).getAsString():fallback;
    }
    static int num(JsonObject o,String key,int fallback) {
        return o!=null && o.has(key)?o.get(key).getAsBigDecimal().intValueExact():fallback;
    }
    static JsonArray array(JsonObject o,String key) {
        return o!=null && o.has(key)?o.getAsJsonArray(key):new JsonArray();
    }

    public static JsonObject evaluate(JsonObject expression,JsonObject history,int gt,int cursorSeq) {
        return online(expression,history,gt,gt,cursorSeq,false,null);
    }

    public static JsonObject eventually(JsonObject expression,JsonObject history,int fromGt,int gt,int cursorSeq) {
        return eventually(expression,history,fromGt,gt,cursorSeq,null);
    }

    public static JsonObject eventually(JsonObject expression,JsonObject history,int fromGt,int gt,int cursorSeq,
                                          AssertionRead observations) {
        return online(expression,history,fromGt,gt,cursorSeq,true,observations);
    }

    private static JsonObject online(JsonObject expression,JsonObject history,int fromGt,int gt,int cursorSeq,
                                     boolean eventual,AssertionRead observations) {
        if(!contains(expression))return null;
        var clauses=new JsonArray();
        clauses.add(obj("expression",expression,"mode",eventual?"eventually":"once","fromGt",fromGt,"deadlineGt",gt,
                "cursorSeq",cursorSeq));
        // During offline input replay, future inventory observations must not resolve an earlier wait.
        if(history!=null && num(history,"gt",gt)>gt)history=prefix(history,gt,Integer.MAX_VALUE,false);
        return review(clauses,history,observations);
    }

    private static JsonObject prefix(JsonObject history,int gt,int throughSeq,boolean pre) {
        var prefix=obj("gt",gt);
        for(String key:List.of("events","samples","facts","gaps")) {
            if(!history.has(key))continue;
            var rows=new JsonArray();
            for(var r:array(history,key)) {
                var row=r.getAsJsonObject();
                int at=num(row,"gt",0);
                if(at>gt || num(row,"seq",-1)>throughSeq)continue;
                if(pre && at==gt && Set.of("post","action").contains(str(row,"phase","")))continue;
                rows.add(r);
            }
            prefix.add(key,rows);
        }
        for(String key:List.of("subscriptions","holders"))if(history.has(key))prefix.add(key,history.get(key));
        return prefix;
    }

    private static JsonObject rateWindow(JsonArray clauses,JsonObject history) {
        if(clauses.size()!=1)return null;
        var clause=clauses.get(0).getAsJsonObject();
        var expression=clause.getAsJsonObject("expression");
        var rate=singleRate(expression);
        if(rate==null)return null;
        var source=new Resolve(history).stream(rate.getAsJsonObject("source"));
        int from=num(source,"fromGt",num(source,"startGt",0));
        int to=num(clause,"deadlineGt",num(history,"gt",0));
        if(to<=from)throw new Gap("ZERO_OBSERVATION_WINDOW");
        for(var e:array(history,"samples")) {
            var cut=e.getAsJsonObject();
            if(num(cut,"gt",-1)==to && "pre".equals(str(cut,"phase","")))
                return obj("fromGt",from,"toGt",to,"phase","pre","cursorSeq",num(source,"cursorSeq",-1),
                        "throughSeq",num(cut,"seq",-1),"windowGt",to-from);
        }
        if(Set.of("eventually","always").contains(str(clause,"mode","once")))return null;
        throw new Gap("RATE_END_SAMPLE_MISSING");
    }

    private static JsonObject singleRate(JsonObject expression) {
        if(expression==null)return null;
        if("logistics".equals(str(expression,"op","")) && "rate".equals(str(expression,"name","")))return expression;
        JsonObject result=null;
        for(String key:List.of("left","right","arg","expression"))if(expression.has(key) && expression.get(key).isJsonObject()) {
            var rate=singleRate(expression.getAsJsonObject(key));
            if(rate==null)continue;
            if(result!=null)return null;
            result=rate;
        }
        return result;
    }

    public static boolean contains(JsonElement expression) {
        if(expression==null)return false;
        if(expression.isJsonObject()) {
            var o=expression.getAsJsonObject();
            if(o.has("op") && o.get("op").isJsonPrimitive() && "logistics".equals(str(o,"op","")))return true;
            for(var entry:o.entrySet())if(contains(entry.getValue()))return true;
        } else if(expression.isJsonArray())for(var child:expression.getAsJsonArray())if(contains(child))return true;
        return false;
    }

    private static final class Gap extends RuntimeException {
        @java.io.Serial private static final long serialVersionUID=1L;
        Gap(String reason) { super(reason); }
    }
    private static final class Resolve {
        final JsonObject history;
        final JsonArray queries=new JsonArray();
        final Map<JsonObject,String> ids=new LinkedHashMap<>();
        int sequence=-1,settlement=-1,settlementSeq=-1;
        Resolve(JsonObject history) { this.history=history; }

        private List<JsonObject> facts(String kind,String alias,int start,int until,JsonObject filter) {
            var matches=new ArrayList<JsonObject>();
            for(var e:array(history,"facts")) {
                var f=e.getAsJsonObject();
                if(!kind.equals(str(f,"kind","")) || num(f,"seq",-1)<=start || num(f,"gt",0)>until)continue;
                if(alias!=null && !alias.equals(str(f,"alias","")))continue;
                if(filter!=null && filter.has("region") && !filter.get("region").equals(f.get("region")))continue;
                if(filter!=null && !str(filter,"by","point").equals(str(f,"by","point")))continue;
                if(filter!=null && filter.has("entity") && !filter.get("entity").equals(f.get("entity")))continue;
                matches.add(f);
            }
            return matches;
        }

        private JsonObject drops(JsonObject expr,int until) {
            var source=expr.getAsJsonObject("source");
            String alias=str(source,"name","");
            var rows=facts("settled",alias,-1,until,null);
            if(rows.isEmpty())throw new Gap("DEATH_NOT_SETTLED");
            if(rows.size()!=1)throw new Gap("AMBIGUOUS_DEATH_SETTLEMENT");
            var f=rows.getFirst();
            for(String kind:List.of("injected","killedIn"))for(var prior:facts(kind,alias,-1,until,null)) {
                if(prior.has("uuid") && !prior.get("uuid").equals(f.get("uuid")))
                    throw new Gap("DEATH_IDENTITY_MISMATCH");
                if(num(prior,"seq",-1)>=num(f,"seq",-1))throw new Gap("DEATH_SETTLEMENT_ORDER");
            }
            if(!f.has("drops"))throw new Gap("DEATH_DROPS_MISSING");
            settlement=num(f,"gt",-1);
            settlementSeq=num(f,"seq",-1);
            return f;
        }

        private int injected(String alias,int until) {
            int count=0;
            boolean found=false;
            for(var e:array(history,"events")) {
                var event=e.getAsJsonObject();
                if(num(event,"gt",0)>until || !"inject".equals(str(event,"kind",""))
                        || !alias.equals(str(event,"batch","")))continue;
                count=Math.addExact(count,num(event,"count",0));
                found=true;
            }
            if(!found)throw new Gap("INJECTION_MISSING");
            return count;
        }

        private JsonObject stream(JsonObject expr) {
            if(expr==null || !expr.has("subscription"))return expr;
            var subscriptions=history.getAsJsonObject("subscriptions");
            String id=expr.get("subscription").getAsString();
            if(subscriptions==null || !subscriptions.has(id))throw new Gap("SUBSCRIPTION_MISSING");
            var row=subscriptions.getAsJsonObject(id);
            var bound=expr.deepCopy();
            for(String k:List.of("fromGt","cursorSeq"))bound.add(k,row.get(k));
            return bound;
        }

        private JsonObject read(JsonObject expr,int cursor,int until) {
            expr=stream(expr);
            String name=str(expr,"name","");
            var source=stream(expr.getAsJsonObject("source"));
            switch(name) {
                case "entered","killedIn" -> {
                    String alias=str(source,"name","");
                    var rows=facts(name,alias,cursor,until,expr);
                    if(rows.isEmpty() && facts("injected",alias,-1,until,null).isEmpty())
                        throw new Gap("ENTITY_EVENTS_MISSING");
                    int hit=Integer.MAX_VALUE;
                    if(!rows.isEmpty()) {
                        hit=num(rows.getFirst(),"gt",-1);
                        sequence=num(rows.getFirst(),"seq",-1);
                    }
                    return obj("op","logistics","name","witness","gt",hit,"seq",sequence);
                }
                case "count","deathDrops" -> {
                    var batch="count".equals(name)?source:expr;
                    if("batch".equals(str(batch,"op","")))
                        return obj("op","const","value",injected(str(batch,"name",""),until));
                    var f=drops(batch,until);
                    return obj("op","logistics","name","settledCount","gt",settlement,
                            "value",num(f.getAsJsonObject("drops"),str(batch,"item",""),0));
                }
                case "rate" -> {
                    int from=num(source,"fromGt",num(source,"startGt",0));
                    if(until<=from)throw new Gap("ZERO_OBSERVATION_WINDOW");
                    var stream=read(source,cursor,until);
                    stream.addProperty("rateFrom",from);
                    return stream;
                }
                case "naturalSpawns" -> {
                    if(!history.has("facts"))throw new Gap("NATURAL_SPAWNS_MISSING");
                    var times=new JsonArray();
                    for(var f:facts("naturalSpawn",null,num(expr,"cursorSeq",-1),until,expr))
                        times.add(f.get("gt"));
                    return obj("op","logistics","name","spawnCount","times",times);
                }
                case "newDeliveries","deliveredOnce" -> {
                    var query=obj("targets",targets(expr.getAsJsonObject("region")));
                    if(expr.has("item"))query.add("item",expr.get("item"));
                    if(source==null)query.addProperty("batch","*");
                    else if("deathDrops".equals(str(source,"name","")) && "logistics".equals(str(source,"op",""))) {
                        var f=drops(source,until);
                        query.add("batch",f.get("batch"));
                        query.add("item",source.get("item"));
                    } else if("naturalSpawns".equals(str(source,"name","")) && "logistics".equals(str(source,"op",""))) {
                        if(!history.has("facts"))throw new Gap("NATURAL_SPAWNS_MISSING");
                        var batches=new LinkedHashSet<String>();
                        for(var f:facts("naturalSpawn",null,num(source,"cursorSeq",-1),until,source))
                            batches.add(str(f,"batch",""));
                        for(var f:facts("child",null,num(source,"cursorSeq",-1),until,null))
                            if(batches.contains(str(f,"batch","")))batches.add(str(f,"alias",""));
                        // A cohort may have been subscribed before its delivery stream. Drops
                        // already in transit at the second subscription belong to the prior window.
                        int after=num(expr,"cursorSeq",-1);
                        for(var e:array(history,"events")) {
                            var event=e.getAsJsonObject();
                            if(num(event,"seq",0)>after)break;
                            if("drop".equals(str(event,"kind","")))batches.remove(str(event,"batch",""));
                        }
                        query.add("batches",Json.GSON.toJsonTree(batches));
                    } else {
                        String alias=str(source,"name","");
                        injected(alias,until);
                        query.addProperty("batch",alias);
                    }
                    if(expr.has("cursorSeq"))query.add("cursorSeq",expr.get("cursorSeq"));
                    String id=ids.computeIfAbsent(query,key->{
                        var q=key.deepCopy();
                        String label="q"+queries.size();
                        q.addProperty("id",label);
                        queries.add(q);
                        return label;
                    });
                    return obj("op","logistics","name","quantity","id",id);
                }
                default -> throw new Gap("UNSUPPORTED_LOGISTICS_"+name);
            }
        }

        private JsonArray targets(JsonObject region) {
            if(region.has("targets"))return region.getAsJsonArray("targets");
            var targets=new JsonArray();
            String slot=region.has("slot")?"#"+region.get("slot").getAsInt():"";
            if(region.has("entityName")) {
                String alias=region.get("entityName").getAsString();
                String holder=str(history.getAsJsonObject("holders"),alias,null);
                if(holder==null)throw new Gap("ENTITY_HOLDER_MISSING_"+alias);
                targets.add(holder+slot);
            } else for(var p:array(region,"positions")) {
                var pos=Json.GSON.fromJson(p,Pos.class);
                targets.add(holder(str(region,"part",""),pos)+slot);
            }
            if(targets.isEmpty())throw new Gap("TARGET_BINDING_MISSING");
            return targets;
        }

        JsonElement transform(JsonElement e,int cursor,int until) {
            if(e.isJsonObject()) {
                var o=e.getAsJsonObject();
                if(o.has("op") && o.get("op").isJsonPrimitive() && "logistics".equals(str(o,"op","")))
                    return read(o,cursor,until);
                var r=new JsonObject();
                for(var field:o.entrySet())r.add(field.getKey(),transform(field.getValue(),cursor,until));
                return r;
            }
            if(e.isJsonArray()) {
                var r=new JsonArray();
                for(var item:e.getAsJsonArray())r.add(transform(item,cursor,until));
                return r;
            }
            return e;
        }
    }
    public static String holder(String part,Pos p) { return part+"@"+p.x()+","+p.y()+","+p.z(); }

    public static JsonObject review(JsonArray clauses,JsonObject history) {
        return review(clauses,history,null);
    }
    public static JsonObject review(JsonArray clauses,JsonObject history,AssertionRead observations) {
        if(history==null)return obj("status","INCONCLUSIVE","reason","MISSING_LOGISTICS_HISTORY");
        try {
            // A later action at the same game tick may change inventory. The reported
            // rate, its attribution bounds and its supporting totals share one cut.
            var window=rateWindow(clauses,history);
            if(window!=null)history=prefix(history,num(window,"toGt",0),num(window,"throughSeq",-1),true);
            var context=new Resolve(history);
            var group=new JsonArray();
            for(var e:clauses) {
                var row=e.getAsJsonObject().deepCopy();
                int cursor=num(row,"cursorSeq",-1);
                int until=num(row,"deadlineGt",num(history,"gt",0));
                row.add("expression",context.transform(row.get("expression"),cursor,until));
                group.add(row);
            }
            var checks=new JsonArray();
            if(group.size()==1)checks.add(group.get(0)); else checks.add(obj("all",group));
            var request=new JsonObject();
            request.add("events",array(history,"events"));
            request.add("queries",context.queries);
            request.add("checks",checks);
            for(String key:List.of("samples","gaps","gt"))if(history.has(key))request.add(key,history.get(key));
            var result=FlowLedger.review(request,observations);
            if(window!=null)result.add("window",window);
            if(context.sequence>=0)result.addProperty("matchedSeq",context.sequence);
            if(context.settlement>=0) {
                result.addProperty("settlementGt",context.settlement);
                result.addProperty("settlementSeq",context.settlementSeq);
            }
            if(result.has("checks") && !result.getAsJsonArray("checks").isEmpty()) {
                var first=result.getAsJsonArray("checks").get(0).getAsJsonObject();
                for(String key:List.of("value","minimum","maximum","matchedGt","matchedSeq","firstViolationGt","reason"))
                    if(first.has(key))result.add(key,first.get(key));
            }
            return result;
        } catch(Gap missing) {
            return obj("status","INCONCLUSIVE","reason",missing.getMessage());
        }
    }
}
