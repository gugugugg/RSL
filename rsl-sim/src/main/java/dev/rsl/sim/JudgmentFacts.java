package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** The association is made as each check is emitted. Report ordinals, resolved
 * script positions, and indices into the frozen plan are three different things. */
final class JudgmentFacts {
    @FunctionalInterface interface Samples {
        JsonObject get(String trial,int gt,String phase,String part,Pos pos);
    }
    private record Binding(int trial,int execution,int plan,int report,boolean metric,
                           Scenario.Check check,JsonObject detail,ReadTrace capture) {}
    private final Map<JsonObject,Binding> links=new IdentityHashMap<>();
    private record Injection(Scenario.Action action,JsonObject reading,int index) {}
    private final Map<JsonObject,Injection> injections=new IdentityHashMap<>();
    private final Scenario spec;
    private final ReadFacts observations;
    private final Map<String,Integer> trials=new HashMap<>();

    JudgmentFacts(Blueprint bp,Scenario spec,Samples samples) {
        this.spec=spec;
        observations=new ReadFacts(bp,spec,samples);
        for(int i=0;i<spec.trials().size();i++)trials.put(spec.trials().get(i).id(),i);
    }
    void injection(JsonObject diagnostic,Scenario.Action action,JsonObject reading,int index) {
        injections.put(diagnostic,new Injection(action,reading,index));
    }
    void action(String trial,int slot,Scenario.Action action,int index,JsonObject replay,ReadTrace capture) {
        observations.action(trial,slot,action,index,replay,capture);
    }
    void bind(int trial,int execution,Scenario.Check check,ReadTrace capture,
              JsonObject detail,JsonObject diagnostic,int report) {
        boolean metric="report".equals(check.mode()) && !detail.has("status");
        if(!metric && diagnostic==null)return;
        var frozen=spec.trials().get(trial);
        int index=number(check.expression(),"checkIndex",execution);
        // TrialScript writes checkIndex at expansion, the older clock retains expression identity.
        if(index<0 || index>=frozen.checks().size() ||
                !check.expression().has("checkIndex") && frozen.checks().get(index).expression()!=check.expression())index=-1;
        var binding=new Binding(trial,execution,index,report,metric,check,detail,capture);
        if(metric)links.put(detail,binding);
        if(diagnostic!=null)links.put(diagnostic,binding);
    }
    void grouped(int trial,Scenario.Trial plan,JsonObject review,int checks,int metrics) {
        var groups=new HashMap<Integer,Binding>();
        for(String section:List.of("checks","metrics")) {
            boolean metric=section.equals("metrics");
            for(var entry:rows(review,section)) {
                var detail=entry.getAsJsonObject();
                int report=metric?metrics++:checks++;
                var clauses=rows(detail,"clauses");
                if(clauses.isEmpty())continue;
                int index=number(clauses.get(0).getAsJsonObject(),"check",-1);
                int exec=number(detail,"resolvedCheckIndex",-1);
                if(exec<0)for(int i=0;i<plan.checks().size();i++) {
                    if(number(plan.checks().get(i).expression(),"checkIndex",i)!=index)continue;
                    if(exec>=0) { exec=-1;break; }
                    exec=i;
                }
                if(exec<0 || exec>=plan.checks().size())continue;
                var binding=new Binding(trial,exec,index,report,metric,plan.checks().get(exec),detail,null);
                if(metric)links.put(detail,binding);
                else groups.put(number(detail,"group"),binding);
            }
        }
        for(var issue:rows(review,"diagnostics")) {
            var diagnostic=issue.getAsJsonObject();
            var binding=groups.get(number(diagnostic,"group",-1));
            if(binding!=null)links.put(diagnostic,binding);
        }
    }

    /** Missing null-valued members are normal after Gson serialization. Every
     * non-null value, including false and zero, is part of the correspondence. */
    private static boolean same(JsonElement a,JsonElement b) {
        if(a==b)return true;
        if(a==null || a.isJsonNull())return b==null || b.isJsonNull();
        if(b==null || b.isJsonNull())return false;
        if(a.isJsonObject() && b.isJsonObject()) {
            var x=a.getAsJsonObject();var y=b.getAsJsonObject();
            for(var e:x.entrySet())if(!same(e.getValue(),y.get(e.getKey())))return false;
            for(var e:y.entrySet())if(!e.getValue().isJsonNull() && !x.has(e.getKey()))return false;
            return true;
        }
        if(a.isJsonArray() && b.isJsonArray()) {
            var x=a.getAsJsonArray();var y=b.getAsJsonArray();
            if(x.size()!=y.size())return false;
            for(int i=0;i<x.size();i++)if(!same(x.get(i),y.get(i)))return false;
            return true;
        }
        return a.equals(b);
    }
    private record Correspondence(JsonArray old,JsonArray replay,boolean ordered) {
        Correspondence(JsonObject original,JsonObject result,String key) {
            this(rows(original,key),rows(result,key),same(original.get(key),result.get(key)));
        }
        private static int unique(JsonArray list,JsonElement row) {
            int found=-1;
            for(int i=0;i<list.size();i++)if(same(list.get(i),row)) {
                if(found>=0)return -1;
                found=i;
            }
            return found;
        }
        int map(int index,boolean reverse) {
            if(ordered)return index;
            var source=reverse?replay:old;var target=reverse?old:replay;
            var row=source.get(index);
            return unique(source,row)==index?unique(target,row):-1;
        }
    }
    JsonObject explain(JsonObject result,JsonObject original,JsonArray emittedProblems,JsonArray emittedMetrics) {
        for(String key:List.of("runId","specId","planId","profileId","candidateId","fixtureId","designId",
                "semanticRevision","status","measurementOnly"))
            if(!same(result.get(key),original.get(key)))
                throw new IllegalArgumentException("REPORT_MISMATCH "+key);
        var out=new JsonObject();
        var checks=new Correspondence(original,result,"checks");
        var metrics=new Correspondence(original,result,"metrics");
        for(boolean metric:List.of(false,true)) {
            var link=metric?metrics:new Correspondence(original,result,"diagnostics");
            var items=new JsonArray();
            out.add(metric?"metrics":"problems",items);
            for(int i=0;i<link.old.size();i++) {
                var saved=link.old.get(i).getAsJsonObject();
                var item=base(saved,metric,i);
                items.add(item);
                int replay=link.map(i,false);
                if(replay<0) { gap(item,"AMBIGUOUS_REPORT_ITEM","原报告项与复判项无法唯一对应");continue; }
                // Json.obj serializes its arguments, so the wrapper's diagnostics are copies.
                var emitted=(metric?emittedMetrics:emittedProblems).get(replay).getAsJsonObject();
                var binding=links.get(emitted);
                if(binding==null) {
                    if(injections.containsKey(emitted))attachInjection(item,injections.get(emitted));
                    else if(metric || saved.has("assertionSource") || saved.has("evaluatedGt"))
                        gap(item,"CHECK_NOT_IDENTIFIED","没有唯一的冻结检查对应项");
                    continue;
                }
                int report=(binding.metric?metrics:checks).map(binding.report,true);
                if(report<0) { gap(item,"AMBIGUOUS_CHECK","原报告检查与复判无法唯一对应");continue; }
                try { attach(item,binding,report); }
                catch(IllegalArgumentException | IllegalStateException | ArithmeticException | IndexOutOfBoundsException failure) {
                    gap(item,"EXTRACTION_FAILED",Objects.toString(failure.getMessage(),"未能提取完整依据"));
                }
            }
        }
        return out;
    }
    private void attachInjection(JsonObject item,Injection input) {
        var step=input.action;
        var request=step.data();
        var row=input.reading;
        String stage=step.source()!=null && "setup".equals(step.source().reason())?"setup":"timeline";
        item.addProperty("stage",stage);
        if(step.source()!=null)item.add("source",Json.GSON.toJsonTree(step.source()));
        item.add("inputAction",Json.GSON.toJsonTree(step));
        var time=item.getAsJsonObject("time");
        time.addProperty("requestGt",step.gt());
        time.addProperty("requestPhase","action");
        copy(time,row,"effectiveGt","effectiveNativeTime");
        var target=obj("part",request.get("part"),"item",request.get("id"));
        copy(target,request,"slot","holderId","components","entityName");
        if(!request.has("entityName") && request.has("pos"))
            observations.location(target,text(request,"part"),Json.GSON.fromJson(request.get("pos"),Pos.class),"",null,item);
        item.add("object",target);
        var read=obj("op","inject","stage",stage,"gt",step.gt(),"phase","action","trialInjectionIndex",input.index);
        copy(read,row,"id","part","dimension","world","pos","count","slot","holderId","holderUUID","effectiveGt","status");
        item.getAsJsonArray("readSet").add(read);
        var fact=obj("kind","INJECTION_READBACK","basis","observations.json#/injections","readIndex",0,
                "requestedItem",request.get("id"),"requestedCount",number(request,"count",1));
        if(row.has("count"))fact.add("reportedCount",row.get("count"));
        if(row.has("id"))fact.add("reportedItem",row.get("id"));
        item.getAsJsonArray("facts").add(fact);
        if("MISSING_READBACK".equals(text(item,"code")))gap(item,"MISSING_READBACK","注入记录缺少生效时刻或实读依据");
    }
    static void copy(JsonObject to,JsonObject from,String... fields) {
        if(from!=null)for(var key:fields)if(from.has(key) && !from.get(key).isJsonNull())to.add(key,from.get(key));
    }
    static void gap(JsonObject item,String reason,String detail) {
        item.getAsJsonArray("gaps").add(obj("reason",reason,"message",detail));
    }
    private JsonObject base(JsonObject saved,boolean metric,int index) {
        var item=obj(metric?"reportMetricIndex":"diagnosticIndex",index);
        copy(item,saved,"trial","status","code","responsibility","basis","message","source","group","port","ports",
                "partId","probeWorld","probeMachinePos","edgeKind","contacts","upstreamStatus","sourceStatus",
                "probeEvent","event","upstream","upstreamWorld","effectiveValue","requirement","sourcePath",
                "destinationPath","inputAction","reason","operation","slot","obligation","trigger","clock","mode",
                "value","gt","phase","protocolId","coverage");
        if(saved.has("assertionSource")) {
            if(saved.has("source"))item.add("upstreamSource",saved.get("source"));
            item.add("source",saved.get("assertionSource"));
        }
        if(saved.has("stage"))item.add(metric?"stage":"diagnosticStage",saved.get("stage"));
        var trialIndex=trials.get(text(item,"trial"));
        if(trialIndex!=null)item.addProperty("trialIndex",trialIndex);
        var time=new JsonObject();
        copy(time,saved,"gt","phase","evaluatedGt","evaluatedPhase","observedGt","observedPhase","expectedGt",
                "requestedPhase","firstViolationGt","firstViolationPhase","firstViolationIntervalGt","requestGt",
                "requestSeq","effectiveGt","effectiveSeq","deadlineGt","triggerGt","triggerPhase","fromGt","toGt",
                "responseGt","latencyGt","observedLatencyGt","limitGt");
        item.add("time",time);
        for(String key:List.of("facts","hypotheses","gaps","readSet"))item.add(key,new JsonArray());
        return item;
    }
    private void attach(JsonObject item,Binding b,int report) {
        var detail=b.detail;
        var source=b.check.source();
        String stage=detail.has("stage")?text(detail,"stage"):source!=null && "setup".equals(source.reason())?"setup":"timeline";
        item.addProperty("stage",stage);
        item.addProperty("trialIndex",b.trial);
        item.addProperty("resolvedCheckIndex",b.execution);
        item.addProperty(b.metric?"reportMetricIndex":"reportCheckIndex",report);
        if(b.plan>=0) {
            item.addProperty("planCheckIndex",b.plan);
            item.addProperty("expressionRef","scenario.json#/trials/"+b.trial+"/checks/"+b.plan+"/expression");
        } else gap(item,"CHECK_NOT_IDENTIFIED","无法定位原计划中的展开位置");
        if(source!=null)item.add("source",Json.GSON.toJsonTree(source));
        copy(item,detail,"mode","value","edge","group","queries");
        var time=item.getAsJsonObject("time");
        copy(time,detail,"evaluatedGt","deadlineGt","requestGt","requestSeq","effectiveGt","effectiveSeq","matchedSeq",
                "eventStartGt","cursorSeq","firstViolationGt","firstViolationIntervalGt","window");
        if(detail.has("gt") && b.capture!=null)time.add("startGt",detail.get("gt"));
        if(detail.has("evaluatedGt") && detail.has("phase"))time.add("evaluatedPhase",detail.get("phase"));
        if(detail.has("edge") && detail.get("edge").isJsonObject()) {
            var edge=detail.getAsJsonObject("edge");
            copy(time,edge,"requestedPhase","earliestGt","latestGt","independentProof");
            if(edge.has("expected"))time.add("expectedGt",edge.get("expected"));
            if(edge.has("gt")) {
                time.add("observedGt",edge.get("gt"));
                if(edge.has("phase"))time.add("observedPhase",edge.get("phase"));
            }
        }
        if(time.has("firstViolationGt") && !time.has("firstViolationPhase")) {
            if(same(time.get("firstViolationGt"),time.get("expectedGt"))
                    && Set.of("pre","post").contains(text(time,"requestedPhase"))
                    && (!time.has("observedGt") || number(time,"observedGt")>number(time,"expectedGt")
                    || number(time,"observedGt")==number(time,"expectedGt") && text(time,"requestedPhase").equals("pre")))
                time.add("firstViolationPhase",time.get("requestedPhase"));
            else if(time.has("observedPhase") && same(time.get("firstViolationGt"),time.get("observedGt")))
                time.add("firstViolationPhase",time.get("observedPhase"));
            else if(!item.has("edge") && time.has("evaluatedPhase"))time.add("firstViolationPhase",time.get("evaluatedPhase"));
        }
        if(b.capture==null) {
            var clauses=new JsonArray();
            for(var e:rows(detail,"clauses")) {
                var clause=e.getAsJsonObject();
                var summary=obj("planCheckIndex",clause.get("check"));
                copy(summary,clause,"mode","source","fromGt","deadlineGt","cursorSeq","resolvedCheckIndex");
                clauses.add(summary);
            }
            item.add("clauses",clauses);
            if(clauses.size()==1) {
                var clause=clauses.get(0).getAsJsonObject();
                if(Set.of("instant","report","once").contains(text(clause,"mode")))
                    time.add("evaluatedGt",clause.get("fromGt"));
                else {
                    time.add("startGt",clause.get("fromGt"));
                    copy(time,clause,"deadlineGt","cursorSeq");
                }
                copy(time,detail,"matchedGt","matchedSeq","settlementGt","settlementSeq");
            }
            if(clauses.size()>1) {
                item.remove("planCheckIndex");
                item.remove("resolvedCheckIndex");
                item.remove("expressionRef");
            }
            copy(item,detail,"checks","comparison","readSet","jointHistory","window","coverage","observedStatus","condition",
                    "minimum","maximum","conservative","unit","numerator","denominator","gapIndexes","participation",
                    "missingParticipation");
            item.getAsJsonArray("gaps").addAll(rows(detail,"gaps"));
        } else {
            if(detail.has("message"))gap(item,text(item,"code"),text(detail,"message"));
            observations.describe(item,b.capture,b.check.expression());
        }
    }
}
