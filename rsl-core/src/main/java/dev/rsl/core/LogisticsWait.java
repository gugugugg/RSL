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

    public static JsonObject transport(JsonObject history) { return FlowTransport.describe(history); }

    public static JsonObject collection(JsonObject history,JsonObject query,JsonObject window,int deadlineGt) {
        return FlowCollection.review(history,query,window,deadlineGt);
    }

    static JsonObject prefix(JsonObject history,int gt,int throughSeq,boolean pre) {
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
        for(String key:List.of("subscriptions","holders","semanticRevision","trial","observed","capabilities"))
            if(history.has(key))prefix.add(key,history.get(key));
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
        final boolean v3;
        Resolve(JsonObject history) {
            this.history=history;
            v3=Semantics.isV3(str(history,"semanticRevision",Semantics.current()));
        }

        private List<JsonObject> facts(String kind,String alias,int start,int until,JsonObject filter) {
            var matches=new ArrayList<JsonObject>();
            for(var e:array(history,"facts")) {
                var f=e.getAsJsonObject();
                if(!kind.equals(str(f,"kind","")))continue;
                if(alias!=null && !alias.equals(str(f,"alias","")))continue;
                if(filter!=null && filter.has("region") && !filter.get("region").equals(f.get("region")))continue;
                if(filter!=null && !str(filter,"by","point").equals(str(f,"by","point")))continue;
                if(filter!=null && filter.has("entity") && !filter.get("entity").equals(f.get("entity")))continue;
                if(v3 && (!f.has("gt") || !f.has("seq")))throw new Gap("FACT_ORDER_MISSING");
                if(num(f,"seq",-1)<=start || num(f,"gt",0)>until)continue;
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
            if(!f.has("drops") || v3 && !f.get("drops").isJsonObject())throw new Gap("DEATH_DROPS_MISSING");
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
            if(v3) {
                if(!row.has("cursorSeq") || !row.has("fromGt"))throw new Gap("SUBSCRIPTION_BOUNDARY_MISSING");
                if(row.has("expression"))for(String field:List.of("op","name","region","item","entity","by","source"))
                    if(!Objects.equals(expr.get(field),row.getAsJsonObject("expression").get(field)))
                        throw new Gap("SUBSCRIPTION_BINDING_MISMATCH");
            }
            var bound=expr.deepCopy();
            for(String k:List.of("fromGt","cursorSeq"))bound.add(k,row.get(k));
            return bound;
        }

        private List<JsonObject> births(JsonObject filter,int until) {
            var selected=facts("naturalSpawn",null,num(filter,"cursorSeq",-1),until,filter);
            if(!v3)return selected;
            var children=new HashSet<String>();
            for(var child:facts("child",null,-1,until,null))children.add(str(child,"uuid",""));
            var seen=new HashSet<String>();
            var distinct=new ArrayList<JsonObject>();
            for(var birth:selected) {
                String uuid=str(birth,"uuid",null);
                if(uuid==null)throw new Gap("NATURAL_SPAWN_IDENTITY_MISSING");
                if(!children.contains(uuid) && seen.add(uuid))distinct.add(birth);
            }
            return distinct;
        }

        private JsonObject read(JsonObject expr,int cursor,int until) {
            if(v3 && "false".equals(str(history,"observed","true")))throw new Gap("HISTORY_NOT_OBSERVED");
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
                    var witness=obj("op","logistics","name","witness","gt",hit,"seq",v3 && rows.isEmpty()?-1:sequence);
                    if(v3) {
                        witness.addProperty("alias",alias);
                        witness.addProperty("fact",name);
                    }
                    return witness;
                }
                case "count","deathDrops" -> {
                    var batch="count".equals(name)?source:expr;
                    if("batch".equals(str(batch,"op",""))) {
                        String alias=str(batch,"name","");
                        int count=injected(alias,until);
                        return v3?obj("op","logistics","name","injectedCount","alias",alias,"value",count):
                                obj("op","const","value",count);
                    }
                    var f=drops(batch,until);
                    var resolved=obj("op","logistics","name","settledCount","gt",settlement,
                            "value",num(f.getAsJsonObject("drops"),str(batch,"item",""),0));
                    if(v3) {
                        resolved.addProperty("seq",settlementSeq);
                        resolved.add("alias",f.get("alias"));
                        resolved.add("item",batch.get("item"));
                    }
                    return resolved;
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
                    for(var f:births(expr,until))times.add(v3?obj("gt",f.get("gt"),"seq",f.get("seq")):f.get("gt"));
                    var resolved=obj("op","logistics","name","spawnCount","times",times);
                    if(v3 && expr.has("subscription"))resolved.add("subscription",expr.get("subscription"));
                    return resolved;
                }
                case "newDeliveries","deliveredOnce" -> {
                    var query=obj("targets",targets(expr.getAsJsonObject("region")));
                    if(expr.has("item"))query.add("item",expr.get("item"));
                    if(source==null)query.addProperty("batch","*");
                    else if("deathDrops".equals(str(source,"name","")) && "logistics".equals(str(source,"op",""))) {
                        var f=drops(source,until);
                        if(v3 && !f.has("batch"))throw new Gap("DEATH_BATCH_MISSING");
                        query.add("batch",f.get("batch"));
                        query.add("item",source.get("item"));
                        if(v3)query.addProperty("dropOnly",true);
                    } else if("naturalSpawns".equals(str(source,"name","")) && "logistics".equals(str(source,"op",""))) {
                        if(!history.has("facts"))throw new Gap("NATURAL_SPAWNS_MISSING");
                        var batches=new LinkedHashSet<String>();
                        var family=new HashSet<String>();
                        for(var f:births(source,until)) {
                            if(v3 && !f.has("batch"))throw new Gap("NATURAL_SPAWN_BATCH_MISSING");
                            batches.add(str(f,"batch",""));
                            if(v3)family.add(str(f,"uuid",""));
                        }
                        for(var f:facts("child",null,num(source,"cursorSeq",-1),until,null)) {
                            if(v3 && !f.has("parent") && batches.contains(str(f,"batch","")))
                                throw new Gap("CHILD_PARENT_MISSING");
                            if(v3 && f.has("parent")?family.contains(str(f,"parent","")):batches.contains(str(f,"batch",""))) {
                                if(v3 && (!f.has("alias") || !f.has("uuid")))throw new Gap("CHILD_IDENTITY_MISSING");
                                batches.add(str(f,"alias",""));
                                if(v3)family.add(str(f,"uuid",""));
                            }
                        }
                        // A cohort may have been subscribed before its delivery stream. Drops
                        // already in transit at the second subscription belong to the prior window.
                        int after=num(expr,"cursorSeq",-1);
                        if(v3)query.addProperty("dropOnly",true);
                        else for(var e:array(history,"events")) {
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
                    var result=obj("op","logistics","name","quantity","id",id);
                    if(v3 && source!=null && "naturalSpawns".equals(str(source,"name",""))) {
                        if(source.has("subscription"))result.add("subscription",source.get("subscription"));
                        if(expr.has("subscription"))result.add("deliverySubscription",expr.get("subscription"));
                    }
                    return result;
                }
                default -> throw new Gap("UNSUPPORTED_LOGISTICS_"+name);
            }
        }

        private JsonArray targets(JsonObject region) {
            if(v3 && region==null)throw new Gap("TARGET_BINDING_MISSING");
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
                if(o.has("op") && o.get("op").isJsonPrimitive() && "logistics".equals(str(o,"op",""))) {
                    try { return read(o,cursor,until); }
                    catch(Gap missing) {
                        if(!v3)throw missing;
                        // Binding a skipped branch must not turn an independent reading into a gap.
                        return obj("op","logistics","name","missing","reason",missing.getMessage());
                    }
                }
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
            JsonObject window;
            try { window=rateWindow(clauses,history); }
            catch(Gap missing) {
                if(!Semantics.isV3(str(history,"semanticRevision",Semantics.current())))throw missing;
                window=null;
            }
            if(window!=null)history=prefix(history,num(window,"toGt",0),num(window,"throughSeq",-1),true);
            else if(Semantics.isV3(str(history,"semanticRevision",Semantics.current()))) {
                int end=Integer.MIN_VALUE;
                for(var v:clauses)end=Math.max(end,num(v.getAsJsonObject(),"deadlineGt",num(history,"gt",0)));
                if(end!=Integer.MIN_VALUE && end<num(history,"gt",end))history=prefix(history,end,Integer.MAX_VALUE,false);
            }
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
            if(context.v3) {
                for(String key:List.of("facts","trial","observed","capabilities"))
                    if(history.has(key))request.add(key,history.get(key));
                request.addProperty("semanticRevision",Semantics.V3);
            } else if(history.has("semanticRevision"))request.add("semanticRevision",history.get("semanticRevision"));
            var result=FlowLedger.review(request,observations);
            if(window!=null)result.add("window",window);
            if(!context.v3 && context.sequence>=0)result.addProperty("matchedSeq",context.sequence);
            if(context.settlement>=0) {
                result.addProperty("settlementGt",context.settlement);
                result.addProperty("settlementSeq",context.settlementSeq);
            }
            if(result.has("checks") && !result.getAsJsonArray("checks").isEmpty()) {
                var first=result.getAsJsonArray("checks").get(0).getAsJsonObject();
                for(String key:List.of("value","minimum","maximum","matchedGt","matchedSeq","firstViolationGt","reason","readSet","gapIndexes","comparison"))
                    if(first.has(key))result.add(key,first.get(key));
            }
            return result;
        } catch(Gap missing) {
            return obj("status","INCONCLUSIVE","reason",missing.getMessage());
        }
    }
}
