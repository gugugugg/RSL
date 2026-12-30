package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.compiler.LogicPlan;
import dev.rsl.core.*;
import dev.rsl.route.WorkBudget;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Joins only sealed inputs of one verified run. Keep full observations out of the page cache. */
final class ComparisonView {
    record Snapshot(String binding,JsonObject summary,JsonArray rows,List<EvidenceView.Fact> facts) {}
    // A full GC after replay must not force the next page to reopen the entire observation history.
    // The binding includes the real member path, the frozen inputs and the report content.
    private static volatile Snapshot current;
    static Snapshot open(Path dir,JsonObject archived,String binding)throws IOException {
        var snapshot=current;
        if(snapshot!=null&&snapshot.binding.equals(binding))return snapshot;
        current=null;
        var built=new Snapshot[1];
        Simulations.verify(obj("report",dir.resolve("report.json").toString()),(folder,bp,spec,observed,report,facts)->{
            if(!folder.toRealPath().equals(dir))throw new IOException("REFERENCE_MISMATCH 运行目录发生变化");
            RunIndex.requireFields(dir,archived,report,"checks","metrics","diagnostics","complete",
                    "uncovered","unexecuted","sampleCoverage","obligations");
            built[0]=new ComparisonView(bp,spec,observed,report).build(binding);
        });
        if(built[0]==null)throw new IOException("HISTORICAL_ONLY 缺少可复判的原始运行");
        current=built[0];
        return built[0];
    }

    final Blueprint bp;
    final Scenario spec;
    final Installation installation;
    final JsonObject observed,report,types=new JsonObject();
    final List<EvidenceView.Fact> facts=new ArrayList<>();
    final List<JsonObject> rows=new ArrayList<>();
    final JsonObject summary=new JsonObject();
    final JsonObject plan;
    JsonObject candidate,frozen,preview,candidateTiming,frozenTiming;
    private ComparisonAliases aliases;
    String clock;

    private ComparisonView(Blueprint bp,Scenario spec,JsonObject observed,JsonObject report) {
        this.bp=bp;
        this.spec=spec;
        this.observed=observed;
        this.report=report;
        plan=object(spec.dependencies(),LogicObservationPlan.KEY);
        installation=Installation.of(bp,spec);
    }
    static JsonObject object(JsonObject parent,String key) {
        return parent!=null&&parent.has(key)&&parent.get(key).isJsonObject()?parent.getAsJsonObject(key):new JsonObject();
    }
    static JsonArray array(JsonObject parent,String key) {
        return parent!=null&&parent.has(key)&&parent.get(key).isJsonArray()?parent.getAsJsonArray(key):new JsonArray();
    }
    static String string(JsonObject parent,String key) {
        return parent!=null&&parent.has(key)&&parent.get(key).isJsonPrimitive()?parent.get(key).getAsString():"";
    }
    static int number(JsonObject parent,String key) {
        return parent!=null&&parent.has(key)&&parent.get(key).isJsonPrimitive()?parent.get(key).getAsInt():Integer.MIN_VALUE;
    }
    static boolean yes(JsonObject parent,String key) {
        return parent!=null&&new JsonPrimitive(true).equals(parent.get(key));
    }
    static JsonObject fields(JsonObject from,String... keys) {
        var result=new JsonObject();
        for(var key:keys)if(from!=null&&from.has(key))result.add(key,from.get(key));
        return result;
    }
    static JsonObject one(JsonArray rows,java.util.function.Predicate<JsonObject> test) {
        JsonObject found=null;
        for(var item:rows)if(test.test(item.getAsJsonObject())) {
            if(found!=null)return null;
            found=item.getAsJsonObject();
        }
        return found;
    }
    static String group(String name) {
        int bracket=name.lastIndexOf('[');
        return bracket<0?name:name.substring(0,bracket);
    }
    String external(String pin) { return aliases==null?pin:aliases.external(pin); }
    Map<String,Boolean> external(Map<String,Boolean> values) {
        if(aliases==null)return values;
        var pins=new LinkedHashMap<String,Boolean>();
        values.forEach((key,value)->pins.put(aliases.external(key),value));
        return pins;
    }
    static Boolean level(JsonObject levels,String pin) {
        int n=number(levels,pin);
        return n<0||n>15?null:n>0;
    }
    /** Pack a complete bus only, preserving the distinction between Signal<Bool> and Signal<Bit>. */
    JsonElement word(Map<String,Boolean> bits,String name) {
        String type=string(types,name);
        int width=typeWidth(type);
        if(width>0) {
            BigInteger value=BigInteger.ZERO;
            for(int i=0;i<width;i++) {
                Boolean high=bits.get(name+"["+i+"]");
                if(high==null)return JsonNull.INSTANCE;
                if(high)value=value.setBit(i);
            }
            return new JsonPrimitive(value);
        }
        var high=bits.get(name);
        if(high==null)return JsonNull.INSTANCE;
        return type.equals("Signal<Bit>")?new JsonPrimitive(high?1:0):new JsonPrimitive(high);
    }
    private static int typeWidth(String type) {
        return type.startsWith("Signal<Bits<")&&type.endsWith(">>")?Integer.parseInt(type.substring(12,type.length()-2)):-1;
    }
    JsonObject words(Map<String,Boolean> bits) {
        var packed=new JsonObject();
        for(String pin:bits.keySet()) {
            String name=group(pin);
            if(!packed.has(name))packed.add(name,word(bits,name));
        }
        return packed;
    }
    JsonObject gap(int trialIndex,String trial,String reason) {
        var row=obj("trialIndex",trialIndex,"trial",trial,"kind","gap","reason",reason,"status","UNRESOLVED");
        rows.add(row);
        return row;
    }
    private JsonObject timing(String scope,JsonObject model) {
        return one(array(report,"obligations"),o->"timing".equals(string(o,"operation"))&&
                scope.equals(string(o,"scope"))&&model.equals(o.get("model")));
    }
    private void subscriptions(JsonObject policy) {
        if(plan.isEmpty()) {
            summary.add("observationPlan",obj("status","NOT_RECORDED","source","ARCHIVED_EVENTS_AND_SAMPLES"));
            return;
        }
        var detail=fields(plan,"format","id","sampling","inputPolicyId","order");
        summary.add("observationPlan",detail);
        var unsigned=plan.deepCopy();
        unsigned.remove("id");
        if(!"rsl.logicObservation/1".equals(string(plan,"format"))||!spec.name().equals(string(plan,"test"))||
                !spec.target().equals(string(plan,"target"))||!Objects.equals(plan.get("semanticRevision"),report.get("semanticRevision"))||
                !Scenario.identity("input-policy",policy).equals(string(plan,"inputPolicyId"))||
                !Scenario.identity("logic-observation",unsigned).equals(string(plan,"id"))) {
            gap(-1,"","OBSERVATION_PLAN_MISMATCH");
            detail.addProperty("status","MISMATCH");
            return;
        }
        boolean complete=true;
        for(int i=0;i<spec.trials().size();i++) {
            String trial=spec.trials().get(i).id();
            var observedTrial=one(array(observed,"trials"),r->trial.equals(string(r,"id")));
            var actual=object(observedTrial,LogicObservationPlan.RECEIPT);
            var required=one(array(plan,"trials"),r->trial.equals(string(r,"trial")));
            boolean bound=required!=null&&LogicObservationPlan.expected(spec,bp,trial).equals(actual);
            if(!bound) {
                complete=false;
                gap(i,trial,actual.isEmpty()?"MISSING_SUBSCRIPTION_RECEIPT":"SUBSCRIPTION_MISMATCH");
            }
            for(var e:object(plan,"subscriptions").entrySet()) {
                var planned=e.getValue().getAsJsonObject();
                var live=object(object(actual,"subscriptions"),e.getKey());
                var row=obj("kind","subscription","trialIndex",i,"trial",trial,"channel",e.getKey(),
                        "source",planned.get("source"),"pins",planned.get("pins"),"planned",planned.get("status"),
                        "observability",live.get("status"),"missing",live.get("missing"));
                if(!bound||!array(live,"missing").isEmpty()) {
                    row.addProperty("status","UNRESOLVED");
                    row.addProperty("gap",bound?"UNOBSERVABLE_PINS":"UNCONFIRMED_SUBSCRIPTION");
                    complete=false;
                } else row.addProperty("status","MATCH");
                rows.add(row);
            }
        }
        detail.addProperty("status",complete?"VERIFIED":"PARTIAL");
    }
    private Snapshot build(String binding) {
        var deps=spec.dependencies();
        var policy=object(deps,"inputPolicy");
        summary.add("binding",obj("target",spec.target(),"test",spec.name(),"specId",spec.specId(),
                "candidateId",report.get("candidateId"),"semanticRevision",report.get("semanticRevision"),
                "planId",report.get("planId"),"inputPolicy",fields(policy,"version","timebase","unit","sampling")));
        summary.add("sources",obj("ideal","candidate.rsbp#metadata.logicContracts + scenario.json#trials",
                "candidateOnReceived","candidate.rsbp#metadata.logicContracts + observed clock inputs",
                "frozenOnReceived","scenario.json#dependencies.obligations + observed clock inputs",
                "expected","scenario.json#trials.checks","observed","observations.json#trials"));
        subscriptions(policy);
        for(var elem:array(deps,"portTypes")) {
            var port=elem.getAsJsonObject();
            String name=string(port,"name");
            types.add(group(name),port.has("aggregate")?port.get("aggregate"):port.get("type"));
            if(port.has("aggregate"))types.add(name,port.get("type"));
        }
        var models=array(bp.metadata(),"logicContracts");
        var archivedModel=models.size()==1?models.get(0).getAsJsonObject():null;
        boolean rootClock=archivedModel!=null&&string(archivedModel,"instance").isEmpty();
        if(archivedModel!=null&&!rootClock) {
            aliases=new ComparisonAliases(this,archivedModel);
            summary.add("receiverBinding",aliases.binding);
        }
        var byTrial=new LinkedHashMap<String,ComparisonTrial>();
        for(var item:array(report,"obligations")) {
            var ob=item.getAsJsonObject();
            if(!"timing".equals(string(ob,"operation")))continue;
            for(var t:array(ob,"trials")) {
                var proof=t.getAsJsonObject();
                String trial=string(proof,"trial");
                int index=spec.trials().stream().map(Scenario.Trial::id).toList().indexOf(trial);
                var reader=index<0?null:byTrial.computeIfAbsent(trial,k->{
                    var raw=one(array(observed,"trials"),r->trial.equals(string(r,"id")));
                    return raw==null?null:new ComparisonTrial(this,index,raw);
                });
                // Receiver edges are facts even when the component clocks cannot be joined into one model.
                if(!rootClock&&reader!=null&&"PUBLIC".equals(string(ob,"scope")))for(var itemCycle:array(proof,"cycles")) {
                    var cycle=itemCycle.getAsJsonObject();
                    var at=object(cycle,"edge");
                    if(!at.has("gt")||!at.has("phase"))continue;
                    var edge=reader.row("receiverEdge",number(at,"gt"));
                    edge.add("phase",at.get("phase"));
                    edge.add("receiver",fields(ob,"instance","clock","id","source"));
                    edge.add("window",fields(cycle,"setupFrom","holdThrough","validFrom","untilExclusive"));
                    edge.add("sampledInputs",cycle.get("inputs"));
                    if(cycle.has("outputsStatus"))edge.add("outputsStatus",cycle.get("outputsStatus"));
                    reader.receiverEvidence(edge,at);
                }
                for(var f:array(proof,"findings")) {
                    var finding=f.getAsJsonObject();
                    var row=fields(ob,"id","scope","clock","windowGt","observation","source","instance");
                    row.addProperty("kind","timing");
                    row.addProperty("trial",trial);
                    row.addProperty("trialIndex",index);
                    if(finding.has("firstViolationGt"))row.add("gt",finding.get("firstViolationGt"));
                    if(finding.has("firstViolationPhase"))row.add("phase",finding.get("firstViolationPhase"));
                    row.add("finding",finding);
                    row.addProperty("status",Set.of("FAIL","ERROR").contains(string(finding,"status"))?"DIFFERENT":"UNRESOLVED");
                    if(reader!=null)reader.timingEvidence(row);
                    rows.add(row);
                }
            }
        }
        if(!rootClock&&(aliases==null||aliases.gap!=null)) {
            gap(-1,"",aliases!=null?aliases.gap:models.isEmpty()?"MISSING_CANDIDATE_MODEL":"REQUIRES_SINGLE_ROOT_CLOCK");
            for(var entry:byTrial.entrySet()) {
                if("fixed".equals(string(object(object(policy,"trials"),entry.getKey()),"mode")))
                    entry.getValue().compareDriveFacts();
            }
            return finish(binding);
        }
        candidate=aliases==null?archivedModel:aliases.project(archivedModel);
        clock=string(candidate,"clock");
        candidateTiming=timing("PUBLIC",archivedModel);
        if(clock.isEmpty()||candidateTiming==null||types.isEmpty()||policy.isEmpty()) {
            gap(-1,"",clock.isEmpty()?"MISSING_CLOCK":candidateTiming==null?"MISSING_CLOCK_AUDIT":
                    types.isEmpty()?"MISSING_PORT_TYPES":"MISSING_INPUT_POLICY");
            return finish(binding);
        }
        summary.addProperty("clock",clock);
        summary.addProperty("candidateModelId",Scenario.identity("logic-model",archivedModel));
        summary.add("windowGt",candidate.get("windowGt"));
        var original=one(array(deps,"obligations"),o->"timing".equals(string(o,"operation"))&&
                "ACCEPTANCE".equals(string(o,"scope"))&&Objects.equals(archivedModel.get("clock"),o.get("clock"))&&o.has("model"));
        if(original!=null) {
            frozen=original.getAsJsonObject("model");
            frozenTiming=timing("ACCEPTANCE",frozen);
            summary.addProperty("frozenModelId",Scenario.identity("logic-model",frozen));
            summary.addProperty("sameModel",archivedModel.equals(frozen));
            if(frozenTiming==null||!Objects.equals(original.get("id"),frozenTiming.get("id"))) {
                frozenTiming=null;
                gap(-1,"","MISSING_FROZEN_CLOCK_AUDIT");
            }
        } else summary.addProperty("frozenModelStatus","NOT_RECORDED");
        var plan=new LogicPlan(bp.designId(),spec.name(),candidate,spec.trials(),object(bp.metadata(),"parameters"),
                object(deps,"testParameters"),types);
        preview=LogicPreview.evaluate(plan,new WorkBudget(Long.MAX_VALUE));
        for(int i=0;i<spec.trials().size();i++) {
            String id=spec.trials().get(i).id();
            var raw=one(array(observed,"trials"),t->id.equals(string(t,"id")));
            if(raw==null)gap(i,id,"MISSING_TRIAL");
            else if(!"fixed".equals(string(object(object(policy,"trials"),id),"mode")))gap(i,id,"REQUIRES_FIXED_INPUTS");
            else new ComparisonTrial(this,i,raw).compare();
        }
        return finish(binding);
    }
    private Snapshot finish(String binding) {
        rows.sort(Comparator.<JsonObject>comparingInt(r->number(r,"trialIndex"))
                .thenComparingInt(r->number(r,"gt")).thenComparingInt(r->"setup".equals(string(r,"stage"))?0:1)
                .thenComparingInt(r->"pre".equals(string(r,"phase"))?-1:switch(string(r,"kind")) {
                    case "drive" -> 0;
                    case "checkpoint" -> 1;
                    case "edge" -> 2;
                    default -> 3;
                }));
        var all=new JsonArray();
        var counts=new LinkedHashMap<String,Integer>();
        for(String key:List.of("drive","edge","checkpoint","timing","gap","different","unresolved","unpaired"))
            counts.put(key,0);
        for(var row:rows) {
            row.addProperty("rowIndex",all.size());
            all.add(row);
            String kind=string(row,"kind");
            counts.merge(kind,1,Integer::sum);
            if(kind.equals("gap")&&"MISSING_EVENT_PREFIX".equals(string(row,"reason")))first("firstEventGap",row);
            if(row.has("paired")&&!yes(row,"paired")) {
                counts.merge("unpaired",1,Integer::sum);
                first("firstUnpaired",row);
            }
            if(kind.equals("drive")&&row.has("arrivalMatches")&&!yes(row,"arrivalMatches")) {
                counts.merge("arrivalMismatches",1,Integer::sum);
                first("firstArrivalDifference",row);
            }
            if(kind.equals("checkpoint")) {
                if("FAIL".equals(string(row,"nativeStatus")))counts.merge("failedChecks",1,Integer::sum);
                for(String model:List.of("candidate","frozen","request")) {
                    String key=model+"Matches";
                    if(row.has(key)&&!yes(row,key))counts.merge(model+"MismatchedChecks",1,Integer::sum);
                }
            }
            if("DIFFERENT".equals(string(row,"status"))) {
                counts.merge("different",1,Integer::sum);
                first("firstDifference",row);
                first(switch(kind) {
                    case "timing" -> "firstTimingViolation";
                    case "drive" -> "firstInputDifference";
                    case "edge" -> "firstEdgeDifference";
                    default -> "firstCheckpointDifference";
                },row);
            }
            if("UNRESOLVED".equals(string(row,"status"))||row.has("gap")) {
                counts.merge("unresolved",1,Integer::sum);
                first("firstUnresolved",row);
            }
        }
        summary.add("counts",Json.GSON.toJsonTree(counts));
        summary.addProperty("status",counts.get("unresolved")>0?"PARTIAL":counts.get("different")>0?"DIFFERENT":"MATCH");
        if(counts.get("unresolved")>0)summary.addProperty("nextEvidence",summary.has("firstEventGap")?
                "对照 firstEventGap 两侧的原生事件，补齐同一试次的原始记录或重新采集完整试次。":
                "重新采集同一测试的起始状态、动作序号、端口变化、采样窗口与输出边界。");
        return new Snapshot(binding,summary,all,List.copyOf(facts));
    }
    private void first(String key,JsonObject row) {
        if(!summary.has(key))summary.add(key,row);
    }
}
