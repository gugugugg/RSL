package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import dev.rsl.sim.Judge;
import dev.rsl.history.History;
import dev.rsl.history.TrialArchive;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** One directory per invocation. Archived reports are read without modifying the original files. */
final class Simulations {
    private Simulations() {}
    private record Input(Path bp,Path profile,Scenario spec,Path runs) {}
    static JsonObject verify(JsonObject request) throws IOException {
        var a=Acceptance.normalized(request);
        if (a.has("spec-from-run") || a.has("group") || a.has("revision"))
            throw new IllegalArgumentException("SELECTOR_CONFLICT 历史重判与新运行必须分开");
        Path dir=runDir(a);
        Path selected=dir.resolve("report.json");
        if (Files.isRegularFile(selected)) {
            var archived=Json.read(selected);
            if (archived.has("members") && archived.has("groupRunId")) return verifyGroup(a,dir,archived);
        }
        if (a.has("bindings")) throw new IllegalArgumentException("ROLE_MISMATCH 单次报告只接受所选蓝图");
        Path bp=a.has("blueprint")?path(a,"blueprint"):BlueprintIO.forEvidence(dir);
        if (!a.has("blueprint") && !Files.isRegularFile(bp) && Files.isRegularFile(selected)) {
            var report=Json.read(selected);
            var id=str(report,"candidateId",str(report,"fixtureId",null));
            if (id!=null) bp=Acceptance.candidate(obj("project",Acceptance.root(a,dir).toString()),id);
        }
        Path spec=dir.resolve("scenario.json");
        Scenario frozen;
        if (Files.isRegularFile(spec)) frozen=Json.read(spec,Scenario.class);
        else if (a.has("spec") && !require(a,"spec").matches("[a-zA-Z0-9_-]+") && Json.read(path(a,"spec")).has("trials"))
            frozen=Json.read(path(a,"spec"),Scenario.class);
        else if (a.has("spec")) {
            var original=Acceptance.frozen(a,Acceptance.root(a,bp),bp);
            frozen=original.plan(Json.read(selected).get("member")==null?0:Json.read(selected).get("member").getAsInt());
        } else frozen=Json.read(sidecars(bp).resolve("scenario.json"),Scenario.class);
        if (a.has("spec")) {
            var ref=require(a,"spec");
            if (ref.matches("[a-zA-Z0-9_-]+")) {
                if (!ref.equals(frozen.specId())) throw new IOException("SPEC_ID_MISMATCH "+ref);
            } else {
                var supplied=Json.read(path(a,"spec"));
                if (!frozen.specId().equals(str(supplied,"specId",""))) throw new IOException("SPEC_ID_MISMATCH "+ref);
                if (supplied.has("members") || supplied.has("rule")) {
                    var group=Acceptance.readGroup(path(a,"spec"));
                    var saved=Json.read(selected);
                    int member=saved.has("member")?saved.get("member").getAsInt():0;
                    if (member<0 || member>=group.members().size() || !frozen.sameExecution(group.plan(member)))
                        throw new IOException("MEMBER_PLAN_MISMATCH "+ref);
                } else if (!supplied.has("trials") || !frozen.sameExecution(Json.GSON.fromJson(supplied,Scenario.class)))
                    throw new IOException("FROZEN_SPEC_CHANGED "+ref);
            }
        }
        if (a.has("test")&&!frozen.name().equals(require(a,"test"))&&!frozen.name().endsWith("."+require(a,"test")))
            throw new IllegalArgumentException("报告对应测试为 "+frozen.name());
        var physical=BlueprintIO.read(bp);
        var issues=Semantics.gaps(physical,frozen);
        if (!issues.isEmpty()) {
            var archived=Json.read(selected);
            String key=archived.has("fixtureId")?"fixtureId":"candidateId";
            if (!physical.candidateId().equals(str(archived,key,"")) || !physical.designId().equals(str(archived,"designId",""))
                    || !physical.profileId().equals(str(archived,"profileId","")) || !frozen.specId().equals(str(archived,"specId","")))
                throw new IOException("历史报告、候选或规格不匹配");
            if (archived.has("status")) archived.add("historicalStatus",archived.remove("status"));
            archived.addProperty("status","HISTORICAL");
            archived.addProperty("historicalOnly",true);
            archived.add("warnings",Json.GSON.toJsonTree(issues));
            return archived;
        }
        frozen.requireCompatible(physical);
        JsonObject observed=Json.read(dir.resolve("observations.json"));
        JsonObject result=new Judge(physical,frozen,observed).evaluate();
        if (observed.has("receipt")) {
            var receipt=observed.getAsJsonObject("receipt");
            for (var field:List.of("runId","candidateId","specId","planId"))
                if (!Objects.equals(receipt.get(field),observed.get(field))) throw new IOException("RECEIPT_MISMATCH "+field);
            if (!Files.isRegularFile(selected)) throw new IOException("MISSING_REPORT "+selected);
            var saved=Json.read(selected);
            for (var field:List.of("rootJobId","groupRunId","member","role","specRevision","reservedGt"))
                if (!Objects.equals(receipt.get(field),saved.get(field))) throw new IOException("RECEIPT_MISMATCH "+field);
        }
        if(Files.isRegularFile(selected)) {
            var archived=Json.read(selected);
            if(result.has("fixtureId") && !archived.has("fixtureId") && archived.has("candidateId"))
                archived.add("fixtureId",archived.remove("candidateId"));
            for(String k:List.of("runId","candidateId","fixtureId","profileId","specId","designId","status"))
                if(!Objects.equals(result.get(k),archived.get(k)))throw new IOException("报告与重新求值不一致 "+k);
            if (archived.has("advancedGt")) {
                if (!Objects.equals(observed.get("advancedGt"),archived.get("advancedGt")) ||
                        archived.get("reservedGt").getAsLong()!=InputPolicy.maxTicks(frozen))
                    throw new IOException("TICK_USAGE 原生推进记录与报告不符");
                result.add("advancedGt",observed.get("advancedGt"));
                result.addProperty("reservedGt",InputPolicy.maxTicks(frozen));
                result.add("mapping",frozen.mapping(physical));
                if (!result.get("mapping").equals(archived.get("mapping"))) throw new IOException("MAPPING_MISMATCH");
                if (physical.metadata().has("revision")) result.add("candidateRevision",physical.metadata().get("revision"));
                if (frozen.dependencies().has("worldBaseline"))
                    result.add("worldRevision",frozen.dependencies().getAsJsonObject("worldBaseline").get("revision"));
            }
            for (var field:List.of("member","role","specRevision","rootJobId","groupRunId","branch","history"))
                if (archived.has(field)) result.add(field,archived.get(field));
        }
        if (!result.has("branch") && Files.isRegularFile(dir.resolve("branch.json")))
            result.add("branch",Json.read(dir.resolve("branch.json")));
        return result;
    }
    private static JsonObject verifyGroup(JsonObject a,Path dir,JsonObject archived) throws IOException {
        var group=Json.read(dir.resolve("acceptance.json"),Acceptance.Group.class);
        Acceptance.validate(group);
        if (!archived.has("members") || !archived.get("members").isJsonArray()
                || !group.specId().equals(str(archived,"specId","")) || !group.rule().equals(archived.get("rule"))
                || group.members().size()!=archived.getAsJsonArray("members").size()) throw new IOException("GROUP_MISMATCH "+dir);
        if (a.has("spec") && !group.specId().equals(str(a,"spec",""))) {
            var ref=require(a,"spec");
            if (ref.matches("[a-zA-Z0-9_-]+") || !group.specId().equals(Acceptance.readGroup(path(a,"spec")).specId()))
                throw new IOException("SPEC_ID_MISMATCH "+dir);
        }
        if (a.has("test")) throw new IllegalArgumentException("SELECTOR_CONFLICT 组重判不得指定单项测试");
        var statuses=new ArrayList<String>();
        var verified=new JsonArray();
        if (!require(archived,"runId").equals(require(archived,"groupRunId"))) throw new IOException("GROUP_ID_MISMATCH");
        var names=new LinkedHashSet<String>();
        for (var item:group.members()) names.add(item.role());
        if (!archived.has("bindings") || !archived.get("bindings").isJsonObject()
                || !names.equals(archived.getAsJsonObject("bindings").keySet())) throw new IOException("ROLE_MISMATCH");
        var bindings=a.has("bindings") || a.has("blueprint")?Acceptance.bind(a,names):Map.<String,Path>of();
        var roles=new TreeMap<String,String>();
        for (int i=0;i<group.members().size();i++) {
            var prior=archived.getAsJsonArray("members").get(i).getAsJsonObject();
            String role=group.members().get(i).role();
            Path member=dir.resolveSibling(require(prior,"runId"));
            var plan=Json.read(member.resolve("scenario.json"),Scenario.class);
            if (!plan.specId().equals(group.specId()) || !group.plan(i).sameExecution(plan)) throw new IOException("MEMBER_PLAN_MISMATCH "+i);
            if (!Objects.equals(archived.get("groupRunId"),prior.get("groupRunId"))
                    || !Objects.equals(archived.get("rootJobId"),prior.get("rootJobId"))
                    || !role.equals(str(prior,"role","")) || !new JsonPrimitive(i).equals(prior.get("member")))
                throw new IOException("GROUP_RUN_MISMATCH "+i);
            var args=obj("report",member.toString(),"project",Acceptance.root(a,dir).toString());
            if (bindings.containsKey(role)) args.addProperty("blueprint",bindings.get(role).toString());
            var single=verify(args);
            String id=str(single,"candidateId",str(single,"fixtureId",""));
            if (!roles.computeIfAbsent(role,k->id).equals(id) || !id.equals(str(archived.getAsJsonObject("bindings"),role,"")))
                throw new IOException("ROLE_MISMATCH "+role);
            for (var field:List.of("runId","candidateId","fixtureId","specId","planId","status","rootJobId","groupRunId","member","role"))
                if (!Objects.equals(single.get(field),prior.get(field))) throw new IOException("GROUP_MISMATCH "+field);
            verified.add(single);
            statuses.add(str(single,"status","MEASURE"));
        }
        var result=archived.deepCopy();
        result.addProperty("report",dir.resolve("report.json").toString());
        result.add("members",verified);
        complete(result,group,statuses);
        if (!Objects.equals(result.get("status"),archived.get("status"))) throw new IOException("GROUP_MISMATCH status");
        return result;
    }
    static JsonObject run(JsonObject a, Jobs.Context job,WorkBudget budget) throws Exception {
        if (a.has("report")) return verify(a);
        var selection=Acceptance.select(a);
        var group=selection.group();
        boolean grouped=group.members().size()>1 || !group.specId().equals(group.members().getFirst().scenario().specId());
        String groupId=grouped?Json.id("run"):null;
        var reports=new JsonArray();
        var statuses=new ArrayList<String>();
        var pending=new JsonArray();
        var roles=new JsonObject();
        for (var member:selection.members()) {
            roles.addProperty(member.role(),member.physical().candidateId());
            pending.add(obj("member",pending.size(),"test",member.plan().name(),"role",member.role(),"specId",group.specId()));
        }
        var record=obj("runId",groupId,"groupRunId",groupId,"specId",group.specId(),"rule",group.rule(),
                "revision",group.revision(),"bindings",roles,"status","INCOMPLETE");
        if (job!=null) { job.unfinished(pending.deepCopy()); record.addProperty("rootJobId",job.jobId()); }
        Path aggregate=grouped?selection.runs().resolve(groupId):null;
        if (grouped) {
            Files.createDirectories(aggregate);
            Json.write(aggregate.resolve("acceptance.json"),group);
            record.add("members",reports);
            record.add("unfinished",pending);
            Json.write(aggregate.resolve("progress.json"),record);
        }
        for (int i=0;i<selection.members().size();i++) {
            var member=selection.members().get(i);
            var src=new Input(member.blueprint(),member.profile(),member.plan(),selection.runs());
            var report=execute(src,a,job,budget,null,selection.root(),group,groupId,i);
            reports.add(report);
            statuses.add(str(report,"status","MEASURE"));
            pending.remove(0);
            if (job!=null) job.unfinished(pending.deepCopy());
            if (grouped) Json.write(aggregate.resolve("progress.json"),record);
        }
        if (!grouped) return reports.get(0).getAsJsonObject();
        complete(record,group,statuses);
        record.addProperty("report",aggregate.resolve("report.json").toString());
        Json.write(aggregate.resolve("report.json"),record);
        Json.write(aggregate.resolve("progress.json"),record);
        Acceptance.recordRun(selection.root(),groupId,aggregate,group);
        return record;
    }
    static void complete(JsonObject result,Acceptance.Group group,List<String> statuses) {
        boolean modern=group.members().stream().anyMatch(item->item.scenario().timingSemantics());
        String verdict=Acceptance.verdict(group.rule(),statuses,modern);
        if(modern) {
            var required=new BitSet();
            Acceptance.required(group.rule(),statuses,required);
            var missing=new JsonArray();
            boolean measurementOnly=true;
            var members=result.getAsJsonArray("members");
            for(int index=0;index<members.size();index++) {
                var report=members.get(index).getAsJsonObject();
                measurementOnly&=report.has("measurementOnly") && report.get("measurementOnly").getAsBoolean();
                if(!required.get(index))continue;
                var rows=report.getAsJsonArray("unexecuted");
                if(rows==null)continue;
                for(var item:rows) {
                    var row=item.getAsJsonObject().deepCopy();
                    row.addProperty("member",index);
                    row.addProperty("role",group.members().get(index).role());
                    row.addProperty("test",group.members().get(index).scenario().name());
                    if(report.has("runId") && !report.get("runId").isJsonNull()) row.add("runId",report.get("runId"));
                    missing.add(row);
                }
            }
            result.addProperty("complete",missing.isEmpty());
            result.add("unexecuted",missing);
            result.addProperty("measurementOnly",measurementOnly);
        }
        if ("MEASURE".equals(verdict)) {
            result.remove("status");
            result.addProperty("kind","MEASURE");
        } else result.addProperty("status",verdict);
    }
    private static JsonObject execute(Input src,JsonObject a, Jobs.Context job,WorkBudget budget,JsonObject branch) throws Exception {
        return execute(src,a,job,budget,branch,Acceptance.root(a,src.bp),Acceptance.single(src.spec,null),null,0);
    }
    private static JsonObject execute(Input src,JsonObject a, Jobs.Context job,WorkBudget budget,JsonObject branch,
                                      Path root,Acceptance.Group group,String groupId,int index) throws Exception {
        if (job==null) job=Jobs.current();
        if (job!=null) job.checkpoint();
        if (budget==null) budget=Design.budget(a,job);
        var physical=BlueprintIO.read(src.bp);
        src.spec.requireCompatible(physical);
        var gaps=dev.rsl.history.WorldCopy.gaps(src.spec);
        if (!gaps.isEmpty()) throw new Acceptance.Missing(gaps);
        String id=Json.id("run");
        Path dir=src.runs.resolve(id);
        long planned=InputPolicy.maxTicks(src.spec);
        var ticket=budget.reserve(WorkBudget.Kind.SIMULATION,planned,"run "+id);
        boolean started=false;
        long advanced=-1;
        try {
            Files.createDirectories(dir);
            Files.copy(src.bp,dir.resolve("candidate.rsbp"));
            Files.copy(src.profile,dir.resolve("profile.json"));
            Json.write(dir.resolve("scenario.json"),src.spec);
            Json.write(dir.resolve("acceptance.json"),group);
            var installation=Installation.of(physical,src.spec);
            Json.write(dir.resolve("installation.json"),installation.describe(physical,src.spec));
            Json.write(dir.resolve("reservation.json"),obj("allocation",ticket.id(),"reservedGt",planned,
                    "rootJobId",job==null?null:job.jobId(),"runId",id,"candidateId",physical.candidateId(),"specId",src.spec.specId(),
                    "groupRunId",groupId,"member",index,"role",group.members().get(index).role(),
                    "specRevision",group.revision(),"planId",src.spec.planId()));
            var conflict=installation.fixtureConflict(physical);
            if (conflict.isPresent()) {
                var file=dir.resolve("site.json");
                Json.write(file,conflict.get());
                throw new SiteRejection(file,conflict.get());
            }
            if (a.has("debug")) Json.write(dir.resolve("debug.json"),a.getAsJsonObject("debug"));
            if (a.has("checkpoints")) {
                var history=obj("checkpoints",a.getAsJsonArray("checkpoints"));
                if(a.has("trial"))history.add("trial",a.get("trial"));
                if(branch!=null && branch.has("parentRunId")) {
                    for(String k:List.of("parentRunId","baseSpecId","snapshot","identities","exploratory","observeHistory"))
                        if(branch.has(k))history.add(k,branch.get(k));
                }
                Json.write(dir.resolve("history-request.json"),history);
            }
            if (branch!=null) Json.write(dir.resolve("branch.json"),branch);
            if (job!=null) job.event(obj("event","world_start","runId",id,"test",src.spec.name()));
            if (File.separatorChar!='/' && !Files.isRegularFile(home().resolve("scripts/Run-World.ps1"))) throw new IOException("缺少原生运行器");
            started=true;
            launch(src.runs,dir,id,yes(a,"offline",true),job);
        } catch (SiteRejection denied) {
            started=Files.exists(dir.resolve("tick-usage.json")) || Files.exists(dir.resolve("observations.json"));
            throw denied;
        } catch (BeforeWorld failure) {
            started=false;
            throw failure;
        } finally {
            if (!started) ticket.settle(0);
            else if (Files.isRegularFile(dir.resolve("observations.json")) || Files.isRegularFile(dir.resolve("tick-usage.json"))) {
                var observations=Json.read(dir.resolve(Files.isRegularFile(dir.resolve("observations.json"))?"observations.json":"tick-usage.json"));
                if (observations.has("advancedGt")) {
                    advanced=observations.get("advancedGt").getAsLong();
                    ticket.settle(advanced);
                }
            }
        }
        if (advanced<0) throw new IOException("MISSING_TICK_ACCOUNTING "+id+" "+ticket.id());
        var report=Judge.verify(dir.resolve("candidate.rsbp"),dir.resolve("scenario.json"),dir);
        report.add("history",TrialArchive.write(dir));
        if (branch!=null) report.add("branch",branch);
        if (job!=null) report.addProperty("rootJobId",job.jobId());
        if (groupId!=null) report.addProperty("groupRunId",groupId);
        if (group.revision()!=null) report.addProperty("specRevision",group.revision());
        report.addProperty("member",index);
        report.addProperty("role",group.members().get(index).role());
        report.addProperty("advancedGt",advanced);
        report.addProperty("reservedGt",planned);
        report.add("mapping",src.spec.mapping(physical));
        if (src.spec.dependencies().has("worldBaseline"))
            report.add("worldRevision",src.spec.dependencies().getAsJsonObject("worldBaseline").get("revision"));
        if (physical.metadata().has("revision")) report.add("candidateRevision",physical.metadata().get("revision"));
        Json.write(dir.resolve("report.json"),report);
        Acceptance.recordRun(root,id,dir,group);
        report.addProperty("report",dir.resolve("report.json").toString());
        report.addProperty("blueprint",dir.resolve("candidate.rsbp").toString());
        if (job!=null) job.retain(obj("runId",id,"specId",group.specId(),"report",report.get("report"),
                "candidateId",physical.candidateId(),"status",report.get("status")));
        return report;
    }
    static final class SiteRejection extends IOException {
        private final Path file;
        private final JsonObject facts;
        SiteRejection(Path file,JsonObject facts) {
            super(("FIXTURE_OVERLAP".equals(str(facts,"code",""))?"FIXTURE_OVERLAP":"SITE_"+str(facts,"status","UNKNOWN"))+" "+file);
            this.file=file;
            this.facts=facts;
        }
        JsonObject response() throws IOException {
            var dir=file.getParent();
            var subject=BlueprintIO.read(dir.resolve("candidate.rsbp"));
            boolean fixture="FIXTURE_OVERLAP".equals(str(facts,"code",""));
            var result=obj("status","FAIL".equals(str(facts,"status",""))?"ERROR":"INCONCLUSIVE",
                    "code",fixture?"FIXTURE_OVERLAP":"SITE_"+str(facts,"status","UNKNOWN"),"message",getMessage(),
                    "stage","installation","responsibility",fixture?"input":"environment",
                    "stopReason",fixture?"INVALID_STIMULUS":"UNMET_ENVIRONMENT",
                    "basis",file.toString(),"runId",dir.getFileName().toString(),"site",facts,
                    subject.metadata().has("environmentOnly")?"fixtureId":"candidateId",subject.candidateId(),
                    "specId",Json.read(dir.resolve("scenario.json")).get("specId"));
            var usage=dir.resolve("tick-usage.json");
            if(Files.isRegularFile(usage))result.add("usage",Json.read(usage));
            return result;
        }
    }
    private static final class BeforeWorld extends IOException {
        BeforeWorld(String message,Throwable cause) { super(message,cause); }
    }
    private static void launch(Path runs,Path input,String id,boolean offline,Jobs.Context job) throws Exception {
        boolean unix=File.separatorChar=='/';
        Path script=home().resolve(unix?"scripts/engine/engine-26.4.1.json":"scripts/Run-World.ps1");
        if(!Files.isRegularFile(script))throw new BeforeWorld("缺少原生运行器 "+script,null);
        List<String> command;
        if (unix) {
            command=List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-cp",System.getProperty("java.class.path"),NativeEngine.class.getName(),home().toString(),
                    runs.toString(),input.toString(),id);
        } else {
            command=new ArrayList<>(List.of("pwsh","-NoProfile","-File",script.toString(),"-Mode","execute",
                    "-Id",id,"-Results",runs.toString(),"-InputPath",input.toString(),"-JavaHome",System.getProperty("java.home")));
            if(offline)command.add("-Offline");
        }
        Path log=input.resolve("server.log");
        Process proc;
        try {
            proc=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        } catch (IOException failure) {
            throw new BeforeWorld("无法启动原生运行器 "+script,failure);
        }
        // A running world is allowed to finish a trial before cancellation so a completed result can be retained.
        boolean requested=false;
        while(!proc.waitFor(2,TimeUnit.SECONDS)) {
            if(job!=null && job.cancelled()&&!requested) {
                requested=true;
                if(Files.exists(input.resolve("debug.json")))Json.write(input.resolve("control.json"),obj("action","cancel"));
                job.event(obj("event","stopping_after_world","runId",id));
            }
        }
        if(proc.exitValue()!=0) {
            var site=input.resolve("site.json");
            if(Files.isRegularFile(site)) {
                var facts=Json.read(site);
                String verdict=str(facts,"status","");
                boolean assumed=facts.has("assumptionCase") &&
                        "PASS".equals(str(facts.getAsJsonObject("assumptionCase"),"status",""));
                if(verdict.equals("FAIL") || verdict.equals("UNKNOWN") && !assumed) throw new SiteRejection(site,facts);
            }
            if (Files.notExists(input.resolve("native-started.json")) && Files.notExists(input.resolve("tick-usage.json"))
                    && Files.notExists(input.resolve("observations.json"))) {
                var evidence=input.resolve("profile-check.json");
                if (Files.isRegularFile(evidence)) {
                    var profile=Json.read(evidence);
                    if ("RECOMPILE_REQUIRED".equals(str(profile,"status",""))) {
                        var active=input.resolve("active-profile.json");
                        throw new BeforeWorld("RECOMPILE_REQUIRED "+profile.get("conflicts")+" "+
                                (Files.isRegularFile(active)?active:evidence),null);
                    }
                }
                throw new BeforeWorld("ENGINE_NOT_STARTED 原生世界未开始，见 "+log,null);
            }
            throw new IOException("ENGINE_INTERRUPTED 原生世界未正常结束，见 "+log);
        }
    }
    static JsonObject batch(JsonObject a,Jobs.Context job) throws Exception {
        var selected=Acceptance.select(a);
        if (selected.members().size()!=1) throw new IllegalArgumentException("批次诊断须选一项基准，复测整组请使用 sim_run");
        var one=selected.members().getFirst();
        var baseline=new Input(one.blueprint(),one.profile(),one.plan(),selected.runs());
        var completed=new JsonArray();
        JsonArray cases=a.getAsJsonArray("cases");
        if(cases==null||cases.isEmpty())cases=Json.GSON.toJsonTree(baseline.spec.trials().stream().map(t->obj("trial",t.id())).toList()).getAsJsonArray();
        var remaining=cases.deepCopy();
        if (job!=null) job.unfinished(remaining.deepCopy());
        for(var item:cases) {
            JsonObject request=item.getAsJsonObject();
            if(job!=null)job.checkpoint();
            var alternative=variant(baseline,request,0);
            var report=execute(alternative,a,job,null,obj("mode","batch","baseSpecId",baseline.spec.specId(),"case",request));
            remaining.remove(0);
            if (job!=null) job.unfinished(remaining.deepCopy());
            completed.add(obj("status",report.get("status"),"specId",report.get("specId"),"runId",report.get("runId"),"report",report.get("report")));
        }
        return obj("completed",completed,"baseSpecId",baseline.spec.specId());
    }
    private static Input variant(Input parent,JsonObject request,int at) throws IOException {
        return variant(parent,request,at,null);
    }
    private static Input variant(Input parent,JsonObject request,int at,JsonObject actual) throws IOException {
        var physical=BlueprintIO.read(parent.bp);
        Scenario old=parent.spec;
        var trials=new ArrayList<Scenario.Trial>();
        String selected=str(request,"trial",null);
        var deps=old.dependencies().deepCopy();
        for(var t:old.trials()) {
            if(selected!=null && !t.id().equals(selected))continue;
            if(at < -t.warmup() || at>t.duration())throw new IllegalArgumentException("分支边界超出用例 "+t.id());
            var actions=new ArrayList<>(t.actions());
            var policy=deps.has("inputPolicy")?deps.getAsJsonObject("inputPolicy").getAsJsonObject("trials")
                    .getAsJsonObject(t.id()):null;
            var script=policy==null?null:policy.getAsJsonObject("script");
            if(request.has("inputs"))for(var item:request.getAsJsonArray("inputs")) {
                var change=item.getAsJsonObject();
                String port=require(change,"port");
                if(!Installation.electricalInput(physical.port(port)))throw new IllegalArgumentException("不是输入端口 "+port);
                int gt=change.has("gt")?change.get("gt").getAsInt():at;
                if(gt<at||gt>t.duration())throw new IllegalArgumentException("输入变更超出分支窗口");
                var v=change.getAsJsonPrimitive("value");
                int value=v.isBoolean()?(v.getAsBoolean()?15:0):v.getAsInt();
                if(value<0||value>15)throw new IllegalArgumentException("电平超出 0 到 15");
                JsonElement source=null;
                if(actual!=null && actual.has("driveReadbacks"))for(var event:actual.getAsJsonArray("driveReadbacks")) {
                    var issued=event.getAsJsonObject();
                    if(issued.get("gt").getAsInt()!=gt || !port.equals(str(issued,"requestedPort",str(issued,"port",""))))
                        continue;
                    if(source!=null)throw new IllegalArgumentException("同一边界有多个目标动作 "+port+" "+gt);
                    source=issued.get("source");
                }
                int index=-1;
                for(int i=0;i<actions.size();i++) {
                    var oldAction=actions.get(i);
                    if(!oldAction.kind().equals("drive") || !port.equals(oldAction.port()))continue;
                    boolean same=source==null?oldAction.gt()==gt:source.equals(Json.GSON.toJsonTree(oldAction.source()));
                    if(same) {
                        if(index>=0)throw new IllegalArgumentException("同一边界有多个目标动作 "+port+" "+gt);
                        index=i;
                    }
                }
                var step=new Scenario.Action(gt,"drive",port,obj("value",value),index<0?null:actions.get(index).source());
                if(index>=0)actions.set(index,step);
                else {
                    if(script!=null)insert(script,actions.size(),gt);
                    actions.add(step);
                }
            }
            if(script==null)actions.sort(Comparator.comparingInt(Scenario.Action::gt));
            trials.add(new Scenario.Trial(t.id(),t.warmup(),t.duration(),actions,t.checks()));
        }
        if(trials.isEmpty())throw new IllegalArgumentException("找不到用例 "+selected);
        JsonObject conditions=old.conditions().deepCopy();
        Map<String,Pos> mounts=new TreeMap<>(old.mounts());
        if(request.has("environment")) {
            var env=request.getAsJsonObject("environment");
            for(var iter:env.entrySet()) {
                if(iter.getKey().equals("mount"))mounts.put(Blueprint.MAIN,pos(iter.getValue()));
                else throw new IllegalArgumentException("环境覆盖未适配 "+iter.getKey());
            }
        }
        deps.remove("memberSpecId");
        deps.remove("memberIndex");
        deps.add("diagnostic",obj("baseSpecId",parent.spec.specId(),"at",at,"request",request));
        var plan=new Scenario("",old.name(),old.target(),old.environment(),mounts,conditions,trials,deps).withDependencies(deps);
        return new Input(parent.bp,parent.profile,plan,parent.runs);
    }
    private static void insert(JsonObject script,int index,int gt) {
        var updated=new JsonArray();
        boolean placed=false;
        int now=0;
        for(var e:script.getAsJsonArray("timeline")) {
            var row=e.getAsJsonObject();
            int step=row.has("wait")?row.get("wait").getAsInt():0;
            if(!placed && (gt==now || step>0 && now<gt && gt<now+step)) {
                if(gt>now)updated.add(obj("wait",gt-now));
                updated.add(obj("action",index,"needsOpen",true));
                placed=true;
                if(gt>now) { updated.add(obj("wait",now+step-gt));now+=step;continue; }
            }
            updated.add(row);
            now+=step;
        }
        if(!placed && now==gt) { updated.add(obj("action",index,"needsOpen",true));placed=true; }
        if(!placed)throw new IllegalArgumentException("不能定位分支动作，请指定已记录动作所在的边界");
        script.add("timeline",updated);
    }
    static Path historyPath(JsonObject a) throws IOException {
        String ref=str(a,"report",str(a,"runId",""));
        if(ref.endsWith(".rsev")) {
            Path file=Path.of(ref).toAbsolutePath().normalize();
            if(Files.isRegularFile(file))return file;
        }
        return runDir(a);
    }
    static JsonObject compare(JsonObject a) throws IOException {
        var left=a.deepCopy();
        var right=a.deepCopy();
        left.remove("report");
        right.remove("report");
        left.addProperty("runId",require(a,"parent"));
        right.addProperty("runId",require(a,"child"));
        var parent=historyPath(left);
        var child=historyPath(right);
        if(a.has("at") || a.has("trial")) {
            Integer boundary=a.has("at")?a.get("at").getAsInt():null;
            return TrialArchive.compare(TrialArchive.read(parent),TrialArchive.read(child),str(a,"trial",null),boundary);
        }
        return History.compare(parent,child);
    }
    static JsonObject restore(JsonObject a,Jobs.Context job) throws Exception {
        return replay(a,job,false,true);
    }
    static JsonObject branch(JsonObject a,Jobs.Context job) throws Exception {
        if(!a.has("inputs") || a.getAsJsonArray("inputs").isEmpty())throw new IllegalArgumentException("分支需要替代动作");
        return replay(a,job,true,true);
    }
    private static JsonObject identities(JsonObject raw,String trial,int ordinal) {
        var ids=new JsonObject();
        if(raw.has("injections"))for(var e:raw.getAsJsonArray("injections")) {
            var row=e.getAsJsonObject();
            if(row.has("uuid") && row.has("alias") && trial.equals(str(row,"trial",trial)))
                ids.add(row.get("alias").getAsString(),row.get("uuid"));
        }
        if(raw.has("initialContentsByTrial") && raw.getAsJsonArray("initialContentsByTrial").size()>ordinal) {
            var source=raw.getAsJsonArray("initialContentsByTrial").get(ordinal);
            if(source.isJsonArray())for(var e:source.getAsJsonArray()) {
                var row=e.getAsJsonObject();
                if(row.has("uuid") && row.has("name") && !row.get("name").isJsonNull())
                    ids.add(row.get("name").getAsString(),row.get("uuid"));
            }
        }
        return ids;
    }
    private static JsonObject checkpoint(JsonObject trial,int gt) {
        var history=trial.getAsJsonObject("history");
        if(history!=null && history.has("snapshots"))for(var item:history.getAsJsonArray("snapshots")) {
            var row=item.getAsJsonObject();
            if(row.get("gt").getAsInt()==gt)return row;
        }
        return null;
    }
    private static JsonObject replay(JsonObject request,Jobs.Context job,boolean changed,boolean allowSnapshot) throws Exception {
        var a=request.deepCopy();
        Path origin=historyPath(a);
        Path parent=Files.isDirectory(origin)?origin:origin.getParent();
        int at=a.get("at").getAsInt();
        if(!TrialArchive.exists(origin)) {
            var result=History.show(origin,at,"pre",str(a,"trial",null));
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","HISTORICAL_OBSERVATIONS_ONLY");
            return result;
        }
        var raw=TrialArchive.read(origin);
        var original=TrialArchive.trial(raw,str(a,"trial",null));
        String trial=require(original,"id");
        if(!original.has("samples") || original.getAsJsonArray("samples").asList().stream().map(JsonElement::getAsJsonObject)
                .noneMatch(x->x.get("gt").getAsInt()==at && "pre".equals(str(x,"phase",""))))
            return TrialArchive.show(origin,at,"pre",trial);
        var missing=new JsonArray();
        Path candidate=BlueprintIO.forEvidence(parent);
        if(!Files.isRegularFile(candidate)) missing.add("candidate.rsbp");
        for(String file:List.of("scenario.json","profile.json"))
            if(!Files.isRegularFile(parent.resolve(file)))missing.add(file);
        if(!missing.isEmpty()) {
            var result=TrialArchive.show(origin,at,"pre",trial);
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","FROZEN_INPUT_MISSING");
            result.add("missing",missing);
            return result;
        }
        var plan=Json.read(parent.resolve("scenario.json"),Scenario.class);
        if(!plan.specId().equals(str(raw,"specId","")) || !plan.planId().equals(str(raw,"planId","")))
            throw new IOException("父运行和冻结规格不匹配");
        var receipt=raw.getAsJsonObject("receipt");
        int member=plan.dependencies().has("memberIndex")?plan.dependencies().get("memberIndex").getAsInt():0;
        boolean hasGroup=Files.isRegularFile(parent.resolve("acceptance.json"));
        if(!hasGroup && plan.dependencies().has("memberSpecId")) {
            var result=TrialArchive.show(origin,at,"pre",trial);
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","FROZEN_INPUT_MISSING");
            result.add("missing",Json.GSON.toJsonTree(List.of("acceptance.json")));
            return result;
        }
        var group=hasGroup?Acceptance.readGroup(parent.resolve("scenario.json")):
                Acceptance.single(plan,receipt==null?null:str(receipt,"specRevision",null));
        if(receipt!=null && (receipt.has("member") && receipt.get("member").getAsInt()!=member ||
                receipt.has("role") && !group.members().get(member).role().equals(str(receipt,"role","")) ||
                receipt.has("specRevision") && !Objects.equals(group.revision(),str(receipt,"specRevision",null))))
            throw new IOException("RECEIPT_MISMATCH 冻结规格修订或成员不符");
        var gaps=dev.rsl.history.WorldCopy.gaps(plan);
        if(!gaps.isEmpty()) {
            var result=TrialArchive.show(origin,at,"pre",trial);
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","WORLD_BASELINE_CHANGED");
            result.add("missing",Json.GSON.toJsonTree(gaps));
            return result;
        }
        var runs=a.has("project") && !candidate.startsWith(parent)?path(a,"project").resolve("out/runs"):parent.getParent();
        var src=new Input(candidate,parent.resolve("profile.json"),plan,runs);
        if(!BlueprintIO.read(src.bp).candidateId().equals(str(raw,"candidateId","")))throw new IOException("父运行和候选不匹配");
        var recording=checkpoint(original,at);
        var branch=obj("parentRunId",raw.get("runId"),"baseSpecId",plan.specId(),"at",at,"phase","pre","trial",trial,
                "exploratory",changed,"mode","L1","comparison","PENDING",
                "baseSpecRevision",group.revision(),"baseMember",member,"baseRole",group.members().get(member).role(),
                "identities",identities(raw,trial,raw.getAsJsonArray("trials").asList().indexOf(original)));
        if(receipt!=null && receipt.has("groupRunId"))branch.add("baseGroupRunId",receipt.get("groupRunId"));
        if(original.has("history") && original.getAsJsonObject("history").has("observed"))
            branch.add("observeHistory",original.getAsJsonObject("history").get("observed"));
        if(changed)branch.add("inputs",a.get("inputs"));
        if(allowSnapshot) {
            if(a.has("snapshot"))branch.addProperty("snapshot",path(a,"snapshot").toString());
            else if(recording!=null && recording.has("path"))
                branch.addProperty("snapshot",parent.resolve(require(recording,"path")).normalize().toString());
        }
        var selection=obj("trial",trial);
        if(changed)selection.add("inputs",a.get("inputs"));
        if(a.has("environment"))selection.add("environment",a.get("environment"));
        var target=!changed && !a.has("environment")?src:variant(src,selection,at,original);
        a.addProperty("trial",trial);
        a.add("checkpoints",Json.GSON.toJsonTree(branch.has("snapshot")?List.of(at):List.of()));
        // Restoring a member retains its frozen rule and role, but never reuses the original run's group receipt.
        var selected=target==src?group:Acceptance.single(target.spec,group.revision());
        var result=execute(target,a,job,null,branch,Acceptance.root(a,target.bp),selected,null,target==src?member:0);
        Path report=Path.of(require(result,"report"));
        var current=TrialArchive.read(report.getParent());
        var actual=TrialArchive.trial(current,trial);
        var attempt=checkpoint(actual,at);
        var comparison=TrialArchive.compare(raw,current,trial,changed?at:null);
        boolean match=comparison.get("identical").getAsBoolean();
        boolean restored=attempt!=null && yes(attempt,"applied",false);
        String mode=!match?"L1":restored?"L3":"L2";
        branch.addProperty("mode",mode);
        branch.addProperty("comparison",match?"MATCH":"DIVERGED");
        branch.add("evidence",comparison);
        if(attempt!=null)branch.add("checkpoint",attempt);
        if(!restored)branch.addProperty("reason",attempt!=null?str(attempt,"reason","SNAPSHOT_NOT_APPLIED"):
                recording==null?"SNAPSHOT_NOT_RECORDED":"REPLAY_FROM_BASELINE");
        if(!match)branch.add("firstDifference",comparison.get("firstDifference"));
        if(changed) {
            branch.addProperty("inheritVerdict",false);
            branch.addProperty("prefixVerified",match);
        }
        Json.write(report.resolveSibling("branch.json"),branch);
        var saved=Json.read(report);
        saved.add("branch",branch);
        saved.add("history",TrialArchive.write(report.getParent()));
        Json.write(report,saved);
        result.add("branch",branch);
        result.addProperty("level",mode);
        if(allowSnapshot && restored && !match) {
            var fallback=replay(request,job,changed,false);
            fallback.add("snapshotAttempt",obj("runId",result.get("runId"),"report",result.get("report"),"branch",branch));
            Json.write(Path.of(require(fallback,"report")).resolveSibling("snapshot-attempt.json"),fallback.get("snapshotAttempt"));
            return fallback;
        }
        return result;
    }
}
