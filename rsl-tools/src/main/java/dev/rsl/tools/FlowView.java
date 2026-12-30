package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.str;

/** Read a frozen member's inventory checks without creating a second verdict. */
final class FlowView {
    private record Entry(int index,JsonObject overview,JsonArray detail) {}
    private record Trial(int checks,List<Entry> entries) {}
    record Snapshot(String binding,Map<String,Trial> trials,List<EvidenceView.Fact> facts) {
        private List<Entry> select(String trial,Integer index) {
            if(trial==null) {
                if(index!=null)throw new IllegalArgumentException("SELECTOR_CONFLICT planCheckIndex 需要 trial");
                return trials.values().stream().flatMap(t->t.entries.stream()).toList();
            }
            var selected=trials.get(trial);
            if(selected==null)throw new IllegalArgumentException("UNKNOWN_TRIAL "+trial);
            if(index==null)return selected.entries;
            if(index<0 || index>=selected.checks)throw new IllegalArgumentException("UNKNOWN_CHECK "+trial+"/"+index);
            return selected.entries.stream().filter(e->e.index==index).toList();
        }
        JsonObject summary(String trial,Integer index) {
            var entries=select(trial,index);
            var result=obj("scope",index==null?"CHECKS":"CHECK_DETAIL","subjects",entries.size());
            if(trial!=null)result.addProperty("trial",trial);
            if(index!=null)result.addProperty("planCheckIndex",index);
            long incomplete=entries.stream().filter(e->e.overview.has("missing")).count();
            result.addProperty("status",entries.isEmpty()?"NO_FLOW_CHECKS":incomplete==0?"AVAILABLE":"PARTIAL");
            result.addProperty("incompleteSubjects",incomplete);
            if(index!=null && entries.size()==1) {
                var head=new JsonObject();
                copy(head,entries.getFirst().overview,"measure","checkStatus","groupStatus","fromGt","deadlineGt","phase",
                        "cut","expected","delivery","inventory","firstShortfallGt","firstDeviationGt","deviationBasis",
                        "originCount","batchCount","transferCount","deviceWaitRecords","interruption","trialGapsAtCut","missing");
                result.add("check",head);
            }
            return result;
        }
        JsonArray rows(String trial,Integer index) {
            var rows=new JsonArray();
            for(var e:select(trial,index)) {
                rows.add(e.overview);
                if(index!=null)rows.addAll(e.detail);
            }
            return rows;
        }
    }
    private static final Map<Path,SoftReference<Snapshot>> CACHE=Collections.synchronizedMap(new LinkedHashMap<>(8,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Path,SoftReference<Snapshot>> e) { return size()>4; }
    });
    static Snapshot open(Path dir,JsonObject archived,String binding)throws IOException {
        var ref=CACHE.get(dir);
        var snapshot=ref==null?null:ref.get();
        if(snapshot!=null && snapshot.binding.equals(binding))return snapshot;
        var built=new Snapshot[1];
        Simulations.verify(obj("report",dir.resolve("report.json").toString()),(folder,bp,spec,observed,report,facts)->{
            if(!folder.toRealPath().equals(dir))throw new IOException("REFERENCE_MISMATCH 运行目录发生变化");
            RunIndex.requireFields(dir,archived,report,"checks","metrics","diagnostics","complete",
                    "uncovered","unexecuted","transport","sampleCoverage");
            built[0]=new FlowView().build(binding,spec,observed,archived);
        });
        if(built[0]==null)throw new IOException("HISTORICAL_ONLY 缺少可复判的原始运行");
        CACHE.put(dir,new SoftReference<>(built[0]));
        return built[0];
    }

    private final List<EvidenceView.Fact> facts=new ArrayList<>();
    private final Map<JsonObject,Integer> references=new IdentityHashMap<>();
    private int trialIndex;
    private String trial;

    JsonObject ref(String kind,JsonObject record) {
        int id=references.computeIfAbsent(record,raw->{
            facts.add(new EvidenceView.Fact(trialIndex,trial,kind,raw));
            return facts.size()-1;
        });
        return obj("_flowIndex",id);
    }
    static JsonArray array(JsonObject parent,String key) {
        return parent!=null && parent.has(key) && parent.get(key).isJsonArray()?parent.getAsJsonArray(key):new JsonArray();
    }
    static JsonObject object(JsonObject parent,String key) {
        return parent!=null && parent.has(key) && parent.get(key).isJsonObject()?parent.getAsJsonObject(key):new JsonObject();
    }
    static int number(JsonObject obj,String key,int fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull()?obj.get(key).getAsInt():fallback;
    }
    static void copy(JsonObject to,JsonObject from,String... fields) {
        for(var field:fields)if(from.has(field))to.add(field,from.get(field));
    }
    static String position(JsonObject obj) {
        var pos=object(obj,"pos");
        return pos.isEmpty()?"":str(obj,"part","main")+"@"+pos.get("x")+","+pos.get("y")+","+pos.get("z");
    }
    private static void subjects(JsonObject expr,JsonObject history,List<JsonObject> result) {
        String op=str(expr,"op","");
        if("quantity".equals(op) || ("logistics".equals(op) &&
                Set.of("deliveredOnce","newDeliveries").contains(str(expr,"name","")))) {
            result.add(expr);
            return;
        }
        if(expr.has("subscription")) {
            var source=object(object(history,"subscriptions"),str(expr,"subscription",""));
            var declaration=object(source,"expression");
            if("newDeliveries".equals(str(declaration,"name",""))) {
                result.add(declaration);
                return;
            }
        }
        for(String key:List.of("left","right","source","expression","arg"))
            if(expr.has(key) && expr.get(key).isJsonObject())subjects(expr.getAsJsonObject(key),history,result);
    }
    private Snapshot build(String binding,Scenario spec,JsonObject observed,JsonObject report) {
        var trials=new LinkedHashMap<String,Trial>();
        for(trialIndex=0;trialIndex<spec.trials().size();trialIndex++) {
            var plan=spec.trials().get(trialIndex);
            trial=plan.id();
            var actual=new JsonObject();
            for(var value:array(observed,"trials"))if(trial.equals(str(value.getAsJsonObject(),"id","")))
                actual=value.getAsJsonObject();
            var history=object(actual,"history");
            var entries=new ArrayList<Entry>();
            for(int index=0;index<plan.checks().size();index++) {
                var check=plan.checks().get(index);
                var subjects=new ArrayList<JsonObject>();
                subjects(check.expression(),history,subjects);
                for(int i=0;i<subjects.size();i++)
                    entries.add(describe(observed,report,actual,history,check,index,i,subjects.get(i)));
            }
            trials.put(trial,new Trial(plan.checks().size(),entries));
        }
        return new Snapshot(binding,trials,List.copyOf(facts));
    }
    private Entry describe(JsonObject observed,JsonObject report,JsonObject actual,JsonObject history,
                           Scenario.Check check,int index,int ordinal,JsonObject subject) {
        var row=obj("kind","CHECK","trialIndex",trialIndex,"trial",trial,"planCheckIndex",index,"subjectIndex",ordinal,
                "basis","scenario.json#/trials/"+trialIndex+"/checks/"+index,"source",check.source(),"mode",check.mode(),
                "expression",check.expression(),"measure",str(subject,"name",str(subject,"op","")));
        var detail=new JsonArray();
        var missing=new LinkedHashSet<String>();
        boolean balance="quantity".equals(str(subject,"op",""));
        var result=result(report,check,index,row);
        var clause=new JsonObject();
        for(var v:array(result,"clauses"))if(number(v.getAsJsonObject(),"check",-1)==index)clause=v.getAsJsonObject();
        int start=number(clause,"fromGt",number(result,"gt",check.gt()));
        int deadline=number(clause,"deadlineGt",start+check.window());
        String phase=str(result,"phase","post");
        if(result.has("window") && result.get("window").isJsonObject()) {
            deadline=number(object(result,"window"),"toGt",deadline);
            phase="pre";
        }
        row.addProperty("fromGt",start);
        row.addProperty("deadlineGt",deadline);
        row.addProperty("phase",phase);
        if(!result.isEmpty()) {
            if(result.has("status"))row.add(array(result,"clauses").size()>1?"groupStatus":"checkStatus",result.get("status"));
            copy(row,result,"reason","firstViolationGt","matchedGt","evaluatedGt","matchedSeq","window");
        } else missing.add("CHECK_RESULT_NOT_IDENTIFIED");
        var targets=new LinkedHashSet<String>();
        var batches=new LinkedHashSet<String>();
        String item=str(subject,"item","");
        if(balance) {
            targets.add(position(subject));
            var endpoint=result.isEmpty()?null:inventory(observed,subject,deadline,phase);
            if(endpoint==null)missing.add("MISSING_INVENTORY_AT_CUT");
            else row.add("inventory",endpoint);
        } else {
            var region=object(subject,"region");
            var suffix=region.has("slot")?"#"+region.get("slot").getAsInt():"";
            for(var v:array(region,"targets"))targets.add(v.getAsString());
            for(var p:array(region,"positions"))
                targets.add(position(obj("part",str(region,"part","main"),"pos",p))+suffix);
            if(region.has("entityName")) {
                String holder=str(object(history,"holders"),str(region,"entityName",""),"");
                if(!holder.isEmpty())targets.add(holder+suffix);
            }
            var source=object(subject,"source");
            if("batch".equals(str(source,"op","")))batches.add(str(source,"name",""));
            var query=query(result,index,targets,batches,item);
            if(query!=null) {
                for(var v:array(query,"batches"))batches.add(v.getAsString());
                if(query.has("item"))item=query.get("item").getAsString();
                copy(row,query,"cursorSeq","dropOnly");
                int end=deadline;
                for(var v:array(result,"clauses"))end=Math.max(end,number(v.getAsJsonObject(),"deadlineGt",deadline));
                if(end==deadline || result.has("window")) {
                    var proof=new JsonObject();
                    copy(proof,query,"id","firstDelivery","inTransit","inTarget","lossBeforeDelivery","unknownDestination",
                            "selectedUnits","intake","conservative","jointHistory","gapIndexes","unit");
                    if(query.has("status"))proof.add("queryStatus",query.get("status"));
                    proof.addProperty("intakeScope","ALL_MATCHING_TARGET_ENTRIES");
                    row.add("delivery",proof);
                    if(!array(proof,"gapIndexes").isEmpty())missing.add("DELIVERY_EVIDENCE_GAP");
                } else missing.add("DIFFERENT_GROUP_CUT");
            } else missing.add("DELIVERY_QUERY_NOT_IDENTIFIED");
        }
        row.add("targets",Json.GSON.toJsonTree(targets));
        if(!item.isEmpty())row.addProperty("item",item);
        if(targets.isEmpty())missing.add("TARGET_BINDING_MISSING");
        if(!balance && batches.isEmpty())missing.add("NO_RECORDED_SOURCE_BATCH");
        if(actual.isEmpty())missing.add("TRIAL_NOT_EXECUTED");
        if(!history.has("events") || new JsonPrimitive(false).equals(history.get("observed"))) {
            missing.add("MISSING_LOGISTICS_HISTORY");
        } else if(!result.isEmpty() && !targets.isEmpty()) {
            var cut=boundary(history,deadline,phase);
            if(cut==null)missing.add("MISSING_HISTORY_BOUNDARY");
            else {
                var point=ref("history.samples",cut);
                copy(point,cut,"gt","phase","seq");
                row.add("cut",point);
            }
            var trail=new FlowTrail(this,row,targets,batches,item,missing);
            trail.describe(observed,history,detail,cut==null?Integer.MAX_VALUE:cut.get("seq").getAsInt());
        }
        compare(row,check,subject);
        if(!missing.isEmpty())row.add("missing",Json.GSON.toJsonTree(missing));
        for(var v:detail)copy(v.getAsJsonObject(),row,"trialIndex","trial","planCheckIndex","subjectIndex");
        return new Entry(index,row,detail);
    }

    // A report may order ordinary checks before joint logistics groups, and
    // metrics live in a separate array. Never pair by the report's ordinal.
    private JsonObject result(JsonObject report,Scenario.Check check,int index,JsonObject row) {
        String section="report".equals(check.mode())?"metrics":"checks";
        var all=array(report,section);
        var source=Json.GSON.toJsonTree(check.source());
        int found=-1;
        for(int i=0;i<all.size();i++) {
            var result=all.get(i).getAsJsonObject();
            if(!trial.equals(str(result,"trial","")))continue;
            boolean bound=false;
            for(var v:array(result,"clauses"))if(number(v.getAsJsonObject(),"check",-1)==index)bound=true;
            if(!bound && !result.has("clauses"))bound=source.equals(result.get("source")) && check.mode().equals(str(result,"mode",""));
            if(!bound)continue;
            if(found>=0)return new JsonObject();
            found=i;
        }
        if(found<0)return new JsonObject();
        row.addProperty("reportPosition","report.json#/"+section+"/"+found);
        return all.get(found).getAsJsonObject();
    }
    private static JsonObject query(JsonObject result,int index,Set<String> targets,Set<String> batches,String item) {
        var ids=new HashSet<String>();
        for(var v:array(result,"readSet")) {
            var read=v.getAsJsonObject();
            if(number(read,"planCheckIndex",-1)==index && read.has("id"))ids.add(str(read,"id",""));
        }
        JsonObject found=null;
        for(var v:array(result,"queries")) {
            var q=v.getAsJsonObject();
            if(!ids.isEmpty() && !ids.contains(str(q,"id","")))continue;
            if(!item.isEmpty() && !item.equals(str(q,"item","")))continue;
            if(targets.size()!=array(q,"targets").size() ||
                    array(q,"targets").asList().stream().anyMatch(e->!targets.contains(e.getAsString())))continue;
            if(!batches.isEmpty() && array(q,"batches").asList().stream().noneMatch(e->batches.contains(e.getAsString())))continue;
            if(found!=null)return null;
            found=q;
        }
        return found;
    }
    private static JsonObject boundary(JsonObject history,int gt,String phase) {
        for(var v:array(history,"samples")) {
            var sample=v.getAsJsonObject();
            if(number(sample,"gt",Integer.MIN_VALUE)==gt && phase.equals(str(sample,"phase","")) && sample.has("seq"))return sample;
        }
        return null;
    }
    private JsonObject inventory(JsonObject observed,JsonObject subject,int gt,String phase) {
        for(var v:array(observed,"spatialSamples")) {
            var sample=v.getAsJsonObject();
            if(number(sample,"gt",Integer.MIN_VALUE)!=gt || !phase.equals(str(sample,"phase","")) ||
                    !trial.equals(str(sample,"trial","")) || !position(subject).equals(position(sample)))continue;
            if(!sample.has("quantity") || new JsonPrimitive(false).equals(sample.get("loaded")))return null;
            int amount=number(sample,"quantity",0);
            if(subject.has("item")) {
                if(!sample.has("stacks"))return null;
                amount=0;
                for(var e:array(sample,"stacks"))if(Objects.equals(subject.get("item"),e.getAsJsonObject().get("id")))
                    amount+=number(e.getAsJsonObject(),"count",0);
            }
            var proof=ref("spatialSamples",sample);
            copy(proof,sample,"gt","phase","part","dimension","pos","world","block");
            proof.addProperty("quantity",amount);
            return proof;
        }
        return null;
    }
    private static void compare(JsonObject row,Scenario.Check check,JsonObject subject) {
        var expr=check.expression();
        if(!subject.equals(expr.get("left")))return;
        String op=str(expr,"op","");
        var value=object(object(expr,"right"),"value");
        if(!value.has("value") || !Set.of(">",">=","==","<","<=").contains(op))return;
        int expected;
        try { expected=value.get("value").getAsBigDecimal().intValueExact(); }
        catch(RuntimeException ignored) { return; }
        row.add("expected",obj("op",op,"value",expected));
        if(!"FAIL".equals(str(row,"checkStatus","")))return;
        boolean fixed="instant".equals(check.mode()) || "eventually".equals(check.mode());
        if(fixed || row.has("firstViolationGt")) {
            int gt=number(row,"firstViolationGt",number(row,"deadlineGt",0));
            row.addProperty("firstDeviationGt",gt);
            row.addProperty("deviationBasis",row.has("firstViolationGt")?"REPORTED_VIOLATION":"CHECK_FAILED_AT_CUT");
            var delivery=object(object(row,"delivery"),"firstDelivery");
            int high=number(delivery,"maximum",number(object(row,"inventory"),"quantity",-1));
            if(gt==number(row,"deadlineGt",-1) && high>=0 && ((op.equals(">") && high<=expected) ||
                    (Set.of("==",">=").contains(op) && high<expected)))row.addProperty("firstShortfallGt",gt);
            if(row.has("firstShortfallGt") && !row.has("interruption"))
                row.add("interruption",obj("status","NOT_ESTABLISHED","basis","SHORTFALL_AT_CHECK_ONLY"));
        }
    }
}
