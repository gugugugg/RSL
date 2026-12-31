package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.core.*;
import dev.rsl.route.WorkBudget;
import dev.rsl.sim.Judge;
import dev.rsl.history.History;
import dev.rsl.history.TrialArchive;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** One directory per invocation. Archived reports are read without modifying the original files. */
final class Simulations {
    private Simulations() {}
    private record Input(Path bp,Blueprint physical,Path profile,Scenario spec,Path runs) {}
    @FunctionalInterface interface RunReader {
        void accept(Path dir,Blueprint bp,Scenario spec,JsonObject observed,JsonObject verified,JsonObject facts) throws IOException;
    }
    static JsonObject verify(JsonObject request) throws IOException {
        return recoveryResponse(verify(request,null));
    }
    // Keep the sealed assertion verdict intact. A disagreeing replay cannot certify the parent.
    private static JsonObject recoveryResponse(JsonObject report) {
        var branch=report.getAsJsonObject("branch");
        if(branch==null || !branch.has("comparison") || yes(report,"historicalOnly",false))return report;
        String comparison=str(branch,"comparison","");
        boolean diverged=Diagnosis.diverged(report);
        if(report.has("status"))report.add("observationStatus",report.get("status"));
        String recovery=diverged?"FAIL":"MATCH".equals(comparison)?"PASS":"INCONCLUSIVE";
        report.addProperty("recoveryStatus",recovery);
        if(!"PASS".equals(recovery) && "PASS".equals(str(report,"status","")))report.addProperty("status","INCONCLUSIVE");
        return report;
    }
    static JsonObject verify(JsonObject request,RunReader receiver) throws IOException {
        var a=Acceptance.normalized(request);
        if (a.has("spec-from-run") || a.has("group") || a.has("revision"))
            throw new IllegalArgumentException("SELECTOR_CONFLICT 历史重判与新运行必须分开");
        Path dir=runDir(a);
        Path selected=dir.resolve("report.json");
        var archived=Files.isRegularFile(selected)?Json.read(selected):null;
        if (archived!=null && archived.has("members") && archived.has("groupRunId")) {
            var group=Json.read(dir.resolve("acceptance.json"),Acceptance.Group.class);
            try(var scope=Semantics.use(group.semanticRevision())) { return verifyGroup(a,dir,archived,group); }
        }
        if (a.has("bindings")) throw new IllegalArgumentException("ROLE_MISMATCH 单次报告只接受所选蓝图");
        Path bp=a.has("blueprint")?path(a,"blueprint"):BlueprintIO.forEvidence(dir);
        if (!a.has("blueprint") && !Files.isRegularFile(bp) && archived!=null) {
            var id=str(archived,"candidateId",str(archived,"fixtureId",null));
            if (id!=null) bp=Acceptance.candidate(obj("project",Acceptance.root(a,dir).toString()),id);
        }
        Path spec=dir.resolve("scenario.json");
        Scenario frozen;
        if (Files.isRegularFile(spec)) frozen=Json.read(spec,Scenario.class);
        else if (a.has("spec") && !require(a,"spec").matches("[a-zA-Z0-9_-]+") && Json.read(path(a,"spec")).has("trials"))
            frozen=Json.read(path(a,"spec"),Scenario.class);
        else if (a.has("spec")) {
            var original=Acceptance.frozen(a,Acceptance.root(a,bp),bp);
            frozen=original.plan(archived!=null && archived.has("member")?archived.get("member").getAsInt():0);
        } else frozen=Json.read(sidecars(bp).resolve("scenario.json"),Scenario.class);
        String revision=Semantics.revision(frozen.dependencies());
        try(var scope=Semantics.use(Semantics.supported(revision)?revision:Semantics.current())) {
            return verifyMember(a,dir,bp,frozen,archived,receiver);
        }
    }
    private static JsonObject verifyMember(JsonObject a,Path dir,Path bp,Scenario frozen,JsonObject archived,
                                           RunReader receiver) throws IOException {
        Path selected=dir.resolve("report.json");
        if(archived!=null && Semantics.supported(Semantics.revision(frozen.dependencies())))
            requireRevision(archived,"member report");
        if (a.has("spec")) {
            var ref=require(a,"spec");
            if (ref.matches("[a-zA-Z0-9_-]+")) {
                if (!ref.equals(frozen.specId())) throw new IOException("SPEC_ID_MISMATCH "+ref);
            } else {
                var supplied=Json.read(path(a,"spec"));
                if (!frozen.specId().equals(str(supplied,"specId",""))) throw new IOException("SPEC_ID_MISMATCH "+ref);
                if (supplied.has("members") || supplied.has("rule")) {
                    var group=Acceptance.readGroup(path(a,"spec"));
                    int member=archived!=null && archived.has("member")?archived.get("member").getAsInt():0;
                    if (member<0 || member>=group.members().size() || !frozen.sameExecution(group.plan(member)))
                        throw new IOException("MEMBER_PLAN_MISMATCH "+ref);
                } else if (!supplied.has("trials") || !frozen.sameExecution(Json.GSON.fromJson(supplied,Scenario.class)))
                    throw new IOException("FROZEN_SPEC_CHANGED "+ref);
            }
        }
        if (a.has("test")&&!frozen.name().equals(require(a,"test"))&&!frozen.name().endsWith("."+require(a,"test")))
            throw new IllegalArgumentException("报告对应测试为 "+frozen.name());
        var physical=BlueprintIO.read(bp);
        var issues=new ArrayList<>(Semantics.gaps(physical,frozen));
        if(!TrialArchive.hasOriginal(dir))
            issues.add("MISSING_OBSERVATIONS 缺少原始观测，只能回看已有历史");
        else if(!BranchEvidence.verify(dir,archived,frozen))
            issues.add("MISSING_BRANCH_RECORD 缺少可独立核对的分支记录，只能回看已有历史");
        if (!issues.isEmpty()) {
            if(archived==null)throw new IOException("MISSING_REPORT "+selected);
            String key=archived.has("fixtureId")?"fixtureId":"candidateId";
            if (!physical.candidateId().equals(str(archived,key,"")) || !physical.designId().equals(str(archived,"designId",""))
                    || !physical.profileId().equals(str(archived,"profileId","")) || !frozen.specId().equals(str(archived,"specId","")))
                throw new IOException("EVIDENCE_MISMATCH 历史报告、候选或规格不匹配");
            if (archived.has("status")) archived.add("historicalStatus",archived.remove("status"));
            archived.addProperty("status","HISTORICAL");
            archived.addProperty("historicalOnly",true);
            archived.add("warnings",Json.GSON.toJsonTree(issues));
            return archived;
        }
        frozen.requireCompatible(physical);
        JsonObject observed=TrialArchive.readOriginal(dir);
        verifyObserved(dir,frozen,archived,observed);
        var judge=new Judge(physical,frozen,observed);
        if(receiver!=null)judge.collectExplanations();
        JsonObject result=judge.evaluate();
        if(archived!=null) {
            if (ObservationArchive.declared(archived.getAsJsonObject("history")))
                RunIndex.requireFields(dir,archived,result,"checks","diagnostics","uncovered","unexecuted",
                        "measurementOnly","sampleCoverage","assertions","metrics");
            if(result.has("fixtureId") && !archived.has("fixtureId") && archived.has("candidateId"))
                archived.add("fixtureId",archived.remove("candidateId"));
            for(String k:List.of("runId","candidateId","fixtureId","profileId","specId","designId","status"))
                if(!Objects.equals(result.get(k),archived.get(k)))throw new IOException("EVIDENCE_MISMATCH 报告与重新求值不一致 "+k);
            for(String k:List.of("planId","semanticRevision","test","measurementOnly","complete"))
                if((Semantics.isV3() || archived.has(k)) && !Objects.equals(result.get(k),archived.get(k)))
                    throw new IOException("EVIDENCE_MISMATCH 报告与重新求值不一致 "+k);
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
                for(var field:List.of("candidateRevision","worldRevision"))
                    if((Semantics.isV3() || archived.has(field)) && !Objects.equals(result.get(field),archived.get(field)))
                        throw new IOException("RECEIPT_MISMATCH "+field);
            }
            for (var field:List.of("member","role","specRevision","rootJobId","groupRunId","branch","history","trace",
                    "attempt","caseIndex","baseSpecId","level","snapshotAttempt"))
                if (archived.has(field)) result.add(field,archived.get(field));
        }
        if(receiver!=null) {
            if(archived==null)throw new IOException("MISSING_REPORT "+selected);
            receiver.accept(dir,physical,frozen,observed,result,judge.explanations(archived));
        }
        return result;
    }
    private static void verifyObserved(Path dir,Scenario spec,JsonObject report,JsonObject observed) throws IOException {
        if(report!=null && report.has("history"))TrialArchive.validate(observed,report.getAsJsonObject("history"));
        requireRevision(observed,"observations");
        verifyReceipt(dir,spec,report,observed);
    }
    private static void verifyReceipt(Path dir,Scenario spec,JsonObject report,JsonObject observed) throws IOException {
        Path file=dir.resolve("reservation.json");
        boolean modern=Semantics.isV3() || report!=null && report.has("attempt");
        if(!observed.has("receipt")) {
            if(modern || Files.isRegularFile(file))throw new IOException("MISSING_RECEIPT observations.json");
            return;
        }
        if(report==null)throw new IOException("MISSING_REPORT "+dir.resolve("report.json"));
        if(!observed.get("receipt").isJsonObject())throw new IOException("RECEIPT_MISMATCH observations.json");
        var receipt=observed.getAsJsonObject("receipt");
        for(var field:List.of("runId","candidateId","specId","planId"))
            if(!Objects.equals(receipt.get(field),observed.get(field)))throw new IOException("RECEIPT_MISMATCH "+field);
        for(var field:List.of("rootJobId","groupRunId","member","role","specRevision","reservedGt","attempt","caseIndex","baseSpecId"))
            if(!Objects.equals(receipt.get(field),report.get(field)))throw new IOException("RECEIPT_MISMATCH "+field);
        if(receipt.has("parentRunId") && (!report.has("branch") ||
                !receipt.get("parentRunId").equals(report.getAsJsonObject("branch").get("parentRunId"))))
            throw new IOException("RECEIPT_MISMATCH parentRunId");
        if(Files.isRegularFile(file)) {
            var saved=Json.read(file);
            if(!modern && saved!=null && receipt.has("groupRunId") && !saved.has("groupRunId")) {
                // v1.2 exported the embedded group identity but filtered it from the reservation sidecar.
                String run=str(report,"runId","");
                var bundle=BranchEvidence.importManifest(dir,run);
                if(bundle!=null && bundle.has("redactions") && bundle.getAsJsonArray("redactions")
                        .contains(new JsonPrimitive(run+"/reservation.json#groupRunId")))
                    saved.add("groupRunId",receipt.get("groupRunId"));
            }
            if(!receipt.equals(saved))throw new IOException("RECEIPT_MISMATCH reservation.json");
        }
        if(!modern && !receipt.has("allocations"))return;
        for(var field:List.of("allocation","attempt","member","role","reservedGt","planId","allocations"))
            if(!receipt.has(field) || receipt.get(field).isJsonNull())throw new IOException("MISSING_RECEIPT "+field);
        if(!report.has("advancedGt") || !receipt.get("allocations").isJsonArray()
                || !observed.has("tickUsage") || !observed.get("tickUsage").isJsonArray())
            throw new IOException("MISSING_TICK_ACCOUNTING "+dir);
        var meter=dir.resolve("tick-usage.json");
        if(Files.isRegularFile(meter)) {
            var bill=Json.read(meter);
            for(var key:List.of("receipt","trialIndex","tickUsage","advancedGt","maxGt"))
                if(bill==null || !Objects.equals(observed.get(key),bill.get(key)))
                    throw new IOException("RECEIPT_MISMATCH tick-usage.json "+key);
        }
        checkAllocations(spec,receipt,observed);
    }
    private static long receiptNumber(JsonObject record,String key) throws IOException {
        var value=record.get(key);
        if(value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IOException("RECEIPT_MISMATCH "+key);
        try { return value.getAsBigDecimal().longValueExact(); }
        catch(ArithmeticException invalid) { throw new IOException("RECEIPT_MISMATCH "+key,invalid); }
    }
    private static void checkAllocations(Scenario spec,JsonObject receipt,JsonObject observed) throws IOException {
        var rows=receipt.getAsJsonArray("allocations");
        var usage=observed.getAsJsonArray("tickUsage");
        var ids=new HashSet<String>();
        if(rows.size()!=spec.trials().size() || usage.size()!=rows.size())throw new IOException("RECEIPT_MISMATCH allocations");
        long advanced=0;
        for(int i=0;i<rows.size();i++) {
            if(!rows.get(i).isJsonObject() || !usage.get(i).isJsonObject())
                throw new IOException("RECEIPT_MISMATCH allocations/"+i);
            var row=rows.get(i).getAsJsonObject();
            var measured=usage.get(i).getAsJsonObject();
            var trial=spec.trials().get(i);
            long limit=InputPolicy.maxTicks(spec,trial),ticks=receiptNumber(measured,"advancedGt");
            String allocation=str(row,"allocation","");
            if(allocation.isBlank() || !ids.add(allocation) || i==0 && !Objects.equals(row.get("allocation"),receipt.get("allocation")) ||
                    receiptNumber(row,"trialIndex")!=i || !trial.id().equals(str(row,"trial",null)) ||
                    !trial.id().equals(str(measured,"trial",null)) || ticks<0 || ticks>limit || receiptNumber(row,"reservedGt")!=limit)
                throw new IOException("RECEIPT_MISMATCH allocations/"+i);
            advanced=Math.addExact(advanced,ticks);
        }
        long limit=InputPolicy.maxTicks(spec);
        if(advanced!=receiptNumber(observed,"advancedGt") || limit!=receiptNumber(observed,"maxGt") ||
                limit!=receiptNumber(receipt,"reservedGt"))
            throw new IOException("RECEIPT_MISMATCH tick totals");
    }
    private static void requireRevision(JsonObject report,String source) throws IOException {
        if(!Semantics.current().equals(str(report,"semanticRevision",Semantics.V2)))
            throw new IOException("SEMANTIC_REVISION "+source);
    }
    private static JsonObject verifyGroup(JsonObject a,Path dir,JsonObject archived,Acceptance.Group group) throws IOException {
        Acceptance.validate(group);
        requireRevision(archived,"group report");
        if (!archived.has("members") || !archived.get("members").isJsonArray()
                || !group.specId().equals(str(archived,"specId","")) || !group.rule().equals(archived.get("rule"))
                || (Semantics.isV3() || archived.has("revision")) && !Objects.equals(group.revision(),str(archived,"revision",null))
                || group.members().size()!=archived.getAsJsonArray("members").size()) throw new IOException("GROUP_MISMATCH "+dir);
        if (a.has("spec") && !group.specId().equals(str(a,"spec",""))) {
            var ref=require(a,"spec");
            if (ref.matches("[a-zA-Z0-9_-]+") || !group.specId().equals(Acceptance.readGroup(path(a,"spec")).specId()))
                throw new IOException("SPEC_ID_MISMATCH "+dir);
        }
        if (a.has("test")) throw new IllegalArgumentException("SELECTOR_CONFLICT 组重判不得指定单项测试");
        var statuses=new ArrayList<String>();
        var verified=new JsonArray();
        var unavailable=new JsonArray();
        if (!require(archived,"runId").equals(require(archived,"groupRunId"))) throw new IOException("GROUP_ID_MISMATCH");
        var names=new LinkedHashSet<String>();
        for (var item:group.members()) names.add(item.role());
        if (!archived.has("bindings") || !archived.get("bindings").isJsonObject()
                || !names.equals(archived.getAsJsonObject("bindings").keySet())) throw new IOException("ROLE_MISMATCH");
        var bindings=a.has("bindings") || a.has("blueprint")?Acceptance.bind(a,names):Map.<String,Path>of();
        var roles=new TreeMap<String,String>();
        for (int i=0;i<group.members().size();i++) {
            var prior=archived.getAsJsonArray("members").get(i).getAsJsonObject();
            requireRevision(prior,"group member "+i);
            String role=group.members().get(i).role();
            String memberId=require(prior,"runId");
            if(!memberId.matches("[a-zA-Z0-9_-]+"))throw new IOException("INVALID_REFERENCE 组成员号");
            Path member=dir.resolveSibling(memberId);
            if(a.has("project"))EvidenceView.requireOwner(Acceptance.root(a,null),member);
            var plan=Json.read(member.resolve("scenario.json"),Scenario.class);
            if (!plan.specId().equals(group.specId()) || !group.plan(i).sameExecution(plan) ||
                    !Semantics.current().equals(Semantics.revision(plan.dependencies())))
                throw new IOException("MEMBER_PLAN_MISMATCH "+i);
            if (!Objects.equals(archived.get("groupRunId"),prior.get("groupRunId"))
                    || !Objects.equals(archived.get("rootJobId"),prior.get("rootJobId"))
                    || archived.has("attempt") && !Objects.equals(archived.get("attempt"),prior.get("attempt"))
                    || (Semantics.isV3() || prior.has("specRevision")) && !Objects.equals(group.revision(),str(prior,"specRevision",null))
                    || !role.equals(str(prior,"role","")) || !new JsonPrimitive(i).equals(prior.get("member")))
                throw new IOException("GROUP_RUN_MISMATCH "+i);
            var args=obj("report",member.toString(),"project",Acceptance.root(a,dir).toString());
            if (bindings.containsKey(role)) args.addProperty("blueprint",bindings.get(role).toString());
            var single=verify(args);
            requireRevision(single,"verified member "+i);
            if(single.has("branch"))throw new IOException("GROUP_RUN_MISMATCH 分支不能替代原成员 "+i);
            if(yes(single,"historicalOnly",false))
                unavailable.add(obj("member",i,"warnings",single.get("warnings")));
            String id=str(single,"candidateId",str(single,"fixtureId",""));
            if (!roles.computeIfAbsent(role,k->id).equals(id) || !id.equals(str(archived.getAsJsonObject("bindings"),role,"")))
                throw new IOException("ROLE_MISMATCH "+role);
            for (var field:List.of("runId","candidateId","fixtureId","specId","planId","status","rootJobId","groupRunId","member","role"))
                if (!Objects.equals(single.get(field.equals("status") && yes(single,"historicalOnly",false)?
                        "historicalStatus":field),prior.get(field))) throw new IOException("GROUP_MISMATCH "+field);
            for(var field:List.of("test","profileId","designId","specRevision","attempt","candidateRevision","worldRevision"))
                if((Semantics.isV3() || prior.has(field)) && !Objects.equals(single.get(field),prior.get(field)))
                    throw new IOException("GROUP_MISMATCH "+field);
            verified.add(single);
            statuses.add(str(single,"status","MEASURE"));
        }
        var result=archived.deepCopy();
        result.addProperty("report",dir.resolve("report.json").toString());
        result.add("members",verified);
        if(!unavailable.isEmpty()) {
            if(result.has("status"))result.add("historicalStatus",result.remove("status"));
            result.addProperty("status","HISTORICAL");
            result.addProperty("historicalOnly",true);
            result.add("warnings",unavailable);
            return result;
        }
        complete(result,group,statuses);
        if (!Objects.equals(result.get("status"),archived.get("status"))) throw new IOException("GROUP_MISMATCH status");
        return result;
    }
    static JsonObject run(JsonObject a, Jobs.Context job,WorkBudget budget) throws Exception {
        if (a.has("report")) return verify(a);
        var selection=Acceptance.select(a);
        var runner=new TrialRunner(a);
        var group=selection.group();
        boolean grouped=group.members().size()>1 || !group.specId().equals(group.members().getFirst().scenario().specId());
        String groupId=grouped?Json.id("run"):null;
        var reports=new JsonArray();
        var statuses=new ArrayList<String>();
        var pending=new JsonArray();
        var roles=new JsonObject();
        for (var member:selection.members()) {
            roles.addProperty(member.role(),member.physical().candidateId());
            pending.add(obj("member",pending.size(),"test",member.plan().name(),"role",member.role(),"specId",group.specId(),
                    "groupRunId",groupId,"planId",member.plan().planId()));
        }
        var record=obj("runId",groupId,"groupRunId",groupId,"specId",group.specId(),"rule",group.rule(),
                "revision",group.revision(),"bindings",roles,"status","INCOMPLETE","semanticRevision",Semantics.current());
        if (job!=null) {
            job.unfinished(pending.deepCopy());
            record.addProperty("rootJobId",job.jobId());
            record.addProperty("attempt",job.attempt());
        }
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
            var src=new Input(member.blueprint(),member.physical(),member.profile(),member.plan(),selection.runs());
            var report=execute(src,a,job,budget,null,selection.root(),group,groupId,i,runner,null);
            reports.add(report);
            statuses.add(str(report,"status","MEASURE"));
            pending.remove(0);
            if (job!=null) job.unfinished(pending.deepCopy());
            if (grouped && !pending.isEmpty()) Json.write(aggregate.resolve("progress.json"),record);
        }
        if (!grouped) return reports.get(0).getAsJsonObject();
        complete(record,group,statuses);
        record.addProperty("report",aggregate.resolve("report.json").toString());
        publish(aggregate,record);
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
    private static void publish(Path dir,JsonObject report) throws IOException {
        Path staged=dir.resolve("report.json.partial"),target=dir.resolve("report.json");
        try {
            Json.write(staged,report);
            try { Files.move(staged,target,StandardCopyOption.ATOMIC_MOVE); }
            catch(AtomicMoveNotSupportedException ex) { Files.move(staged,target); }
        } catch(IOException | JsonIOException failure) {
            throw new IOException("ENGINE_ARCHIVE_FAILED "+dir.getFileName()+" "+failure,failure);
        }
    }
    private static JsonObject execute(Input src,JsonObject a,Jobs.Context job,WorkBudget budget,JsonObject branch,
                                      Path root,Acceptance.Group group,String groupId,int index,
                                      TrialRunner runner,Recovery recovery) throws Exception {
        if(job==null)job=Jobs.current();
        if(job!=null)job.checkpoint();
        if(budget==null)budget=Design.budget(a,job);
        var physical=src.physical;
        src.spec.requireCompatible(physical);
        String id=Json.id("run");
        Path dir=src.runs.resolve(id).toAbsolutePath().normalize();
        long planned=InputPolicy.maxTicks(src.spec);
        var reservation=obj("reservedGt",planned,"rootJobId",job==null?null:job.jobId(),"runId",id,
                "candidateId",physical.candidateId(),"specId",src.spec.specId(),"groupRunId",groupId,
                "member",index,"role",group.members().get(index).role(),"specRevision",group.revision(),"planId",src.spec.planId());
        reservation.entrySet().removeIf(e->e.getValue().isJsonNull());
        boolean batch=branch!=null && "batch".equals(str(branch,"mode",""));
        if(batch)for(String key:List.of("baseSpecId","caseIndex"))reservation.add(key,branch.get(key));
        if(recovery!=null)reservation.add("parentRunId",branch.get("parentRunId"));
        String mode=recovery!=null?(branch.has("snapshot")?"snapshotReplay":"replay"):batch?"batch":"fresh";
        try(var timing=new RunTiming(dir,mode);
            var account=new TrialRunner.Account(budget,id,job==null?0:job.attempt(),src.spec,reservation)) {
            Files.createDirectories(dir);
            Json.write(dir.resolve("reservation.json"),reservation);
            Files.copy(src.bp,dir.resolve("candidate.rsbp"));
            Files.copy(src.profile,dir.resolve("profile.json"));
            Json.write(dir.resolve("scenario.json"),src.spec);
            Json.write(dir.resolve("acceptance.json"),group);
            var installation=Installation.of(physical,src.spec);
            Json.write(dir.resolve("installation.json"),installation.describe(physical,src.spec));
            var conflict=installation.fixtureConflict(physical);
            if(conflict.isPresent()) {
                var file=dir.resolve("site.json");
                Json.write(file,conflict.get());
                throw new SiteRejection(file,conflict.get());
            }
            if(a.has("debug"))Json.write(dir.resolve("debug.json"),a.getAsJsonObject("debug"));
            if(a.has("checkpoints")) {
                var history=obj("checkpoints",a.getAsJsonArray("checkpoints"));
                if(a.has("trial"))history.add("trial",a.get("trial"));
                if(recovery!=null)
                    for(String k:List.of("parentRunId","baseSpecId","snapshot","identities","exploratory","observeHistory"))
                        if(branch.has(k))history.add(k,branch.get(k));
                Json.write(dir.resolve("history-request.json"),history);
            }
            timing.mark("inputsReady");
            if(job!=null)job.event(obj("event","world_start","runId",id,"test",src.spec.name()));
            var observed=runner.run(dir,dir,src.spec,job,account,reservation,timing,physical);
            long advanced=observed.get("advancedGt").getAsLong();
            timing.measured(advanced);
            timing.bytes("observationBytes",dir.resolve("observations.json"));
            for(String key:List.of("runId","candidateId","specId","planId"))
                if(!Objects.equals(reservation.get(key),observed.get(key)))throw new IOException("RECEIPT_MISMATCH "+key);
            if(!Semantics.current().equals(str(observed,"semanticRevision",Semantics.V2)))
                throw new IOException("SEMANTIC_REVISION observations");
            timing.mark("identityVerified");
            var judge=new Judge(physical,src.spec,observed).collectExplanations();
            var report=judge.evaluate();
            if (!report.has("unverifiedRequirements")) report.add("unverifiedRequirements",new JsonArray());
            timing.mark("judged");
            for(var key:List.of("rootJobId","groupRunId","member","role","specRevision","reservedGt","attempt","baseSpecId","caseIndex"))
                if(reservation.has(key))report.add(key,reservation.get(key));
            report.addProperty("advancedGt",advanced);
            report.add("mapping",src.spec.mapping(physical));
            if(src.spec.dependencies().has("worldBaseline"))
                report.add("worldRevision",src.spec.dependencies().getAsJsonObject("worldBaseline").get("revision"));
            if(physical.metadata().has("revision"))report.add("candidateRevision",physical.metadata().get("revision"));
            if(recovery!=null) {
                recovery.finish(observed,branch,report);
                if(report.has("snapshotAttempt"))Json.write(dir.resolve("snapshot-attempt.json"),report.get("snapshotAttempt"));
                timing.mark("recoveryCompared");
            }
            if(branch!=null) {
                report.add("branch",branch);
                Json.write(dir.resolve("branch.json"),branch);
            }
            timing.mark("compressionStart");
            boolean compact;
            try {
                verifyObserved(dir,src.spec,report,observed);
                if(!BranchEvidence.verify(dir,report,src.spec))throw new IOException("MISSING_BRANCH_RECORD "+id);
                compact=src.spec.trials().size()==1 || dev.rsl.core.TrialArchive.canReconstruct(observed);
                if(compact)TrialArchive.seal(dir,report,runner.original);
                else report.add("history",TrialArchive.write(dir,observed,branch,runner.original));
                timing.mark("compressed");
                timing.bytes("archiveBytes",dir.resolve("history.rsev"));
                RunIndex.create(dir,physical,src.spec,observed,report,judge.explanations());
                timing.mark("indexed");
                if(Files.isRegularFile(dir.resolve("evidence.rsi")))timing.bytes("indexBytes",dir.resolve("evidence.rsi"));
                publish(dir,report);
            } catch(IOException | RuntimeException failure) {
                try {
                    Json.write(dir.resolve("archive-failure.json"),obj("runId",id,"advancedGt",advanced,
                            "code","ENGINE_ARCHIVE_FAILED","reason",failure.toString()));
                } catch(IOException | RuntimeException note) {failure.addSuppressed(note);}
                throw new IOException("ENGINE_ARCHIVE_FAILED "+id+" "+failure,failure);
            }
            if(compact)runner.releaseCopies();
            runner.releaseScratch(src.spec);
            double elapsed=timing.sealed();
            if(job!=null) {
                var retained=obj("report",dir.resolve("report.json").toString(),"elapsedMs",elapsed,
                        "reportVersion",UUID.nameUUIDFromBytes(Json.GSON.toJson(report).getBytes(UTF_8)).toString());
                for(var key:List.of("runId","specId","planId","test","role","member","candidateId","fixtureId","profileId",
                        "groupRunId","status","semanticRevision","attempt","caseIndex","baseSpecId","advancedGt","reservedGt"))
                    if(report.has(key))retained.add(key,report.get(key));
                if(recovery!=null)retained.add("recoveryStatus",branch.get("recoveryStatus"));
                job.retain(retained);
            }
            Acceptance.recordRun(root,id,dir,group);
            report.addProperty("report",dir.resolve("report.json").toString());
            report.addProperty("blueprint",dir.resolve("candidate.rsbp").toString());
            return report;
        }
    }
    static final class SiteRejection extends IOException {
        private final Path file;
        private final Path input;
        private final JsonObject facts;
        private final int trialIndex;
        private final JsonObject usage;
        SiteRejection(Path file,JsonObject facts) {
            this(file,facts,file.getParent(),-1,null);
        }
        SiteRejection(Path file,JsonObject facts,Path input,int trialIndex,JsonObject usage) {
            super(("FIXTURE_OVERLAP".equals(str(facts,"code",""))?"FIXTURE_OVERLAP":"SITE_"+str(facts,"status","UNKNOWN"))+" "+file);
            this.file=file;
            this.input=input;
            this.facts=facts;
            this.trialIndex=trialIndex;
            this.usage=usage;
        }
        JsonObject response() throws IOException {
            var dir=file.getParent();
            var subject=BlueprintIO.read(input.resolve("candidate.rsbp"));
            var spec=Json.read(input.resolve("scenario.json"));
            boolean fixture="FIXTURE_OVERLAP".equals(str(facts,"code",""));
            var result=obj("status","FAIL".equals(str(facts,"status",""))?"ERROR":"INCONCLUSIVE",
                    "code",fixture?"FIXTURE_OVERLAP":"SITE_"+str(facts,"status","UNKNOWN"),"message",getMessage(),
                    "stage","installation","responsibility",fixture?"input":"environment",
                    "stopReason",fixture?"INVALID_STIMULUS":"UNMET_ENVIRONMENT",
                    "basis",file.toString(),"runId",dir.getFileName().toString(),"site",facts,
                    subject.metadata().has("environmentOnly")?"fixtureId":"candidateId",subject.candidateId(),
                    "specId",spec.get("specId"),"planId",spec.get("planId"));
            if(trialIndex>=0) {
                result.addProperty("trialIndex",trialIndex);
                result.add("trial",spec.getAsJsonArray("trials").get(trialIndex).getAsJsonObject().get("id"));
            }
            if(Files.isRegularFile(input.resolve("reservation.json"))) {
                var ticket=Json.read(input.resolve("reservation.json"));
                for(String key:List.of("planId","attempt","member","role","groupRunId","baseSpecId","caseIndex"))
                    if(ticket.has(key))result.add(key,ticket.get(key));
            }
            if(usage!=null)result.add("usage",usage);
            else if(trialIndex>=0)result.addProperty("accountingStatus","PENDING_ACCOUNTING");
            return result;
        }
    }
    static JsonObject batch(JsonObject a,Jobs.Context job) throws Exception {
        long start=System.nanoTime();
        var selected=Acceptance.select(a);
        if(selected.members().size()!=1)throw new IllegalArgumentException("批次诊断须选一项基准，复测整组请使用 sim_run");
        var one=selected.members().getFirst();
        var baseline=new Input(one.blueprint(),one.physical(),one.profile(),one.plan(),selected.runs());
        var runner=new TrialRunner(a);
        var completed=new JsonArray();
        JsonArray cases=a.getAsJsonArray("cases");
        if(cases==null||cases.isEmpty())
            cases=Json.GSON.toJsonTree(baseline.spec.trials().stream().map(t->obj("trial",t.id())).toList()).getAsJsonArray();
        var remaining=new JsonArray();
        for(var item:cases)remaining.add(obj("caseIndex",remaining.size(),"baseSpecId",baseline.spec.specId(),"case",item));
        if(job!=null)job.unfinished(remaining.deepCopy());
        var budget=Design.budget(a,job);
        for(var item:cases) {
            var request=item.getAsJsonObject();
            if(job!=null)job.checkpoint();
            var alternative=variant(baseline,request,0);
            var branch=obj("mode","batch","baseSpecId",baseline.spec.specId(),"caseIndex",completed.size(),"case",request);
            var report=execute(alternative,a,job,budget,branch,selected.root(),Acceptance.single(alternative.spec,null),
                    null,0,runner,null);
            remaining.remove(0);
            if(job!=null)job.unfinished(remaining.deepCopy());
            completed.add(obj("caseIndex",completed.size(),"status",report.get("status"),"specId",report.get("specId"),
                    "runId",report.get("runId"),"report",report.get("report")));
        }
        return obj("completed",completed,"baseSpecId",baseline.spec.specId(),"batchElapsedMs",(System.nanoTime()-start)/1e6);
    }
    private static Input variant(Input parent,JsonObject request,int at) throws IOException {
        return variant(parent,request,at,null);
    }
    private static Input variant(Input parent,JsonObject request,int at,JsonObject actual) throws IOException {
        var physical=parent.physical;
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
        return new Input(parent.bp,parent.physical,parent.profile,plan,parent.runs);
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
        return replay(a,job,false);
    }
    static JsonObject branch(JsonObject a,Jobs.Context job) throws Exception {
        if(!a.has("inputs") || a.getAsJsonArray("inputs").isEmpty())throw new IllegalArgumentException("分支需要替代动作");
        return replay(a,job,true);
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
    private static JsonObject replay(JsonObject request,Jobs.Context job,boolean changed) throws Exception {
        var a=request.deepCopy();
        Path origin=historyPath(a).toRealPath();
        Path parent=Files.isDirectory(origin)?origin:origin.getParent();
        if(a.has("project"))EvidenceView.requireOwner(Acceptance.root(a,null),parent);
        // The standard archive and the run folder select the same original, as in history_show.
        boolean hasOriginal=(origin.equals(parent) || origin.equals(parent.resolve(ObservationArchive.HISTORY)))
                && TrialArchive.hasOriginal(parent);
        if(hasOriginal && origin.equals(parent.resolve("history.rsev")))origin=parent;
        int at=a.get("at").getAsInt();
        if(!TrialArchive.exists(origin)) {
            var result=History.show(origin,at,"pre",str(a,"trial",null));
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","HISTORICAL_OBSERVATIONS_ONLY");
            return result;
        }
        if(!hasOriginal) {
            var result=TrialArchive.show(origin,at,"pre",str(a,"trial",null));
            result.addProperty("status","INCONCLUSIVE");
            result.addProperty("reason","HISTORICAL_OBSERVATIONS_ONLY");
            return result;
        }
        var raw=TrialArchive.readOriginal(parent);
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
        try(var scope=Semantics.use(Semantics.revision(plan.dependencies()))) {
            Path file=parent.resolve("report.json");
            var archived=Files.isRegularFile(file)?Json.read(file):null;
            if(archived!=null) {
                requireRevision(archived,"parent report");
                String subject=archived.has("fixtureId")?"fixtureId":"candidateId";
                for(String name:List.of("runId",subject,"profileId","designId","specId","planId","advancedGt"))
                    if((Semantics.isV3() || archived.has(name)) &&
                            !Objects.equals(archived.get(name),raw.get(name.equals(subject)?"candidateId":name)))
                        throw new IOException("HISTORY_RUN_MISMATCH "+name);
            }
            if(!BranchEvidence.verify(parent,archived,plan))
                return obj("status","INCONCLUSIVE","level","L1","runId",raw.get("runId"),"reason","MISSING_BRANCH_RECORD");
            verifyObserved(parent,plan,archived,raw);
            return replayFrozen(a,job,changed,origin,parent,at,raw,original,trial,candidate,plan);
        }
    }
    private static JsonObject replayFrozen(JsonObject a,Jobs.Context job,boolean changed,Path origin,
                                           Path parent,int at,JsonObject raw,JsonObject original,String trial,
                                           Path candidate,Scenario plan) throws Exception {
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
        var root=Acceptance.root(a,candidate);
        var runs=a.has("project") && (!candidate.startsWith(parent) || !parent.startsWith(root.toRealPath()))?
                root.resolve("out/runs"):parent.getParent();
        var src=new Input(candidate,BlueprintIO.read(candidate),parent.resolve("profile.json"),plan,runs);
        if(!src.physical.candidateId().equals(str(raw,"candidateId","")))throw new IOException("父运行和候选不匹配");
        var recording=checkpoint(original,at);
        var branch=obj("parentRunId",raw.get("runId"),"baseSpecId",plan.specId(),"at",at,"phase","pre","trial",trial,
                "exploratory",changed,"mode","L1","comparison","PENDING",
                "baseSpecRevision",group.revision(),"baseMember",member,"baseRole",group.members().get(member).role(),
                "identities",identities(raw,trial,raw.getAsJsonArray("trials").asList().indexOf(original)));
        if(receipt!=null && receipt.has("groupRunId"))branch.add("baseGroupRunId",receipt.get("groupRunId"));
        if(original.has("history") && original.getAsJsonObject("history").has("observed"))
            branch.add("observeHistory",original.getAsJsonObject("history").get("observed"));
        if(changed)branch.add("inputs",a.get("inputs"));
        if(a.has("snapshot"))branch.addProperty("snapshot",path(a,"snapshot").toString());
        else if(recording!=null && recording.has("path")) {
            var relative=Path.of(require(recording,"path"));
            var image=parent.resolve(relative).normalize();
            if(relative.isAbsolute() || !image.startsWith(parent) || Files.exists(image) && !image.toRealPath().startsWith(parent))
                throw new IOException("SNAPSHOT_OUTSIDE_RUN "+relative);
            branch.addProperty("snapshot",image.toString());
        }
        var selection=obj("trial",trial);
        if(changed)selection.add("inputs",a.get("inputs"));
        if(a.has("environment"))selection.add("environment",a.get("environment"));
        var target=!changed && !a.has("environment")?src:variant(src,selection,at,original);
        a.addProperty("trial",trial);
        a.add("checkpoints",Json.GSON.toJsonTree(branch.has("snapshot")?List.of(at):List.of()));
        // Restoring a member retains its frozen rule and role, but never reuses the original run's group receipt.
        var selected=target==src?group:Acceptance.single(target.spec,group.revision());
        var runner=new TrialRunner(a);
        var budget=Design.budget(a,job);
        JsonObject failed=null;
        for(;;) {
            var attempt=branch.deepCopy();
            var recovery=new Recovery(raw,trial,at,changed,recording,failed);
            var result=execute(target,a,job,budget,attempt,root,selected,
                    null,target==src?member:0,runner,recovery);
            if(!"L3".equals(str(attempt,"attemptedLevel","")) || !"DIVERGED".equals(str(attempt,"comparison","")))
                return recoveryResponse(result);
            failed=obj("runId",result.get("runId"),"report",result.get("report"),"branch",attempt);
            branch.remove("snapshot");
            a.add("checkpoints",new JsonArray());
        }
    }

    private record Recovery(JsonObject parent,String trial,int at,boolean changed,JsonObject recording,JsonObject failed) {
        void finish(JsonObject current,JsonObject branch,JsonObject report) throws IOException {
            var actual=TrialArchive.trial(current,trial);
            var attempt=checkpoint(actual,at);
            var comparison=TrialArchive.compare(parent,current,trial,changed?at:null);
            boolean match=comparison.get("identical").getAsBoolean();
            boolean restored=branch.has("snapshot") && attempt!=null && yes(attempt,"applied",false);
            String mode=!match?"L1":restored?"L3":"L2";
            branch.addProperty("mode",mode);
            branch.addProperty("attemptedLevel",restored?"L3":"L2");
            branch.addProperty("recoveryStatus",match?"PASS":"FAIL");
            branch.addProperty("comparison",match?"MATCH":"DIVERGED");
            branch.add("evidence",comparison);
            if(attempt!=null)branch.add("checkpoint",attempt);
            if(!restored)branch.addProperty("reason",attempt!=null?str(attempt,"reason","SNAPSHOT_NOT_APPLIED"):
                    recording==null?"SNAPSHOT_NOT_RECORDED":"REPLAY_FROM_BASELINE");
            if(!match)branch.add("firstDifference",comparison.get("firstDifference"));
            if(changed || !match)branch.addProperty("inheritVerdict",false);
            if(changed)branch.addProperty("prefixVerified",match);
            if(failed!=null)report.add("snapshotAttempt",failed);
            report.addProperty("level",mode);
        }
    }
}
