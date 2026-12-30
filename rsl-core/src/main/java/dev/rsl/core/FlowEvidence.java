package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.core.LogisticsWait.*;

/** Connect opening balances, transfers, conversions and family links across observation cuts.
 * A disconnected origin is usable only when its own balance has a recorded start and every
 * unaccounted endpoint is bounded. Unscoped gaps remain dependencies of the whole domain. */
final class FlowEvidence {
    private static final Set<String> STOCK=Set.of("UNOBSERVED_CREATION","UNOBSERVED_DESTINATION",
            "UNRESOLVED_TRANSFER","HOLDER_UNLOADED","HOLDER_UNOPENED","CONVERSION_ORIGIN_UNRESOLVED","UNKNOWN_DESTINATION",
            "UNKNOWN_ORIGIN","MISSING_COMPONENTS","MISSING_HOLDER_INSTANCE","MIXED_CONVERSION_UNITS",
            "INJECTION_READBACK","TAKE_READBACK","MERGE_READBACK","PLAYER_PICKUP_READBACK","DISPENSE_READBACK",
            "HOPPER_READBACK","BYPRODUCT_READBACK","FURNACE_READBACK","DROP_MOVEMENT_MISSING","DROP_SETTLEMENT_MISSING");
    private final Map<String,String> components=new HashMap<>();
    private final Set<String> observedSources=new HashSet<>();
    private final Map<String,Set<String>> slots=new HashMap<>();
    private final Map<String,Set<Integer>> queryGaps=new LinkedHashMap<>();
    private final Map<String,Set<String>> closedComponents=new HashMap<>();
    private final Set<Integer> contradictions=new LinkedHashSet<>();
    private final Map<String,Integer> upper=new HashMap<>(),firstGap=new HashMap<>();
    private final Map<Integer,Map<String,JsonObject>> reads=new LinkedHashMap<>();
    private final Map<Integer,Set<Integer>> affected=new LinkedHashMap<>();
    private final Map<Integer,Set<Integer>> dependencies=new LinkedHashMap<>();
    private JsonObject activeRead;
    private final JsonArray gaps;
    private final Map<Integer,JsonObject> bySeq=new HashMap<>();
    private final Map<String,JsonObject> settlements=new HashMap<>();
    private final Map<String,JsonObject> balances=new LinkedHashMap<>();
    private final boolean nativeOperations;
    private final Map<Integer,Integer> planIndexes=new HashMap<>();
    private final Map<Integer,Integer> checkIndexes=new HashMap<>();
    private final Set<Integer> stockGaps=new LinkedHashSet<>();
    private final String joint;

    FlowEvidence(JsonObject history,JsonArray gaps) {
        this.gaps=gaps;
        nativeOperations=array(history,"capabilities").contains(new JsonPrimitive("inventory.flows/1"));
        String trial=str(history,"trial","trial");
        joint=trial+"/history@"+num(history,"gt",0)+"/"+array(history,"events").size();
        for(var e:array(history,"gaps"))gaps.add(e.deepCopy());
        for(var f:array(history,"facts")) {
            var fact=f.getAsJsonObject();
            String a=node("source:",fact,"batch");
            for(String key:List.of("uuid","alias","parent"))join(a,node("source:",fact,key));
            if("settled".equals(str(fact,"kind","")) && fact.has("drops") && fact.get("drops").isJsonObject() && fact.has("batch")) {
                String batch=str(fact,"batch","");
                settlements.put(batch,fact);
                if(fact.getAsJsonObject("drops").isEmpty())observedSources.add(batch);
            }
        }
    }

    private static String node(String prefix,JsonObject row,String key) {
        var value=str(row,key,null);
        return value==null?null:prefix+value;
    }
    private String root(String key) {
        if(key==null)return null;
        String top=key;
        while(components.containsKey(top))top=components.get(top);
        if(!key.equals(top))components.put(key,top);
        return top;
    }
    private void join(String a,String b) {
        if(a==null || b==null)return;
        a=root(a);
        b=root(b);
        if(!a.equals(b))components.put(b,a);
    }
    private String holder(String place) {
        if(place==null)return null;
        String key="holder:"+place;
        int i=place.lastIndexOf('#');
        if(i>0)slots.computeIfAbsent(place.substring(0,i),k->new LinkedHashSet<>()).add(key);
        return key;
    }
    void event(JsonObject e,int seq) {
        bySeq.put(seq,e);
        String id="event:"+seq;
        for(String key:List.of("from","to","at"))join(id,holder(str(e,key,null)));
        join(id,node("operation:",e,"operation"));
        join(id,node("source:",e,"source"));
        join(id,node("source:",e,"batch"));
        if(nativeOperations && (e.has("from") || e.has("to"))) {
            if(!e.has("components") || e.has("outputItem") && !e.has("outputComponents"))
                missing(e,seq,"MISSING_COMPONENTS");
            if(e.has("from") && !e.has("fromInstance") || e.has("to") && !e.has("toInstance"))
                missing(e,seq,"MISSING_HOLDER_INSTANCE");
        }
        boolean birth=Set.of("initial","inject","drop","generate","create").contains(str(e,"kind",""));
        if(birth && e.has("batch") && !flag(e,"originUnknown"))observedSources.add(str(e,"batch",""));
        for(var candidate:array(e,"candidateBatches")) {
            join(id,"source:"+candidate.getAsString());
            if(birth)observedSources.add(candidate.getAsString());
        }
    }
    private void change(String item,String term,int amount,boolean increase) {
        var balance=balances.computeIfAbsent(item,k->obj("item",k,"unit","item","ending",0));
        balance.addProperty(term,Math.addExact(num(balance,term,0),amount));
        balance.addProperty("ending",Math.addExact(num(balance,"ending",0),increase?amount:-amount));
    }
    void accounted(JsonObject e) {
        int n=num(e,"count",0);
        String item=str(e,"item","");
        switch(str(e,"kind","")) {
            case "initial" -> change(item,"initial",n,true);
            case "inject" -> change(item,"injected",n,true);
            case "drop" -> change(item,"dropped",n,true);
            case "create","generate" -> change(item,flag(e,"originUnknown")?"unknownOrigin":"created",n,true);
            case "consume" -> change(item,"consumed",n,false);
            case "destroy","despawn" -> change(item,"lost",n,false);
            case "remove" -> change(item,"unknownDestination",n,false);
            case "convert" -> {
                change(item,"convertedInput",n,false);
                change(str(e,"outputItem",""),"convertedOutput",num(e,"outCount",n),true);
            }
            default -> { if(flag(e,"external"))change(item,"externalReceipts",n,false); }
        }
    }

    static boolean flag(JsonObject o,String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).getAsBoolean();
    }

    void missing(JsonObject e,int seq,String reason) {
        for(var g:gaps) {
            var gap=g.getAsJsonObject();
            if(seq==num(gap,"seq",-1) && reason.equals(str(gap,"reason","")))return;
        }
        var detail=new JsonObject();
        for(String k:List.of("from","to","item","components","batch","operation","count","outputItem","outCount"))
            if(e.has(k))detail.add(k,e.get(k));
        gaps.add(obj("reason",reason,"seq",seq,"gt",num(e,"gt",0),"detail",detail));
    }

    private void addEndpoint(Set<String> endpoints,JsonObject item) {
        for(String key:List.of("from","to","at","holder","sourceSlot","recipientSlot"))if(item.has(key)) {
            if(!item.get(key).isJsonPrimitive())continue;
            String value=str(item,key,null);
            if(value==null)continue;
            endpoints.add(root(holder(value)));
            for(String slot:slots.getOrDefault(value,Set.of()))endpoints.add(root(slot));
        }
        for(String key:List.of("uuid","batch","source","alias","parent"))if(item.has(key) && item.get(key).isJsonPrimitive())
            endpoints.add(root(node("source:",item,key)));
        for(String key:List.of("before","after","sourceBefore","sourceAfter","recipientBefore","recipientAfter"))
            if(item.has(key) && item.get(key).isJsonObject())addEndpoint(endpoints,item.getAsJsonObject(key));
        if(item.has("operation"))endpoints.add(root(node("operation:",item,"operation")));
        endpoints.remove(null);
    }

    private void verifyDrops() {
        var observed=new HashMap<String,Map<String,Integer>>();
        for(var line:bySeq.entrySet()) {
            var event=line.getValue();
            if(!"drop".equals(str(event,"kind","")))continue;
            String batch=str(event,"batch","");
            var fact=settlements.get(batch);
            if(fact==null) {
                if(nativeOperations)missing(event,line.getKey(),"DROP_SETTLEMENT_MISSING");
                continue;
            }
            String item=str(event,"item","");
            int count=observed.computeIfAbsent(batch,k->new HashMap<>()).merge(item,num(event,"count",0),Math::addExact);
            if(count>num(fact.getAsJsonObject("drops"),item,0) ||
                    event.has("source") && !event.get("source").equals(fact.get("uuid")) ||
                    num(fact,"seq",Integer.MAX_VALUE)<=line.getKey())
                contradiction(line.getKey(),num(event,"gt",0),"掉落实物与死亡结算的来源、数量或顺序不符");
        }
        for(var pair:settlements.entrySet()) {
            var fact=pair.getValue();
            for(var count:fact.getAsJsonObject("drops").entrySet())
                if(observed.getOrDefault(pair.getKey(),Map.of()).getOrDefault(count.getKey(),0)<count.getValue().getAsInt())
                    missing(fact,num(fact,"seq",-1),"DROP_MOVEMENT_MISSING");
        }
    }

    void bind(JsonArray queries) {
        if(queries.asList().stream().anyMatch(q->flag(q.getAsJsonObject(),"dropOnly")))verifyDrops();
        var outgoing=new ArrayList<String>();
        var incoming=new ArrayList<String>();
        boolean unbounded=false;
        for(int i=0;i<gaps.size();i++) {
            var gap=gaps.get(i).getAsJsonObject();
            String reason=str(gap,"reason","");
            if(STOCK.contains(reason))stockGaps.add(i);
            var endpoints=new LinkedHashSet<String>();
            addEndpoint(endpoints,gap);
            if(gap.has("detail") && gap.get("detail").isJsonObject())addEndpoint(endpoints,gap.getAsJsonObject("detail"));
            int seq=num(gap,"seq",-1);
            var e=bySeq.get(seq);
            if(e!=null && (flag(e,"originUnknown") || flag(e,"destinationUnknown") || contradictions.contains(i) ||
                    "convert".equals(str(e,"kind","")) && reason.equals("CONVERSION_ORIGIN_UNRESOLVED")))
                endpoints.add(root("event:"+seq));
            if(endpoints.isEmpty())unbounded=true;
            String gapNode="gap:"+i;
            for(String endpoint:endpoints)join(gapNode,endpoint);
            switch(reason) {
                case "UNOBSERVED_CREATION","UNKNOWN_ORIGIN" -> incoming.add(gapNode);
                case "UNOBSERVED_DESTINATION","UNKNOWN_DESTINATION" -> outgoing.add(gapNode);
                case "HOLDER_UNLOADED","UNRESOLVED_TRANSFER","HOPPER_READBACK","MERGE_READBACK","DISPENSE_READBACK" -> {
                    incoming.add(gapNode);
                    outgoing.add(gapNode);
                }
            }
        }
        // A missing departure may supply a missing arrival, including across the subscription cut.
        if(!incoming.isEmpty() && !outgoing.isEmpty()) {
            for(String node:incoming)join("unmatched",node);
            for(String node:outgoing)join("unmatched",node);
        }
        for(var value:queries) {
            var query=value.getAsJsonObject();
            var batches=new LinkedHashSet<String>();
            if(query.has("batches"))for(var b:array(query,"batches"))batches.add(b.getAsString());
            else batches.add(str(query,"batch","*"));
            boolean anchored=!unbounded && !batches.isEmpty() && observedSources.containsAll(batches) && !batches.contains("*");
            var connected=new LinkedHashSet<String>();
            for(String b:batches)connected.add(root("source:"+b));
            for(var t:array(query,"targets")) {
                String target=t.getAsString();
                connected.add(root(holder(target)));
                for(String slot:slots.getOrDefault(target,Set.of()))connected.add(root(slot));
            }
            var required=new LinkedHashSet<Integer>();
            for(int i=0;i<gaps.size();i++)
                if(!anchored || !stockGaps.contains(i) || connected.contains(root("gap:"+i)))required.add(i);
            String id=str(query,"id","");
            queryGaps.put(id,required);
            if(anchored)closedComponents.put(id,connected);
            if(!required.isEmpty()) {
                int start=Integer.MAX_VALUE;
                for(int index:required)start=Math.min(start,num(gaps.get(index).getAsJsonObject(),"seq",-1));
                firstGap.put(id,start);
                bound(query,id,batches);
            }
        }
    }

    void contradiction(int seq,int gt,String message) {
        int index=gaps.size();
        contradictions.add(index);
        stockGaps.add(index);
        gaps.add(obj("reason","LOGISTICS_CONTRADICTION","status","ERROR","seq",seq,"gt",gt,"message",message));
        for(var entry:queryGaps.entrySet()) {
            var scope=closedComponents.get(entry.getKey());
            if(scope==null || scope.contains(root("event:"+seq)))entry.getValue().add(index);
        }
    }
    boolean contradicted() { return !contradictions.isEmpty(); }
    boolean contradicted(String id) { return !Collections.disjoint(contradictions,queryGaps.getOrDefault(id,Set.of())); }
    boolean contradictionRead(List<Integer> clauses) {
        for(int i:clauses)if(!Collections.disjoint(contradictions,dependencies.getOrDefault(i,Set.of())))return true;
        return false;
    }

    /** Count a closed, named issuance once. A conversion with a different unit cannot bound its outputs. */
    private void bound(JsonObject query,String id,Set<String> batches) {
        if(batches.isEmpty() || batches.contains("*"))return;
        boolean dropsOnly=flag(query,"dropOnly");
        String item=str(query,"item",null);
        int count=0;
        var issued=new HashSet<String>();
        var roots=new HashSet<String>();
        for(String batch:batches)roots.add(root("source:"+batch));
        for(var entry:bySeq.entrySet()) {
            var event=entry.getValue();
            String kind=str(event,"kind","");
            if(kind.equals("convert") && roots.contains(root("event:"+entry.getKey())))return;
            if(event.has("candidateBatches"))return;
            String batch=str(event,"batch","");
            if(!batches.contains(batch))continue;
            if(!Set.of("initial","create","inject","drop","generate").contains(kind))continue;
            if(dropsOnly?!kind.equals("drop"):!kind.equals("inject"))return;
            if(dropsOnly && entry.getKey()<=num(query,"cursorSeq",-1))continue;
            if(item==null || item.equals(str(event,"item","")))count=Math.addExact(count,num(event,"count",0));
            issued.add(batch);
        }
        if(dropsOnly) {
            if(item==null || !settlements.keySet().containsAll(batches))return;
            int settled=0;
            for(String batch:batches)settled=Math.addExact(settled,num(settlements.get(batch).getAsJsonObject("drops"),item,0));
            if(settled!=count)return;
        } else if(!issued.containsAll(batches))return;
        for(int index:queryGaps.get(id)) {
            if(!stockGaps.contains(index))return;
            var gap=gaps.get(index).getAsJsonObject();
            if(!dropsOnly && "INJECTION_READBACK".equals(str(gap,"reason",""))) {
                if(!gap.has("detail") || !gap.get("detail").isJsonObject())return;
                var detail=gap.getAsJsonObject("detail");
                if(!detail.has("batch") || batches.contains(str(detail,"batch","")))return;
            }
        }
        upper.put(id,count);
    }
    Integer maximum(String id) { return upper.get(id); }
    boolean beforeGap(String id,int seq) { return firstGap.containsKey(id) && seq<firstGap.get(id); }
    void proof(int minimum,Integer maximum) {
        activeRead.addProperty("independentProof","QUANTITY_CONSERVATION_BOUND");
        activeRead.addProperty("minimum",minimum);
        if(maximum!=null)activeRead.addProperty("maximum",maximum);
    }
    void observed(Object value) {
        if(value instanceof Number n) {
            if(activeRead.has("independentProof") && activeRead.has("rateFrom")) {
                activeRead.remove("minimum");
                activeRead.remove("maximum");
            }
            if(!activeRead.has("minimum") || n.doubleValue()<activeRead.get("minimum").getAsDouble())activeRead.addProperty("minimum",n);
            if(!activeRead.has("maximum") || n.doubleValue()>activeRead.get("maximum").getAsDouble())activeRead.addProperty("maximum",n);
            if(activeRead.get("minimum").getAsDouble()==activeRead.get("maximum").getAsDouble())activeRead.addProperty("value",n);
            else activeRead.remove("value");
        } else if(value instanceof Boolean b && !activeRead.has("mixed")) {
            if(activeRead.has("value") && activeRead.get("value").getAsBoolean()!=b) {
                activeRead.remove("value");
                activeRead.addProperty("mixed",true);
            } else activeRead.addProperty("value",b);
        }
    }

    void plan(int clause,int check,JsonObject row) {
        checkIndexes.put(clause,check);
        if(row.has("check"))planIndexes.put(clause,num(row,"check",0));
    }
    boolean read(int clause,JsonObject expr,int gt,int seq,String phase) {
        String op=str(expr,"op",""),kind=op.equals("logistics")?str(expr,"name",""):op;
        String id=str(expr,"id",str(expr,"alias",""));
        String key=kind+"|"+id+"|"+phase+"|"+str(expr,"subscription","")+"|"+str(expr,"deliverySubscription","")
                +"|"+expr.get("fact")+"|"+expr.get("item");
        var trace=reads.computeIfAbsent(clause,k->new LinkedHashMap<>()).computeIfAbsent(key,k->{
            var row=obj("clause",clause,"kind",kind,"phase",phase,"fromGt",gt,"fromSeq",seq);
            if(planIndexes.containsKey(clause))row.addProperty("planCheckIndex",planIndexes.get(clause));
            for(String field:List.of("id","alias","item","fact","reason","subscription","deliverySubscription","rateFrom","port"))
                if(expr.has(field))row.add(field,expr.get(field));
            if(op.equals("logistics") && !kind.equals("witness") && !kind.equals("missing")) {
                String unit=kind.equals("spawnCount")?"entity":"item";
                row.addProperty("unit",expr.has("rateFrom")?unit+"/gameHour":unit);
            }
            return row;
        });
        if(num(trace,"toGt",gt)!=gt || num(trace,"throughSeq",seq)!=seq)
            for(String k:List.of("minimum","maximum","value","mixed","independentProof"))trace.remove(k);
        activeRead=trace;
        trace.addProperty("toGt",gt);
        trace.addProperty("throughSeq",seq);
        if(!op.equals("logistics"))return true;
        boolean clear=true;
        for(int i=0;i<gaps.size();i++) {
            var g=gaps.get(i).getAsJsonObject();
            if(num(g,"seq",-1)>seq || num(g,"gt",Integer.MIN_VALUE)>gt)continue;
            String reason=str(g,"reason","");
            if(kind.equals("quantity")) {
                if(!queryGaps.getOrDefault(id,Set.of()).contains(i))continue;
            } else if(kind.equals("injectedCount") && reason.equals("INJECTION_READBACK")) {
                if(g.has("detail") && g.get("detail").isJsonObject() && !str(g.getAsJsonObject("detail"),"batch",id).equals(id))continue;
            } else if(stockGaps.contains(i))continue;
            if(kind.equals("spawnCount") && (reason.startsWith("DEATH_") || reason.startsWith("SETTLEMENT_")))continue;
            if(kind.equals("injectedCount") && (reason.startsWith("DEATH_") || reason.startsWith("SETTLEMENT_")))continue;
            affected.computeIfAbsent(i,k->new LinkedHashSet<>()).add(planIndexes.getOrDefault(clause,checkIndexes.get(clause)));
            dependencies.computeIfAbsent(clause,k->new LinkedHashSet<>()).add(i);
            clear=false;
        }
        return clear;
    }
    void check(JsonObject result,List<Integer> clauses,JsonObject expression) {
        var used=new JsonArray();
        var required=new LinkedHashSet<Integer>();
        for(int id:clauses) {
            for(var r:reads.getOrDefault(id,Map.of()).values())used.add(r);
            required.addAll(dependencies.getOrDefault(id,Set.of()));
        }
        result.add("readSet",used);
        result.addProperty("jointHistory",joint);
        result.add("gapIndexes",Json.GSON.toJsonTree(required));
        if(used.size()!=1 || expression==null || !Set.of("==","!=","<",">",">=","<=").contains(str(expression,"op","")))return;
        var read=used.get(0).getAsJsonObject();
        if(!read.has("unit") || !read.has("value") ||
                !Set.of("PASS","FAIL").contains(str(result,"status","")))return;
        var left=expression.getAsJsonObject("left");
        var right=expression.getAsJsonObject("right");
        boolean reversed="logistics".equals(str(right,"op",""));
        var constant=reversed?left:right;
        if(!"logistics".equals(str(reversed?right:left,"op","")) || !"const".equals(str(constant,"op","")))return;
        var expected=constant.get("value");
        if(expected==null || !expected.isJsonPrimitive() || !expected.getAsJsonPrimitive().isNumber())return;
        var actual=read.get("value");
        var comparison=obj("operator",expression.get("op"),"expected",expected,"actual",actual,
                "left",reversed?expected:actual,"right",reversed?actual:expected,
                "delta",actual.getAsBigDecimal().subtract(expected.getAsBigDecimal()),"unit",read.get("unit"),
                "gt",read.get("toGt"),"phase",read.get("phase"));
        result.add("comparison",comparison);
    }
    boolean query(JsonObject row,String id) {
        var required=queryGaps.getOrDefault(id,Set.of());
        row.addProperty("status",required.isEmpty()?"PASS":"INCONCLUSIVE");
        row.addProperty("unit","item");
        row.addProperty("conservative",!required.isEmpty());
        row.addProperty("jointHistory",joint);
        row.add("gapIndexes",Json.GSON.toJsonTree(required));
        if(!required.isEmpty())row.addProperty("reason","LOGISTICS_GAP");
        return required.isEmpty();
    }
    private static boolean unreadable(JsonObject gap,int gt,boolean pre) {
        int start=num(gap,"gt",0),last=num(gap,"throughGt",Integer.MAX_VALUE);
        if(gt<start || gt>last)return false;
        if(pre && start==gt && Set.of("action","post").contains(str(gap,"phase","")))return false;
        return pre || gt!=last || !"pre".equals(str(gap,"throughPhase",""));
    }
    void finish(JsonObject result,int end,boolean pre,boolean inventory) {
        boolean opening=true,closing=true;
        for(int i=0;i<gaps.size();i++) {
            var gap=gaps.get(i).getAsJsonObject();
            var queries=new JsonArray();
            var independent=new JsonArray();
            for(var entry:queryGaps.entrySet()) {
                if(entry.getValue().contains(i))queries.add(entry.getKey());
                else independent.add(entry.getKey());
            }
            gap.add("affected",obj("checks",affected.getOrDefault(i,Set.of()),"queries",queries));
            var missing=new JsonArray();
            if(inventory && Set.of("HOLDER_UNLOADED","HOLDER_UNOPENED").contains(str(gap,"reason",""))) {
                if(unreadable(gap,0,true)) { opening=false; missing.add("initial"); }
                if(unreadable(gap,end,pre)) { closing=false; missing.add("ending"); }
                if(!missing.isEmpty())gap.getAsJsonObject("affected").add("inventory",missing);
            }
            gap.addProperty("scope",stockGaps.contains(i)?"itemFlow":"unresolved");
            if(!independent.isEmpty()) {
                gap.add("independentQueries",independent);
                gap.addProperty("independentProof","CLOSED_SOURCE_BALANCE");
            } else if(queries.isEmpty() && missing.isEmpty() && !affected.containsKey(i))
                gap.addProperty("independentProof","NO_DEPENDENT_READ");
        }
        result.addProperty("semanticRevision",Semantics.V3);
        result.addProperty("jointHistory",joint);
        if(!opening || !closing) {
            if(!opening)result.remove("initial");
            if(!closing)result.remove("ending");
            result.remove("net");
            result.addProperty("inventoryStatus","INCONCLUSIVE");
            if(array(result,"checks").isEmpty() && array(result,"queries").isEmpty())result.addProperty("status","INCONCLUSIVE");
        }
        if(!contradicted() && opening && closing && !balances.isEmpty())result.add("balances",Json.GSON.toJsonTree(balances.values()));
        if(contradicted()) {
            result.addProperty("inventoryStatus","ERROR");
            if("ERROR".equals(str(result,"status",""))) {
                var failure=gaps.get(contradictions.iterator().next()).getAsJsonObject();
                for(String key:List.of("reason","message","seq","gt"))result.add(key,failure.get(key));
            }
        }
    }
}
