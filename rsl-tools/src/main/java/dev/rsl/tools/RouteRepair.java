package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.compiler.IncrementalLayout;
import dev.rsl.compiler.LayoutFrontier;
import dev.rsl.core.*;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.RouteBlueprint;
import dev.rsl.route.Layout;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Local physical repair. Both measurements start in separate, disposable GameTest worlds. */
final class RouteRepair {
    private final Jobs.Context job;
    private final WorkBudget work;
    private final Project project;
    private final Path root;
    private final JsonArray attempts = new JsonArray();
    private final JsonObject result = obj("operation","design_route_repair");
    private Path task;
    private String revision, entry, scene, owner;
    private Scenario spec;
    private long ticks;

    private RouteRepair(JsonObject args, Jobs.Context job) throws IOException {
        this.job=job;
        work=Design.budget(args,job);
        project=Project.open(path(args,"project"));
        root=project.root().toRealPath();
        result.add("attempts",attempts);
    }

    static JsonObject run(JsonObject a, Jobs.Context job) throws Exception {
        var run=new RouteRepair(a,job);
        try {
            return run.repair(a);
        } catch (WorkBudget.Stop e) {
            return run.finish(e.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED",e.getMessage());
        } catch (CancellationException e) {
            return run.finish("CANCELLED","CANCELLED");
        } catch (SyntaxError e) {
            String code=e.code();
            run.result.add("conflict",obj("code",code,"source",e.span(),"reason",e.getMessage()));
            return run.finish(Set.of("NO_SOLUTION","SEARCH_STALLED").contains(code)?code:"ERROR",e.getMessage());
        } catch (IllegalArgumentException e) {
            String reason=String.valueOf(e.getMessage());
            return run.finish(reason.startsWith("BUDGET_EXHAUSTED")?"BUDGET_EXHAUSTED":"ERROR",reason);
        } catch (Simulations.SiteRejection e) {
            var denial=e.response();
            run.result.add("diagnostic",denial);
            for(String field:List.of("code","message","stage","responsibility","basis","runId","site","usage"))
                if(denial.has(field))run.result.add(field,denial.get(field));
            run.pending();
            return run.finish(require(denial,"status"),require(denial,"stopReason"));
        } catch (IOException e) {
            return run.finish("ERROR",e.getMessage());
        }
    }

    private JsonObject repair(JsonObject a) throws Exception {
        var narrowed=strings(a,"authorizedNetworks");
        if(narrowed.isEmpty() || project.editableNetworks().isEmpty())return finish("ERROR","NOT_AUTHORIZED");
        Path original=localFile(path(a,"blueprint"));
        Blueprint parent=BlueprintIO.read(original);
        entry=str(parent.metadata(),"entry",project.entry());
        if(a.has("entry") && !entry.equals(require(a,"entry")) && !entry.endsWith("."+require(a,"entry")))
            return finish("ERROR","PARENT_MISMATCH");
        var units=project.sources(entry);
        revision=Compile.revision(project,units);
        result.addProperty("baseRevision",revision);
        if(!revision.equals(str(a,"baseRevision",revision)) || !revision.equals(str(a,"revision",revision)))
            return finish("ERROR","STALE_REVISION");
        if(!revision.equals(str(parent.metadata(),"revision",revision)))return finish("ERROR","STALE_REVISION");
        if(a.has("profileId") && !parent.profileId().equals(require(a,"profileId")))
            return finish("ERROR","PROFILE_MISMATCH");
        if(a.has("site") && !Objects.equals(parent.metadata().get("site"),a.get("site")))
            return finish("ERROR","CHANGED_SITE");
        result.addProperty("parentId",parent.candidateId());
        result.addProperty("entry",entry);

        // Reconstruct the network and implementation from the selected project revision.
        var profile=TargetProfile.read(localFile(project.profilePath()));
        var compiler=new RslCompiler(units,profile,project.lock(),project.writePolicy(),project.editableParameters());
        var params=parameters(parent.metadata().getAsJsonObject("parameters"));
        Blueprint compiled;
        try(var scope=work.verification();var deployment=new IncrementalLayout(null,null,Compile.site(parent.metadata()));
            var frontier=new LayoutFrontier(true)) {
            var initial=compiler.compile(entry,params,work);
            compiled=initial.blueprint();
            while(!sameDesign(parent,compiled)) {
                var next=frontier.next(initial,work);
                if(next==null)break;
                compiled=next.blueprint();
            }
        }
        var crossbar=compiled.metadata().getAsJsonObject("crossbar");
        if(!sameDesign(parent,compiled))return finish("ERROR","PARENT_MISMATCH");
        if(crossbar==null) {
            if(!project.editableNetworks().containsAll(narrowed))return finish("ERROR","NOT_AUTHORIZED");
            return ordinary(a,parent,original,params,new LinkedHashSet<>(narrowed));
        }
        if(List.of("test","group","tests","bindings","spec-from-run","report").stream().anyMatch(a::has))
            return finish("ERROR","CROSSBAR_REQUIRES_INTERFERENCE_SPEC");
        Scenario frozen=a.has("spec")?Json.read(localFile(path(a,"spec")),Scenario.class):null;
        if(frozen!=null && "RouteLab".equals(frozen.environment()) && frozen.dependencies()!=null &&
                "std.Crossbar".equals(str(frozen.dependencies(),"appliesTo","")) &&
                !frozen.dependencies().has("contractFormat")) {
            result.add("historicalSpecification",obj("specId",frozen.specId(),"scope","history-only"));
            return finish("ERROR","CHANGED_SPEC");
        }
        scene=str(a,"scene",frozen==null?"RouteLab":frozen.name());
        result.addProperty("scene",scene);
        if(narrowed.size()!=1)return finish("ERROR","SELECT_ONE_INTERFERENCE_NETWORK");
        if(!sameConstraints(parent,crossbar))
            return finish("ERROR","PARENT_MISMATCH");
        String prefix=require(crossbar.getAsJsonObject("origin"),"path")+".";
        String requested=narrowed.getFirst();
        owner=requested.startsWith(prefix)?requested:prefix+requested;
        String net=owner.substring(prefix.length());
        if(!project.editableNetworks().contains(owner))
            return finish("ERROR","NOT_AUTHORIZED");
        result.addProperty("authorizedNetwork",owner);
        Pos source=a.has("interference")?pos(a.get("interference")):
                frozen!=null && frozen.conditions().has("interference") && !frozen.conditions().get("interference").isJsonNull()
                        ?pos(frozen.conditions().get("interference")):null;
        var contact=RouteBlueprint.bindInterference(parent,net,source);
        result.add("interference",Json.GSON.toJsonTree(contact));
        result.addProperty("interferenceOrigin",a.has("interference")?"request":frozen!=null?"spec":"exposed-dust");
        spec=RouteBlueprint.specification(parent,scene);
        if(frozen!=null && !spec.equals(frozen))
            return finish("ERROR","CHANGED_SPEC");
        result.addProperty("specId",spec.specId());
        ticks=spec.trials().stream().mapToLong(t->(long)t.warmup()+t.duration()).sum();
        task=newTask();
        result.addProperty("report",task.resolve("repair.json").toString());
        Path fixtures=task.resolve("fixtures");
        Path baseline=fixtures.resolve("baseline");
        // The archived task may have used different limits. This task paid for a fresh compile
        // above. Bind its actual counts to the in-memory input without changing the archive.
        parent.metadata().getAsJsonObject("crossbar").add("work",Json.GSON.toJsonTree(work.progress()));
        RouteBlueprint.exportFixture(parent,scene,baseline);
        result.addProperty("spec",baseline.resolve("spec.json").toString());

        pending("reproduce","local_route","full_fresh_baseline");
        var measurement=measure(parent,"baseline","reproduce",work.used());
        var first=measurement.report();
        String run=require(first,"runId");
        pending("local_route","full_fresh_baseline");
        if("PASS".equals(require(first,"result")))return stopBeforeRepair("NOT_REPRODUCED");
        JsonObject diagnostic=classify(first);
        if(diagnostic==null)return stopBeforeRepair("UNCLASSIFIED");
        result.add("diagnostic",diagnostic);
        if(!net.equals(require(diagnostic,"net")))return stopBeforeRepair("NOT_AUTHORIZED");
        if(!current())return stopBeforeRepair("STALE_REVISION");
        checkpoint();
        work.spend(WorkBudget.Kind.ITERATION,"local route repair");
        var child=RouteBlueprint.repair(parent,scene,task.resolve(run).resolve("feedback.tsv"),measurement.receipt(),work);
        checkpoint();
        if(!current())return finish("ERROR","STALE_REVISION");
        var feedback=child.metadata().getAsJsonObject("crossbar").getAsJsonObject("feedback");
        if(!net.equals(require(feedback,"net")) || !run.equals(require(feedback,"runId")) ||
                feedback.get("frozenNets").getAsInt()!=crossbar.get("lanes").getAsInt()-1 || !parent.ports().equals(child.ports()) ||
                !parent.parts().equals(child.parts()) || !unchangedElsewhere(parent,child))
            return finish("ERROR","OUT_OF_SCOPE_CHANGE");
        child.metadata().addProperty("revision",revision);
        child.metadata().addProperty("parentCandidateId",parent.candidateId());
        Path path=task.resolve("candidate.rsbp");
        BlueprintIO.write(path,child,original);
        child=BlueprintIO.read(path);
        Acceptance.recordCandidate(root,child,path);
        String retest="retested";
        Path next=fixtures.resolve(retest);
        RouteBlueprint.exportFixture(child,scene,next);
        for(String name:List.of("spec.json","ports.tsv","interference.tsv","sweep.tsv"))
            if(Files.mismatch(baseline.resolve(name),next.resolve(name))!=-1)return finish("ERROR","CHANGED_SPEC");
        result.addProperty("blueprint",path.toString());
        result.addProperty("candidateId",child.candidateId());
        result.add("physicalChanges",Design.diff(parent,child));
        result.add("feedback",feedback);
        completed(obj("stage","local_route","candidateId",child.candidateId(),"blueprint",path.toString(),
                "changedSections",feedback.get("changedSections"),"work",work.progress()));
        checkpoint();
        pending("full_fresh_baseline");
        var fresh=measure(child,retest,"full_fresh_baseline",work.used()).report();
        pending();
        if(!current())return finish("ERROR","STALE_REVISION");
        if(!"PASS".equals(require(fresh,"result")) || !run.equals(str(fresh,"triggerRunId","")) ||
                !parent.candidateId().equals(str(fresh,"parentId","")))return finish("FAIL","RETEST_FAILED");
        if(a.has("compareFull") && a.get("compareFull").getAsBoolean()) {
            var comparison=RouteBlueprint.compare(parent,child,scene,work);
            result.add("fullRebuild",Json.GSON.toJsonTree(comparison));
        }
        return finish("PASS","SATISFIED");
    }

    private JsonObject ordinary(JsonObject request,Blueprint parent,Path original,Map<String,Object> parameters,
                                Set<String> permitted) throws Exception {
        var archive=parent.metadata().getAsJsonObject("layout");
        if(archive==null || !archive.has("links"))return finish("ERROR","NO_ADJUSTABLE_NETWORK");
        var paths=new HashSet<String>();
        for(var item:archive.getAsJsonArray("links"))paths.add(require(item.getAsJsonObject(),"from"));
        if(!paths.containsAll(permitted))return finish("ERROR","UNKNOWN_NETWORK");
        var selector=request.deepCopy();
        JsonObject prior=null;
        if(selector.has("report")) {
            if(selector.has("spec-from-run"))return finish("ERROR","SELECTOR_CONFLICT");
            var check=obj("project",root.toString(),"report",selector.remove("report"));
            check.addProperty("blueprint",original.toString());
            if(request.has("role"))check.add("role",request.get("role"));
            work.spend(WorkBudget.Kind.VERIFY,"verify reported failure");
            prior=PatchPlan.original(check,true);
            Path dir=runDir(prior);
            selector.addProperty("spec-from-run",dir.toString());
            if(Diagnosis.diverged(prior))return finish("ERROR","EXECUTOR_FAILURE");
            if(!"FAIL".equals(str(prior,"status","")))return finish("ERROR","NOT_A_FAILED_RUN");
            prior.addProperty("report",dir.resolve("report.json").toString());
            if(prior.has("members"))for(var item:prior.getAsJsonArray("members")) {
                var member=item.getAsJsonObject();
                member.addProperty("report",dir.resolveSibling(require(member,"runId")).resolve("report.json").toString());
            }
            result.add("reportedRun",prior.get("runId"));
        }
        var selection=Acceptance.select(selector);
        var group=selection.group();
        if(selection.members().stream().noneMatch(m->m.physical().candidateId().equals(parent.candidateId())))
            return finish("ERROR","PARENT_MISMATCH");
        if(prior!=null) {
            if(!group.specId().equals(str(prior,"specId","")))return finish("ERROR","CHANGED_SPEC");
            var bound=prior.getAsJsonObject("bindings");
            for(var member:selection.members()) {
                String priorId=bound==null?str(prior,"candidateId",""):str(bound,member.role(),"");
                if(!member.physical().candidateId().equals(priorId))return finish("ERROR","PARENT_MISMATCH");
            }
        }
        var matchingRoles=selection.members().stream()
                .filter(m->m.physical().candidateId().equals(parent.candidateId()))
                .map(m->m.role()).distinct().toList();
        String role=str(request,"role",prior==null?null:str(prior,"selectedRole",null));
        if(role==null&&matchingRoles.size()>1)return finish("ERROR","ROLE_REQUIRED");
        String selectedRole=role==null?matchingRoles.getFirst():role;
        if(!matchingRoles.contains(selectedRole))return finish("ERROR","ROLE_MISMATCH");
        result.addProperty("role",selectedRole);
        scene=group.members().getFirst().scenario().environment();
        if(request.has("scene") && !scene.equals(require(request,"scene")) && !scene.endsWith("."+require(request,"scene")))
            return finish("ERROR","CHANGED_ENVIRONMENT");
        task=newTask();
        result.addProperty("report",task.resolve("repair.json").toString());
        result.addProperty("scene",scene);
        result.addProperty("specId",group.specId());
        result.addProperty("spec",Acceptance.register(root,group).toString());
        result.add("authorizedNetworks",Json.GSON.toJsonTree(permitted));
        pending("reproduce","local_route","full_fresh_baseline");
        if(prior!=null) {
            recordAttempt(prior,parent,"verify_failure");
            if(!RouteFeedback.candidateFault(prior,parent.candidateId(),selectedRole))return stopBeforeRepair("NOT_A_CANDIDATE_FAILURE");
            result.add("reportedFailure",RouteFeedback.signature(prior));
        }
        var before=accept(selection,parent,original,"reproduce");
        if("ERROR".equals(str(before,"status","")))return finish("ERROR","DRIVER_OR_ENVIRONMENT_ERROR");
        if("INCONCLUSIVE".equals(str(before,"status","")))return finish("INCONCLUSIVE","UNCONFIRMED_FAILURE");
        if(!"FAIL".equals(str(before,"status","")))return stopBeforeRepair("NOT_REPRODUCED");
        if(!RouteFeedback.candidateFault(before,parent.candidateId(),selectedRole))return stopBeforeRepair("NOT_A_CANDIDATE_FAILURE");
        if(prior!=null) {
            var reproduced=RouteFeedback.signature(before);
            result.add("reproducedFailure",reproduced);
            if(Objects.equals(before.get("runId"),prior.get("runId")) || !reproduced.equals(result.get("reportedFailure")))
                return stopBeforeRepair("NOT_REPRODUCED");
        }
        var reports=RouteFeedback.members(before);
        RouteFeedback.Finding finding=null;
        for(var entry:reports) {
            var member=entry.getAsJsonObject();
            if("ERROR".equals(str(member,"status","")))return stopBeforeRepair("DRIVER_OR_ENVIRONMENT_ERROR");
            if(!"FAIL".equals(str(member,"status","")))continue;
            if(!selectedRole.equals(str(member,"role","dut")))continue;
            finding=RouteFeedback.find(parent,member,group.specId(),permitted);
            break;
        }
        if(finding==null)return stopBeforeRepair("UNCLASSIFIED");
        var cause=finding.feedback();
        owner=cause.network();
        result.add("diagnostic",finding.diagnostic());
        result.addProperty("triggerRunId",cause.runId());
        if(!current())return finish("ERROR","STALE_REVISION");
        pending("local_route","full_fresh_baseline");
        archive.addProperty("specId",group.specId());
        archive.add("work",Json.GSON.toJsonTree(work.progress()));
        work.spend(WorkBudget.Kind.ITERATION,"repair measured branch "+owner);
        var options=obj();
        if(parent.metadata().has("site"))options.add("site",parent.metadata().get("site"));
        Compile.Product revised;
        try(var scope=IncrementalLayout.repairing(parent,cause,permitted)) {
            revised=Compile.build(project,entry,null,parameters,task.resolve("candidate.rsbp"),Map.of(),
                    original,null,work,Map.of(),Map.of(),Map.of(),options);
        }
        var child=revised.blueprint();
        var info=child.metadata().getAsJsonObject("layout");
        if(info==null || !info.has("repair") || !parent.ports().equals(child.ports()) || !parent.entities().equals(child.entities())
                || !parent.blockEntities().equals(child.blockEntities()) || !parent.designId().equals(child.designId()))
            return finish("ERROR","OUT_OF_SCOPE_CHANGE");
        var repair=info.getAsJsonObject("repair");
        var changed=strings(repair,"rerouted");
        if(!permitted.containsAll(changed) || !changed.contains(owner) || repair.getAsJsonArray("changedCells").isEmpty()
                || !cause.runId().equals(require(repair.getAsJsonObject("feedback"),"runId")))
            return finish("ERROR","OUT_OF_SCOPE_CHANGE");
        var locked=new HashSet<>(parent.cells());
        var after=new HashSet<>(child.cells());
        for(var network:changed) {
            String path="connect["+network+"]";
            locked.removeIf(c->path.equals(c.owner()));
            after.removeIf(c->path.equals(c.owner()));
        }
        if(!locked.equals(after))return finish("ERROR","FIXED_CELLS_CHANGED");
        if(!current())return finish("ERROR","STALE_REVISION");
        result.addProperty("candidateId",child.candidateId());
        result.addProperty("blueprint",revised.path().toString());
        result.add("physicalChanges",Design.diff(parent,child));
        result.add("feedback",repair);
        completed(obj("stage","local_route","candidateId",child.candidateId(),"blueprint",revised.path().toString(),
                "changedSections",repair.get("changedSections"),"work",work.progress()));
        pending("full_fresh_baseline");
        var fresh=accept(selection,child,revised.path(),"full_fresh_baseline");
        pending();
        if(!current())return finish("ERROR","STALE_REVISION");
        if(!"PASS".equals(str(fresh,"status","")))return finish(str(fresh,"status","ERROR"),"RETEST_FAILED");
        return finish("PASS","SATISFIED");
    }

    private JsonObject accept(Acceptance.Selection selection,Blueprint bp,Path file,String stage) throws Exception {
        var bindings=new JsonObject();
        for(var member:selection.members()) {
            boolean replace=member.role().equals(require(result,"role")) &&
                    member.physical().candidateId().equals(require(result,"parentId"));
            bindings.addProperty(member.role(),(replace?file:member.blueprint()).toString());
            if(replace)member.plan().requireCompatible(bp);
        }
        var args=obj("project",root.toString(),"spec",selection.group().specId(),"bindings",bindings,
                "results",task.resolve("runs").toString(),"offline",true);
        var report=Simulations.run(args,job,work);
        if(!selection.group().specId().equals(require(report,"specId")))throw new IOException("CHANGED_SPEC");
        return recordAttempt(report,bp,stage);
    }

    private JsonObject recordAttempt(JsonObject report,Blueprint bp,String stage) {
        var item=obj("stage",stage,"runId",report.get("runId"),"candidateId",bp.candidateId(),
                "specId",report.get("specId"),"report",report.get("report"),"result",report.get("status"),
                "members",report.has("members")?report.getAsJsonArray("members").size():1,"workAfter",work.used());
        attempts.add(item);
        completed(item);
        return report;
    }

    private boolean current() throws IOException {
        Project now=Project.open(root);
        return project.entry().equals(now.entry()) && now.editableNetworks().contains(owner)
                && revision.equals(Compile.revision(now,now.sources(entry)));
    }
    private static boolean sameDesign(Blueprint a,Blueprint b) {
        return a.designId().equals(b.designId()) && a.profileId().equals(b.profileId()) && a.name().equals(b.name()) &&
                a.parts().equals(b.parts()) && a.cells().equals(b.cells()) && a.ports().equals(b.ports()) &&
                a.entities().equals(b.entities()) && a.blockEntities().equals(b.blockEntities());
    }
    private static boolean sameConstraints(Blueprint parent,JsonObject compiled) {
        var cb=parent.metadata().getAsJsonObject("crossbar");
        if(cb==null)return false;
        var actual=cb.deepCopy();
        actual.remove("work");
        var expected=compiled.deepCopy();
        expected.remove("work");
        return actual.equals(expected);
    }
    private boolean unchangedElsewhere(Blueprint a,Blueprint b) {
        // Crossbar stores local network IDs as Cell.owner and qualified paths on the source.
        return a.cells().stream().filter(c->!editable(c)).toList().equals(
                b.cells().stream().filter(c->!editable(c)).toList());
    }
    private boolean editable(Blueprint.Cell c) {
        return c.origin()!=null && owner.equals(c.origin().path()) && (owner.equals(c.owner()) || owner.endsWith("."+c.owner())) &&
                !c.origin().reason().startsWith("fixed ");
    }

    private record Measurement(JsonObject report, WorkBudget.Reservation receipt) {}
    private Measurement measure(Blueprint bp,String fixture,String stage,long prior) throws Exception {
        checkpoint();
        String run=Json.id("run");
        Path dir=task.resolve(run);
        var item=obj("stage",stage,"candidateId",bp.candidateId(),"runId",run,"specId",spec.specId(),
                "summary",dir.resolve("summary.json").toString(),"priorWork",prior);
        var builder=new ProcessBuilder("pwsh","-NoProfile","-File",home().resolve("scripts/Run-World.ps1").toString(),
                "-Offline","-Mode","route","-Id",run,"-Results",task.toString(),"-InputPath",fixture,
                "-JavaHome",System.getProperty("java.home")).directory(task.toFile()).redirectErrorStream(true)
                .redirectOutput(task.resolve(run+".log").toFile());
        var allocation=work.reserve(WorkBudget.Kind.SIMULATION,ticks,"route "+run);
        item.addProperty("allocationId",allocation.id());
        Process process;
        try {
            if(job!=null)job.event(item);
            process=builder.start();
        } catch(IOException | RuntimeException ex) {
            allocation.settle(0);
            throw ex;
        }
        attempts.add(item);
        int exit=process.waitFor();
        if (!Files.isRegularFile(dir.resolve("summary.json"))) {
            if (Files.notExists(dir.resolve("native-started.json"))) allocation.settle(0);
            throw new IOException("ENGINE_FAILED "+run);
        }
        var info=Json.read(dir.resolve("summary.json"));
        if(!run.equals(require(info,"runId")) || !bp.candidateId().equals(require(info,"candidateId")) ||
                !fixture.equals(require(info,"fixture")))throw new IOException("INCOMPLETE_RUN "+run);
        allocation.settle(info.get("simulationTicks").getAsBigDecimal().longValueExact());
        if(exit!=0)throw new IOException("ENGINE_FAILED "+run);
        var execution=Json.read(dir.resolve("execution.json"));
        int checks=spec.trials().stream().mapToInt(t->t.checks().size()).sum();
        if(!run.equals(require(info,"runId")) || !run.equals(require(execution,"runId")) ||
                !"route".equals(require(execution,"mode")) || !project.minecraft().equals(require(execution,"minecraft")) ||
                !fixture.equals(require(info,"fixture")) || !bp.candidateId().equals(require(info,"candidateId")) ||
                ticks!=info.get("simulationTicks").getAsLong() || work.limit()!=info.get("workLimit").getAsLong() ||
                prior!=info.get("priorWork").getAsLong() || prior+ticks!=info.get("workAfterSimulation").getAsLong() ||
                spec.trials().size()!=info.get("caseCount").getAsInt() || checks!=info.get("assertions").getAsInt())
            throw new IOException("INCOMPLETE_RUN "+run);
        var expected=new HashSet<String>();
        for(var trial:spec.trials())for(var check:trial.checks())expected.add(trial.id()+"/"+require(check.expression(),"input"));
        int failed=0;
        for(String line:Files.readAllLines(dir.resolve("assertions.tsv")).stream().skip(1).toList()) {
            String[] row=line.split("\t",-1);
            if(row.length!=17 || !run.equals(row[0]) || !expected.remove(row[1]+"/"+row[2]+"/"+row[3]+"in") ||
                    !Set.of("PASS","FAIL").contains(row[15]))throw new IOException("ASSERTION_MISMATCH "+run);
            if("FAIL".equals(row[15]))failed++;
        }
        if(!expected.isEmpty() || failed!=info.get("failedAssertions").getAsInt() ||
                !(failed==0?"PASS":"FAIL").equals(require(info,"result")))throw new IOException("MISSING_ASSERTIONS "+run);
        try {
            work.spend(WorkBudget.Kind.VERIFY,checks,"review independent route waveforms "+run);
            item.add("waveformReview",dev.rsl.sim.RouteCheck.verifyRun(dir,task.resolve("fixtures").resolve(fixture),spec));
        } catch(IllegalStateException mismatch) { throw new IOException("WAVEFORM_MISMATCH "+mismatch.getMessage(),mismatch); }
        for(String key:List.of("result","simulationTicks","workAfterSimulation","caseCount","assertions","failedAssertions"))
            item.add(key,info.get(key));
        completed(item);
        return new Measurement(info,allocation);
    }

    private JsonObject classify(JsonObject info) throws IOException {
        if(info.get("feedbackRows").getAsInt()!=1 || !info.has("firstPoweredWire"))return null;
        String run=require(info,"runId");
        var wire=info.getAsJsonObject("firstPoweredWire");
        String net=require(wire,"net");
        if(wire.get("power").getAsInt()<=0)return null;
        Path dir=task.resolve(run);
        var rows=Files.readAllLines(dir.resolve("feedback.tsv"));
        if(rows.size()!=2)return null;
        String[] hit=rows.get(1).split("\t",-1);
        if(hit.length!=9 || !run.equals(hit[0]) || !net.equals(hit[1]) || !require(info,"candidateId").equals(hit[8]))return null;
        for(int i=0;i<3;i++)if(wire.getAsJsonArray("local").get(i).getAsInt()!=Integer.parseInt(hit[2+i]))return null;
        JsonObject diagnostic=null;
        for(String line:Files.readAllLines(dir.resolve("assertions.tsv")).stream().skip(1).toList()) {
            var row=line.split("\t",-1);
            if(!"FAIL".equals(row[15]))continue;
            if(!"interference".equals(row[1]) || !net.equals(row[3]))return null;
            if(diagnostic==null) {
                if(!row[16].contains("crosstalk"))return null;
                diagnostic=obj("code","EXTERNAL_CROSSTALK","runId",run,"net",net,"case",row[2],
                        "firstViolationGt",Integer.parseInt(row[13]),"phase",row[14],"violations",row[16],
                        "firstPoweredWire",wire,"source",info.get("interferenceLocal"),"baseline","PASS");
            }
        }
        return diagnostic;
    }

    private Path localFile(Path path) throws IOException {
        Path actual=path.toRealPath();
        if(!actual.startsWith(root))throw new IOException("OUTSIDE_PROJECT");
        return actual;
    }
    private Path newTask() throws IOException {
        Path dir=root;
        for(String sub:List.of("out","repairs","route-repair")) {
            dir=localFile(Files.createDirectories(dir.resolve(sub)));
        }
        return Files.createDirectory(dir.resolve(Json.id("task")));
    }
    private void pending(String... steps) {
        if(job==null)return;
        var items=new JsonArray();
        for(var step:steps)items.add(obj("stage",step,"scene",scene));
        job.unfinished(items);
    }
    private void checkpoint() { if(job!=null)job.checkpoint(); }
    private void completed(JsonObject stage) { if(job!=null)job.retain(stage); }
    private JsonObject stopBeforeRepair(String code) throws IOException {
        pending();
        return finish("NOT_AUTHORIZED".equals(code)||"STALE_REVISION".equals(code)?"ERROR":"FAIL",code);
    }
    private JsonObject finish(String status,String reason) throws IOException {
        result.addProperty("status",status);
        result.addProperty("stopReason",reason);
        if(!"PASS".equals(status) && !result.has("code"))result.addProperty("code","ERROR".equals(status)?reason:status);
        result.add("work",Json.GSON.toJsonTree(work.progress()));
        if(task!=null)Json.write(task.resolve("repair.json"),result);
        return result;
    }
}
