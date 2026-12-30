package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.bridge.ReadTools;
import dev.rsl.core.*;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** A repair is bound to the caller's explicit report and the project's write grant. */
final class Repair {
    private final Project project;
    private final JsonObject args;
    private final WorkBudget budget;
    private final Jobs.Context job;
    private final JsonObject state=obj("candidates",new JsonArray(),"changes",new JsonArray(),"diagnostics",new JsonArray());
    private final JsonArray attempts=new JsonArray();

    private Repair(JsonObject args,Jobs.Context job) throws IOException {
        this.args=args;
        this.job=job;
        project=project(args);
        budget=Design.budget(args,job);
        if (job!=null) {
            state.addProperty("rootJobId",job.jobId());
            state.addProperty("jobId",job.jobId());
        }
        state.add("editableParameters",Json.GSON.toJsonTree(project.editableParameters()));
    }

    static JsonObject call(String operation,JsonObject args,Jobs.Context job) throws Exception {
        var request=new Repair(args,job);
        try {
            if (operation.equals("design_diagnose")) {
                var selected=request.selected();
                request.show(selected,request.verifiedSelection(selected));
                request.locate(selected);
            } else request.repair(operation.equals("design_repair"));
        } catch(WorkBudget.Stop stop) {
            request.state.addProperty("status",stop.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED");
            request.state.addProperty("stopReason",stop.getMessage());
        }
        return request.result();
    }

    private void locate(JsonObject selected) throws IOException {
        state.remove("location");state.remove("trace");
        for (var fault:state.getAsJsonArray("diagnostics")) {
            var f=fault.getAsJsonObject();
            if (!f.has("port") || !f.has("firstViolationGt") || !f.has("evaluatedGt")) continue;
            var query=obj("blueprint",selected.get("blueprint"),"report",selected.get("report"),"port",f.get("port"));
            if (f.has("memberRunId")) {
                var member=path(selected,"report").getParent().resolveSibling(require(f,"memberRunId"));
                query.addProperty("report",member.resolve("report.json").toString());
            }
            if (f.has("trial")) query.add("trial",f.get("trial"));
            state.add("location",ReadTools.call("source_locate",query));
            query.addProperty("from",Math.max(0,f.get("firstViolationGt").getAsInt()-2));
            query.add("to",f.get("evaluatedGt"));
            state.add("trace",ReadTools.call("trace_read",query));
            break;
        }
    }
    private JsonObject result() {
        if (job!=null) state.add("work",Json.GSON.toJsonTree(budget.progress()));
        if (!attempts.isEmpty()) state.add("attempts",attempts);
        return state;
    }

    private JsonObject selected() throws IOException {
        if (!args.has("report")) throw new IllegalArgumentException("MISSING_REPORT 请指定原始报告或运行号");
        Path dir=runDir(args);
        var report=EvidenceView.reportAt(project.root().toRealPath(),dir.toRealPath());
        if(!report.has("members")&&args.has("role")&&!require(args,"role").equals(str(report,"role","dut")))
            throw new IllegalArgumentException("ROLE_MISMATCH 原报告成员与选择的角色不同");
        String id=str(report,"candidateId",str(report,"fixtureId",null));
        if (id==null && report.has("bindings")) {
            var roles=report.getAsJsonObject("bindings");
            if (args.has("role")) id=require(roles,require(args,"role"));
            else if (roles.size()==1) id=roles.entrySet().iterator().next().getValue().getAsString();
        }
        Path file;
        if (args.has("blueprint")) file=path(args,"blueprint");
        else if (!report.has("members") && Files.isRegularFile(BlueprintIO.forEvidence(dir))) file=BlueprintIO.forEvidence(dir);
        else if (id!=null) file=Acceptance.candidate(args,id);
        else throw new IllegalArgumentException("ROLE_REQUIRED 原报告有多个候选，请指定目标角色或蓝图");
        var choice=obj("blueprint",file.toString(),"report",dir.resolve("report.json").toString());
        if (!report.has("members") && report.has("role")) choice.add("role",report.get("role"));
        return choice;
    }
    private JsonObject verifiedSelection(JsonObject selected) throws IOException {
        var input=selected.deepCopy();
        input.addProperty("project",project.root().toString());
        var result=PatchPlan.original(input,true);
        var dir=runDir(result);
        var bp=BlueprintIO.read(path(selected,"blueprint"));
        String id=bp.candidateId();
        String role=PatchPlan.role(result,id,str(args,"role",str(selected,"role",null)));
        selected.addProperty("role",role);
        selected.addProperty("entry",require(bp.metadata(),"entry"));
        selected.addProperty("candidateId",id);
        if (result.has("bindings")) selected.add("bindings",result.get("bindings"));
        var frozen=dir.resolve(result.has("members")?"acceptance.json":"scenario.json");
        selected.addProperty("spec",frozen.toString());
        selected.addProperty("report",dir.resolve("report.json").toString());
        state.addProperty("target",require(bp.metadata(),"entry"));
        return view(result,bp,role);
    }
    private static JsonObject view(JsonObject verified,Blueprint bp,String role) throws IOException {
        if (verified.has("members")) {
            var diagnostics=new JsonArray();
            var others=new JsonArray();
            for (var item:verified.getAsJsonArray("members")) {
                var member=item.getAsJsonObject();
                if (!role.equals(str(member,"role","dut"))) {
                    others.add(obj("role",member.get("role"),"status",member.get("status"),"runId",member.get("runId"),
                            "candidateId",member.get("candidateId")));
                    continue;
                }
                if (!bp.candidateId().equals(require(member,"candidateId"))) throw new IOException("CANDIDATE_MISMATCH "+role);
                if (member.has("diagnostics")) for (var d:member.getAsJsonArray("diagnostics")) {
                    var diagnostic=d.getAsJsonObject().deepCopy();
                    diagnostic.add("memberRunId",member.get("runId"));
                    diagnostic.add("test",member.get("test"));
                    diagnostic.add("member",member.get("member"));
                    diagnostics.add(diagnostic);
                }
            }
            verified.addProperty("candidateId",bp.candidateId());
            verified.addProperty("designId",bp.designId());
            verified.add("diagnostics",diagnostics);
            verified.add("otherRoles",others);
            verified.addProperty("role",role);
        }
        if (!verified.has("diagnostics")) verified.add("diagnostics",new JsonArray());
        Diagnosis.enrich(verified,bp,runDir(verified));
        return verified;
    }
    private boolean sameSelection(JsonObject verified,JsonObject selected) {
        return Objects.equals(state.get("previewCandidateId"),selected.get("candidateId"))
                && Objects.equals(state.get("previewRunId"),verified.get("runId"))
                && str(state,"previewRole","dut").equals(str(selected,"role","dut"));
    }
    private void show(JsonObject selected,JsonObject verified) throws IOException {
        remember(selected,verified,true);
    }
    private void remember(JsonObject selected,JsonObject verified,boolean active) throws IOException {
        String id=verified.has("fixtureId")?require(verified,"fixtureId"):require(verified,"candidateId");
        var header=obj("candidateId",id,"status",verified.get("status"),"blueprint",selected.get("blueprint"),
                "designId",verified.get("designId"),"specId",verified.get("specId"),"runId",verified.get("runId"));
        for (String key:List.of("entry","revision","spec","role","bindings","report","members","otherRoles","fixtureId","complete","unexecuted","measurementOnly")) {
            if (selected.has(key)) header.add(key,selected.get(key));
            if (verified.has(key)) header.add(key,verified.get(key));
        }
        header.entrySet().removeIf(e->e.getValue().isJsonNull());
        if (!header.has("entry")) header.add("entry",state.get("target"));
        var choices=new JsonArray();
        if (active) choices.add(header);
        for (var item:state.getAsJsonArray("candidates")) {
            var prior=item.getAsJsonObject();
            boolean same=id.equals(str(prior,"candidateId","")) && Objects.equals(prior.get("specId"),header.get("specId"))
                    && str(prior,"role","dut").equals(str(header,"role","dut"));
            if (!same || prior.has("runId") && !prior.get("runId").isJsonNull() && !Objects.equals(prior.get("runId"),header.get("runId")))
                choices.add(prior);
        }
        if (!active) choices.add(header);
        state.add("candidates",choices);
        if (!active) return;
        if (!sameSelection(verified,header)) {state.remove("trace");state.remove("location");}
        if (header.has("runId") && !header.get("runId").isJsonNull()) state.add("previewRunId",header.get("runId"));
        else state.remove("previewRunId");
        state.addProperty("previewRole",str(header,"role","dut"));
        if(header.has("entry"))state.add("target",header.get("entry"));
        state.addProperty("status",str(verified,"status","MEASURED"));
        state.addProperty("previewCandidateId",id);
        state.add("diagnostics",verified.has("diagnostics")?verified.get("diagnostics"):new JsonArray());
    }
    private JsonObject simulate(JsonObject selected,String step) throws Exception {
        budget.spend(WorkBudget.Kind.ITERATION,step);
        Path bp=path(selected,"blueprint");
        Path spec=selected.has("spec")?path(selected,"spec"):sidecars(bp).resolve("scenario.json");
        var plan=BlueprintIO.read(bp);
        var request=obj("project",project.root().toString(),"blueprint",bp.toString(),"spec",spec.toString(),
                "offline",yes(args,"offline",true));
        String role=str(selected,"role","dut");
        if (selected.has("bindings")) {
            var bindings=selected.getAsJsonObject("bindings").deepCopy();
            bindings.addProperty(role,bp.toString());
            request.add("bindings",bindings);
        }
        for (String key:List.of("checkpoints","trial")) if (args.has(key)) request.add(key,args.get(key));
        var verdict=view(Simulations.run(request,job==null?null:job.subtask(),budget),plan,role);
        var record=obj("stage",step,"runId",verdict.get("runId"),"specId",verdict.get("specId"),"role",role,
                "candidateId",verdict.get("candidateId"),"status",verdict.get("status"),"report",verdict.get("report"));
        if (verdict.has("fixtureId")) record.add("fixtureId",verdict.get("fixtureId"));
        if (verdict.has("members")) {
            record.add("bindings",verdict.get("bindings"));
            var outcomes=new JsonArray();
            for (var m:verdict.getAsJsonArray("members")) {
                var value=m.getAsJsonObject();
                var summary=new JsonObject();
                for (String k:List.of("runId","member","candidateId","role","status","planId","test","diagnostics","advancedGt"))
                    if (value.has(k)) summary.add(k,value.get(k));
                outcomes.add(summary);
            }
            record.add("members",outcomes);
        }
        attempts.add(record);
        Path dir=sidecars(bp),root=project.root().resolve("out/candidates");
        if (!verdict.has("members") && dir.startsWith(root) && !Files.exists(dir.resolve("report.json"))
                && Files.isRegularFile(dir.resolve("scenario.json")) && Json.read(dir.resolve("scenario.json")).get("specId").equals(verdict.get("specId"))) {
            var run=path(verdict,"report").getParent();
            Files.copy(run.resolve("observations.json"),dir.resolve("observations.json"),StandardCopyOption.REPLACE_EXISTING);
            Files.copy(run.resolve("report.json"),dir.resolve("report.json"));
        }
        return verdict;
    }
    private void pending(String... steps) {
        if(job==null)return;
        var items=new JsonArray();
        for(var step:steps)if(step!=null)items.add(obj("stage",step));
        job.unfinished(items);
    }
    private void stop(String reason) {state.addProperty("stopReason",reason);pending();}
    static JsonArray comparable(JsonObject report) {
        var diagnostics=report.getAsJsonArray("diagnostics").deepCopy();
        for (var item:diagnostics) {
            var diagnostic=item.getAsJsonObject();
            for (var key:List.of("memberRunId","traceRef","runId")) diagnostic.remove(key);
            relativeEvents(diagnostic);
        }
        return diagnostics;
    }
    private static void relativeEvents(com.google.gson.JsonElement element) {
        if (element.isJsonArray()) element.getAsJsonArray().forEach(Repair::relativeEvents);
        if (!element.isJsonObject()) return;
        var value=element.getAsJsonObject();
        // A fresh server need not start at the same world clock. Keep local gt, seq, phase and payload.
        if (value.has("gt") && value.has("phase") && value.has("seq")) value.remove("nativeTime");
        value.entrySet().forEach(entry->relativeEvents(entry.getValue()));
    }
    private void repair(boolean apply) throws Exception {
        var original=selected();
        if (apply) pending("reproduce","repair","full_fresh_baseline");
        var previous=verifiedSelection(original);
        show(original,previous);
        locate(original);
        String blocked=Diagnosis.blocking(previous);
        if (blocked!=null) {stop(blocked);return;}
        var evidence=previous;
        if (apply) {
            evidence=simulate(original,"reproduce");
            remember(original,evidence,false);
            pending("repair","full_fresh_baseline");
            var reproductionBlock=Diagnosis.blocking(evidence);
            if(reproductionBlock!=null && !"NO_MACHINE_FAILURE".equals(reproductionBlock)) {
                state.add("counterexample",evidence.get("diagnostics"));stop(reproductionBlock);return;
            }
            if (!"FAIL".equals(str(evidence,"status","")) || !Objects.equals(previous.get("specId"),evidence.get("specId"))
                    || !Objects.equals(previous.get("bindings"),evidence.get("bindings"))
                    || !comparable(previous).equals(comparable(evidence))) {
                state.add("counterexample",evidence.get("diagnostics"));stop("NOT_REPRODUCED");return;
            }
        }
        var bp=BlueprintIO.read(path(original,"blueprint"));
        var choice=Diagnosis.choose(evidence,bp,project,args);
        if (choice.stop()!=null) {stop(choice.stop());return;}
        state.add("cause",choice.cause());
        var patch=obj("project",project.root().toString(),"blueprint",original.get("blueprint"),
                "role",original.get("role"),"baseRevision",require(bp.metadata(),"revision"),
                "report",original.get("report"),"changes",List.of(choice.change()));
        for (var key:List.of("actor","proposalId","authorization")) if (args.has(key)) patch.add(key,args.get(key));
        if (apply) budget.spend(WorkBudget.Kind.REPAIR,"edit "+require(choice.change(),"path"));
        var changed=PatchPlan.execute(patch,budget,apply);
        if (!apply) {
            changed.add("parentRunId",previous.get("runId"));
            changed.add("parentRole",original.get("role"));
            state.add("lastPreview",changed);
            state.add("status",changed.get("status"));
            state.add("changes",changed.get("changes"));
            state.add("physicalChanges",changed.get("physicalChanges"));
            state.add("parentFailure",previous.get("diagnostics"));
            return;
        }
        if (!"STATIC_OK".equals(str(changed,"status",""))) {state.add("patchError",changed);stop(str(changed,"code","REJECTED"));return;}
        if (!previous.get("specId").equals(changed.get("specId"))) throw new IOException("FROZEN_SPEC_CHANGED");
        if (original.has("bindings")) {
            var bindings=original.getAsJsonObject("bindings").deepCopy();
            bindings.add(require(original,"role"),changed.get("candidateId"));
            changed.add("bindings",bindings);
        }
        if (job!=null) job.retain(changed);
        state.remove("lastPreview");
        state.add("lastPatch",changed);
        state.add("changes",changed.get("changes"));
        state.add("physicalChanges",changed.get("physicalChanges"));
        state.add("parentFailure",previous.get("diagnostics"));
        show(changed,changed);
        pending("full_fresh_baseline");
        var verified=simulate(changed,"full_fresh_baseline");
        show(changed,verified);
        stop("PASS".equals(str(verified,"status",""))?"SATISFIED":"UNSATISFIED");
        Json.write(sidecars(path(changed,"blueprint")).resolve("repair.json"),result());
    }
}
