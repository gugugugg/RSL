package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.farm.FarmStatistics;
import dev.rsl.history.TrialArchive;
import dev.rsl.profile.TargetProfile;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Freeze the roster before executing the test. Formal rows come only from independent verification. */
final class FarmReports {
    private FarmReports() {}

    static Scenario freeze(Scenario scenario,JsonObject options) {
        if(!options.has("farmPlan") && !options.has("farmSlots"))return scenario;
        String revision=Semantics.revision(scenario.dependencies());
        if(!Semantics.isV3(revision))
            throw new IllegalArgumentException("FARM_PLAN_REVISION 正式统计须使用 draft.3 或 draft.4 冻结新测试");
        var plan=options.getAsJsonObject("farmPlan");
        if(plan==null || !yes(plan,"formal",false))throw new IllegalArgumentException("FARM_PLAN_REQUIRED 需提供 formal=true 的 farmPlan");
        if(plan.has("semanticRevision") && !revision.equals(Semantics.revision(plan)))
            throw new IllegalArgumentException("FARM_PLAN_REVISION 统计计划与测试的语义修订不一致");
        FarmStatistics.validateFormal(plan);
        var roster=new LinkedHashMap<String,JsonObject>();
        for(var item:plan.getAsJsonArray("frozen")) {
            var row=item.getAsJsonObject();
            roster.put(require(row,"id"),row);
        }
        var mapping=options.getAsJsonObject("farmSlots");
        var slots=new JsonObject();
        var assigned=new HashSet<String>();
        for(var trial:scenario.trials()) {
            String key=trial.id();
            String sample=null;
            if(mapping!=null && mapping.has(key))sample=require(mapping,key);
            if(mapping==null) {
                var hits=roster.entrySet().stream().filter(e->key.equals(str(e.getValue(),"trial",null))).toList();
                if(hits.size()==1)sample=hits.getFirst().getKey();
                else if(hits.isEmpty() && scenario.trials().size()==1 && roster.size()==1)sample=roster.keySet().iterator().next();
            }
            if(sample==null)continue;
            var planned=roster.get(sample);
            if(planned==null || !key.equals(str(planned,"trial",key)) || !assigned.add(sample))
                throw new IllegalArgumentException("FARM_SLOT_MISMATCH "+key+" / "+sample);
            slots.addProperty(key,sample);
        }
        if(slots.isEmpty() || mapping!=null && !mapping.equals(slots))
            throw new IllegalArgumentException("FARM_SLOT_MISMATCH 用 farmSlots 将当前测试的试次名映射到预定样本号");
        var deps=scenario.dependencies().deepCopy();
        deps.add("farmPlan",plan.deepCopy());
        deps.add("farmSlots",slots);
        var frozen=scenario.withDependencies(deps);
        frozen.validateContract();
        return frozen;
    }

    static JsonObject evaluate(JsonObject request) {
        var plan=request.getAsJsonObject("plan");
        if(plan==null)return FarmStatistics.evaluate(request);
        boolean formal=yes(plan,"formal",false);
        var verified=new HashMap<String,FarmStatistics.Archive>();
        var rejected=new HashMap<String,String>();
        var legacy=new HashSet<String>();
        if(request.has("samples"))for(var item:request.getAsJsonArray("samples")) {
            var sample=item.getAsJsonObject();
            if(!sample.has("report"))continue;
            String reference=require(sample,"report");
            if(verified.containsKey(reference) || rejected.containsKey(reference) || legacy.contains(reference))continue;
            try {
                var dir=runDir(obj("report",reference));
                var file=dir.resolve("scenario.json");
                if(!formal && !Files.isRegularFile(file)) {
                    legacy.add(reference);
                    continue;
                }
                var spec=Json.read(file,Scenario.class);
                String revision=Semantics.revision(spec.dependencies());
                if(!Semantics.isV3(revision)) {
                    if(formal)throw new IOException("UNVERIFIED_SEMANTIC_REVISION");
                    legacy.add(reference);
                    continue;
                }
                var report=dir.resolve("report.json");
                if(Files.isRegularFile(Path.of(reference)) && !Files.isSameFile(Path.of(reference),report))
                    throw new IOException("MEMBER_REPORT_REQUIRED");
                try(var scope=Semantics.use(revision)) {
                    Acceptance.readGroup(file);
                    Simulations.verify(obj("report",report.toString()),(root,bp,frozen,observed,result,facts)->{
                        if(formal)original(root,frozen,observed,result);
                        verified.put(reference,new FarmStatistics.Archive(bp,frozen,observed,result));
                    });
                }
                if(!verified.containsKey(reference))throw new IOException("MEMBER_REPORT_REQUIRED");
            } catch(IOException | RuntimeException failure) {
                verified.remove(reference);
                rejected.put(reference,Objects.toString(failure.getMessage(),"UNVERIFIED_REPORT"));
            }
        }
        if(!verified.isEmpty() || Semantics.isV3(Semantics.revision(plan)))
            for(String ref:legacy)rejected.put(ref,"MIXED_SEMANTIC_REVISION");
        return FarmStatistics.evaluate(request,verified,rejected);
    }

    private static void original(Path root,Scenario scenario,JsonObject raw,JsonObject verified) throws IOException {
        if(!Objects.equals(Semantics.revision(scenario.dependencies()),Semantics.revision(raw))
                || !scenario.planId().equals(str(raw,"planId",null)))
            throw new IOException("EXECUTION_PLAN_CHANGED");
        if(verified.has("branch") || scenario.dependencies().has("diagnostic") || Files.exists(root.resolve("branch.json"))
                || raw.has("replayOf") || raw.has("parentRunId"))throw new IOException("REPLAY_OR_BRANCH");
        var receipt=raw.getAsJsonObject("receipt");
        if(receipt==null || !receipt.has("allocation") || !receipt.equals(Json.read(root.resolve("reservation.json")))
                || !receipt.equals(Json.read(root.resolve("native-started.json"))))
            throw new IOException("MISSING_OR_MISMATCHED_RECEIPT");
        var check=raw.getAsJsonObject("profileCheck");
        if(check==null || !check.has("running") || !Objects.equals(check.get("compiled"),raw.get("profileId"))
                || !check.equals(Json.read(root.resolve("profile-check.json"))) ||
                !TargetProfile.read(root.resolve("profile.json")).id().equals(str(raw,"profileId","")))
            throw new IOException("NATIVE_PROFILE_MISMATCH");
        var execution=Json.read(root.resolve("execution.json"));
        if(!Objects.equals(execution.get("runId"),raw.get("runId")) || !"execute".equals(str(execution,"mode",""))
                || !Objects.equals(execution.get("minecraft"),raw.get("minecraft")))
            throw new IOException("NATIVE_EXECUTION_MISMATCH");
        var original=Json.read(root.resolve("report.json"));
        for(String key:List.of("status","complete","uncovered","unexecuted"))
            if(!Objects.equals(original.get(key),verified.get(key)))throw new IOException("REPORT_REJUDGE_MISMATCH_"+key);
        for(String key:List.of("metrics","checks"))
            if(!Objects.equals(values(original,key),values(verified,key)))throw new IOException("REPORT_REJUDGE_MISMATCH_"+key);
        var packed=root.resolve("history.rsev");
        if((original.has("history") || Files.isRegularFile(packed)) && !TrialArchive.read(packed).equals(raw))
            throw new IOException("OBSERVATION_ARCHIVE_MISMATCH");
    }

    // Read sets and transport diagnostics can be expanded by a new reader independently of the result.
    private static JsonElement values(JsonObject report,String key) {
        var list=report.get(key);
        if(list==null || !list.isJsonArray())return list;
        var result=new JsonArray();
        for(var e:list.getAsJsonArray()) {
            if(!e.isJsonObject()) { result.add(e);continue; }
            var row=new JsonObject();
            var fields=e.getAsJsonObject();
            for(var field:fields.entrySet()) {
                String name=field.getKey();
                if(name.equals("transport") || name.equals("readSet") || name.equals("conditionScope"))continue;
                if(name.equals("externalReceipts") && field.getValue().equals(new JsonPrimitive(0)))continue;
                if(name.equals("externalBeforeDelivery") && field.getValue().equals(
                        obj("minimum",0,"maximum",0,"includedIn","lossBeforeDelivery")))continue;
                row.add(name,name.equals("checks") || name.equals("queries")?values(fields,name):field.getValue());
            }
            result.add(row);
        }
        return result;
    }
}
