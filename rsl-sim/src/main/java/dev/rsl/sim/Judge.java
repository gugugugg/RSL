package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.*;
import dev.rsl.core.ValueProgram.Tag;
import dev.rsl.farm.TrialReview;
import java.math.BigInteger;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Offline verification from observed port levels, not actions requested by the program. */
public final class Judge {
    public enum Status { PASS, INCONCLUSIVE, FAIL, ERROR;
        Status merge(Status s) { return ordinal() >= s.ordinal() ? this : s; }
    }
    private static final class Gap extends RuntimeException { Gap(String msg) { super(msg); } }
    private final Blueprint bp;
    private final Scenario spec;
    private final JsonObject raw;
    private final boolean extended;
    private SourceIndex index;
    private JsonObject trialData;
    private PowerTrace trace;
    private final JsonArray diagnostics=new JsonArray(), checks=new JsonArray();
    private final JsonArray teardownResults=new JsonArray();
    private final Map<String,Integer> signals=new TreeMap<>();
    private final Map<String,Map<String,Integer>> levels=new TreeMap<>();
    private final Map<String,Status> byPort=new TreeMap<>();
    private final List<JsonObject> events=new ArrayList<>();
    private final JsonArray metrics=new JsonArray();
    private final JsonArray transport=new JsonArray();
    private JudgmentFacts evidence;
    private JsonObject assessed;
    private final InputAudit.Findings findings=new InputAudit.Findings() {
        public void record(Status status,String code,String message) { Judge.this.record(status,code,message); }
        public void injection(Status status,String code,String message,Action action,JsonObject reading,int index) {
            var diagnostic=Judge.this.record(status,code,message);
            if(evidence!=null)evidence.injection(diagnostic,action,reading,index);
        }
    };
    private final Map<Probe,JsonObject> spatial=new HashMap<>();
    private record Probe(String trial,int gt,String phase,String part,Pos pos) {
        static Probe key(String trial,int gt,String phase,JsonObject obj) {
            return new Probe(trial,gt,phase,str(obj,"part"),Json.GSON.fromJson(obj.get("pos"),Pos.class));
        }
    }
    private boolean eventCoverage;
    private Integer heldViolation;
    private int lastEvent;
    private final Map<String,Object> inputs=new LinkedHashMap<>();
    private final Map<String,Integer> edgeTimes=new LinkedHashMap<>();
    private final Set<String> seen=new LinkedHashSet<>();
    private String trial;
    private Status overall=Status.PASS;
    private Status prerequisite=Status.PASS;
    private final JsonArray unexecuted=new JsonArray(), uncovered=new JsonArray(), completeness=new JsonArray();
    private final Map<String,JsonArray> coverageHistory=new LinkedHashMap<>();
    private int assertionCount;
    private JsonObject edge;
    private ActionValues actionValues;
    private Gap queryGap;
    private final JsonArray unapplied=new JsonArray();
    private final Map<Tag,JsonObject> edgeQueries=new IdentityHashMap<>();
    private boolean failedPrerequisite;
    private ReadTrace legacyCapture;
    private final ValueProgram expressions=new ValueProgram() {
        @Override protected Object observation(JsonObject e,int t,String phase) {
            String op=str(e,"op");
            try { return switch(op) {
                case "slot" -> {
                    int slot=n(e,"slot");
                    if (queryGap==null && actionValues.gap(slot)!=null) queryGap=new Gap(actionValues.gap(slot));
                    try { yield actionValues.value(slot); }
                    catch(ActionValues.Missing missing) { throw new Gap(missing.getMessage()); }
                }
                case "value" -> observed(e,t,phase);
                case "held","history","lastChange" -> SignalHistory.query(e,t,phase,(tick,when)->{
                    if (tick>t || tick==t && phase.equals("pre") && when.equals("post"))
                        throw new Gap("窗口超出已采样区间");
                    return observed(e,tick,when);
                },tick->heldViolation=tick);
                case "blockAt","stateAt","quantity","entityCount" -> spatial(e,t,phase);
                case "ordered" -> ordered(e,t,phase);
                case "firstRise","firstFall" -> first(e,t,phase);
                default -> throw new IllegalArgumentException("OBSERVATION "+str(e,"op"));
            }; } catch (Gap gap) {
                if (!Set.of("firstRise","firstFall","history","lastChange").contains(op)) throw gap;
                if (queryGap==null) queryGap=gap;
                return SignalHistory.missing(gap.getMessage());
            }
        }

        @Override protected Object operate(String op,Object x,Object y) {
            if (queryGap!=null && (x instanceof Tag && Numbers.isTime(y) || y instanceof Tag && Numbers.isTime(x)))
                throw queryGap;
            if (x instanceof Tag query && edgeQueries.containsKey(query) && Numbers.isTime(y))
                return edgeComparison(edgeQueries.get(query),op,y,false);
            if (y instanceof Tag query && edgeQueries.containsKey(query) && Numbers.isTime(x))
                return edgeComparison(edgeQueries.get(query),op,x,true);
            return super.operate(op,x,y);
        }
    };

    public Judge(Blueprint bp,Scenario spec,JsonObject raw) {
        this.bp=bp;this.spec=spec;this.raw=raw;
        extended=bp.metadata().has("traceData") || bp.metadata().has("obligations") ||
                spec.dependencies().has("obligations") || spec.dependencies().has("contractFormat");
    }

    public static JsonObject verify(Path candidate,Path spec,Path folder) throws IOException {
        var judge=new Judge(BlueprintIO.read(candidate),Json.read(spec,Scenario.class),
                ObservationArchive.readOriginal(folder));
        var report=judge.evaluate();
        var source=ObservationArchive.originalFile(folder);
        var file=source.resolveSibling("report.json");
        if(source.endsWith(ObservationArchive.HISTORY)) {
            report.addProperty("trace",ObservationArchive.HISTORY);
            report.add("history",Json.read(file).get("history"));
        } else if(!Files.exists(file))Json.write(file,report);
        return report;
    }
    private JsonObject record(Status s,String code,String message) {
        overall=overall.merge(s);
        prerequisite=prerequisite.merge(s);
        var row=obj("trial",trial,"code",code,"message",message);
        if(spec.timingSemantics())row.addProperty("status",s.name());
        diagnostics.add(row);
        return row;
    }
    private static void classify(JsonObject diagnostic) {
        String code=str(diagnostic,"code");
        String stage="evaluation", responsibility="candidate", basis="checks";
        switch (code) {
            case "TEST_INPUT","TEST_EVALUATION" -> { responsibility="test"; basis="scenario.json"; }
            case "DRIVE_MISMATCH","DRIVE_READBACK","DRIVE_REQUEST" -> {
                stage="stimulation"; responsibility="input"; basis="observations.json#trials/driveReadbacks, samples";
            }
            case "INPUT_BACKFEED","INPUT_CAUSE_UNKNOWN" -> {
                stage="stimulation";
                responsibility=code.equals("INPUT_BACKFEED")?"candidate":"evidence";
                basis="observations.json#trials/driveReadbacks, samples, events";
            }
            case "INJECTION_COUNT","INJECTION_READBACK" -> {
                stage="stimulation"; responsibility="input"; basis="observations.json#injections";
            }
            case "INPUT_NOT_EFFECTIVE" -> {
                stage="stimulation"; responsibility="input"; basis="observations.json#trials/events, feedback";
            }
            case "FEEDBACK_TIMING","TICK_USAGE" -> {
                stage="execution"; responsibility="runner"; basis="observations.json#trials";
            }
            case "TRIAL_COUNT","TRIAL_ID","MISSING_DATA","DUPLICATE_PROBE","MISSING_INPUT","EVIDENCE_CONTRADICTION",
                    "MISSING_READBACK","MISSING_FEEDBACK","MISSING_TICK_USAGE","DRIVE_COUNT" -> {
                stage="observation"; responsibility="evidence"; basis="observations.json";
            }
            default -> {
                if (code.startsWith("SITE_")) {
                    stage="installation"; responsibility="environment"; basis="observations.json#site";
                } else if (diagnostic.has("port")) {
                    basis=diagnostic.has("event")?"observations.json#trials/samples, events":"observations.json#trials/samples";
                }
            }
        }
        if(!diagnostic.has("stage"))diagnostic.addProperty("stage",stage);
        if(!diagnostic.has("responsibility"))diagnostic.addProperty("responsibility",responsibility);
        if(!diagnostic.has("basis"))diagnostic.addProperty("basis",basis);
    }
    private static String str(JsonObject o,String key) { return o.get(key).getAsString(); }
    private static int n(JsonObject o,String key) { return o.get(key).getAsInt(); }
    private void identity(String key,String expected) {
        if(!raw.has(key)||!str(raw,key).equals(expected))
            throw new IllegalArgumentException("Mismatched "+key+" in observations");
    }
    /** Enable before evaluate(). Derived explanations are independent of the sealed report. */
    public Judge collectExplanations() {
        evidence=new JudgmentFacts(bp,spec,(id,gt,phase,part,pos)->spatial.get(new Probe(id,gt,phase,part,pos)));
        return this;
    }
    public JsonObject evaluate() {
        var result=evaluate(spec);
        if(evidence!=null)assessed=result;
        return result;
    }
    public JsonObject explanations() { return explanations(assessed); }
    public JsonObject explanations(JsonObject archivedReport) {
        if(assessed==null)throw new IllegalStateException("先打开解释采集并完成判定");
        return evidence.explain(assessed,archivedReport,diagnostics,metrics);
    }

    /** Only return demonstrable violations. The recorded plan stays attached to its observations. */
    public static JsonArray counterexamples(Blueprint candidate,Scenario original,Scenario recorded,JsonObject trace) {
        var failures=new JsonArray();
        if(!original.sameStimulus(recorded) || !trace.has("planId")) return failures;
        recorded.requireCompatible(candidate);
        original.requireCompatible(candidate);
        var trials=new ArrayList<Trial>();
        for(int i=0;i<original.trials().size();i++) {
            var goal=original.trials().get(i);
            // Audit requests at their recorded source positions, while evaluating only the original predicates.
            trials.add(new Trial(goal.id(),goal.warmup(),goal.duration(),recorded.trials().get(i).actions(),goal.checks()));
        }
        var target=new Scenario(original.specId(),original.name(),original.target(),original.environment(),
                original.mounts(),original.conditions(),trials,original.dependencies());
        var review=new Judge(candidate,target,trace).evaluate(recorded);
        if ("ERROR".equals(TimingTrace.text(review,"status"))) return failures;
        for (var item:review.getAsJsonArray("diagnostics")) {
            var fault=item.getAsJsonObject();
            if ("FAIL".equals(TimingTrace.text(fault,"status")) && "candidate".equals(TimingTrace.text(fault,"responsibility")))
                failures.add(fault);
        }
        return failures;
    }
    private JsonObject evaluate(Scenario recorded) {
        spec.requireCompatible(bp);
        String revision=Semantics.revision(spec.dependencies());
        if(raw.has("semanticRevision") || Semantics.isV4(revision))identity("semanticRevision",revision);
        identity("candidateId",bp.candidateId());
        identity("designId",bp.designId());
        identity("profileId",bp.profileId());
        identity("specId",recorded.specId());
        if(raw.has("planId"))identity("planId",recorded.planId());
        if(raw.has("site")) {
            String result=dev.rsl.core.SiteCase.verdict(bp,spec,raw);
            if(!result.equals("PASS"))record(result.equals("FAIL")?Status.ERROR:Status.INCONCLUSIVE,
                    "SITE_"+result,"场地条件未全部证实");
        }
        if(raw.has("spatialSamples"))for(var row:raw.getAsJsonArray("spatialSamples")) {
            var probe=row.getAsJsonObject();
            var key=Probe.key(str(probe,"trial"),n(probe,"gt"),str(probe,"phase"),probe);
            if(spatial.put(key,probe)!=null)record(Status.ERROR,"DUPLICATE_PROBE",key.toString());
        }
        var trials=raw.getAsJsonArray("trials");
        boolean modern=spec.timingSemantics();
        var obligations=spec.obligations(bp);
        LogicWorldEvidence logicWorld=null;
        try {
            logicWorld=LogicWorldEvidence.inspect(bp,spec,raw,obligations);
        } catch(TimingTrace.Gap gap) { record(Status.INCONCLUSIVE,"MISSING_DATA",gap.getMessage()); }
          catch(TimingTrace.Contradiction bad) { record(Status.ERROR,"EVIDENCE_CONTRADICTION",bad.getMessage()); }
        var timing=modern?new TimingReview(bp,spec,raw,obligations):null;
        var siteStatus=prerequisite;
        var completed=new HashSet<String>();
        var ineffective=new HashSet<String>();
        if(trials==null||trials.size()!=spec.trials().size())record(Status.INCONCLUSIVE,"TRIAL_COUNT","用例记录不完整");
        // Missing a middle row cannot change the identity of later trials.
        // Preserve the positional reader for archives predating this protocol.
        var trialRows=new LinkedHashMap<String,JsonObject>();
        if(modern && trials!=null) {
            var required=new HashSet<String>();
            for(var expected:spec.trials())required.add(expected.id());
            for(var item:trials) {
                var row=item.getAsJsonObject();
                trial=TimingTrace.text(row,"id");
                if(!required.contains(trial))record(Status.ERROR,"TRIAL_ID","用例不在冻结试验中 "+trial);
                else if(trialRows.containsKey(trial)) {
                    trialRows.put(trial,null);
                    record(Status.ERROR,"TRIAL_ID","用例记录重复 "+trial);
                } else trialRows.put(trial,row);
            }
        }
        for(int i=0;trials!=null&&i<spec.trials().size()&&(modern||i<trials.size());i++) {
            Trial plan=spec.trials().get(i);
            trial=plan.id();
            prerequisite=siteStatus;
            var actual=modern?trialRows.get(trial):trials.get(i).getAsJsonObject();
            if(actual==null)continue;
            if(!str(actual,"id").equals(trial)) {record(Status.ERROR,"TRIAL_ID",trial);continue;}
            var selected=dev.rsl.core.TrialArchive.observationsFor(raw,trial);
            var problem=InstallationEvidence.trialIssue(bp,raw,selected);
            if(problem!=null) {
                var diagnostic=record(Status.ERROR,problem,"独立试次的安装或档案读回不一致 "+trial);
                diagnostic.addProperty("stage","installation");
                diagnostic.addProperty("responsibility","evidence");
                diagnostic.addProperty("basis","observations.json#isolation");
                continue;
            }
            if(Semantics.isV3(revision) && actual.has("history")) {
                var history=actual.getAsJsonObject("history");
                if((history.has("semanticRevision") || Semantics.isV4(revision)) && !revision.equals(Semantics.revision(history)))
                    throw new IllegalArgumentException("SEMANTIC_REVISION trial history "+trial);
                var observed=LogisticsWait.transport(history);
                observed.addProperty("trial",trial);
                transport.add(observed);
            }
            try {
                plan=InputAudit.resolve(bp,spec,plan,actual,selected,this::record);
                if (plan==null) continue;
                prepare(plan,actual);
                if(!modern) {
                    for(int j=0;j<plan.checks().size();j++)legacy(plan.checks().get(j),i,j);
                    continue;
                }
                skipped(spec.trials().get(i),actual,Set.of("DEPENDENCY_GAP"));
                if(prerequisite!=Status.PASS)continue;
                completed.add(trial);
                var reader=new TrialChecks(bp,plan,raw,actual,actionValues,eventCoverage);
                completeness.add(reader.completeness());
                for(int j=0;j<plan.checks().size();j++) {
                    var c=plan.checks().get(j);
                    if(TrialReview.handles(c))continue;
                    var status=observed(reader,c,i,j);
                    if(c.expression().has("inputEffect") && c.expression().get("inputEffect").getAsBoolean()
                            && status!=Status.PASS)ineffective.add(trial);
                }
                var review=TrialReview.evaluate(bp,spec,plan,actual,raw,reader.timeline());
                if(evidence!=null)evidence.grouped(i,plan,review,checks.size(),metrics.size());
                mergeReview(review);
                if(ineffective.contains(trial)) {
                    skipped(spec.trials().get(i),actual,Set.of("INPUT_NOT_EFFECTIVE","MISSING_INPUT_EFFECT"));
                    continue;
                }
                coverage(spec.trials().get(i),plan,actual);
                timing.observe(plan,actual);
            } catch(Gap | TimingTrace.Gap gap) { record(Status.INCONCLUSIVE,"MISSING_DATA",gap.getMessage()); }
              catch(TimingTrace.Contradiction bad) { record(Status.ERROR,"EVIDENCE_CONTRADICTION",bad.getMessage()); }
        }
        boolean metricOnly=spec.trials().stream().flatMap(t->t.checks().stream()).allMatch(c->c.mode().equals("report"))
                && (!modern || !TimingReview.required(spec));
        var coverageTotals=CoveragePath.totals(coverageHistory);
        if(modern) {
            unexecuted.addAll(unapplied);
            for(var expected:spec.trials())if(!completed.contains(expected.id()))
                unexecuted.add(obj("trial",expected.id(),"reason",
                        trialRows.containsKey(expected.id())?"PREREQUISITE_NOT_VERIFIED":"MISSING_TRIAL",
                        "requiredChecks",expected.checks().size()));
            timing.finish();
            diagnostics.addAll(timing.diagnostics);
            uncovered.addAll(timing.uncovered);
            var measured=new JsonArray();
            if(trials!=null)for(var item:trials)
                if(completed.contains(TimingTrace.text(item.getAsJsonObject(),"id"))
                        && !ineffective.contains(TimingTrace.text(item.getAsJsonObject(),"id")))measured.add(item);
            var valid=new JsonObject();
            valid.add("trials",measured);
            if(raw.has("injections"))valid.add("injections",raw.get("injections"));
            var protocol=ProtocolReview.evaluate(bp,spec,valid,obligations);
            if(logicWorld!=null)try {
                if(!logicWorld.finish(protocol))record(Status.FAIL,"LOGIC_WORLD_STATE","结束时的实物存储与采样输入不符");
            } catch(TimingTrace.Gap gap) { record(Status.INCONCLUSIVE,"MISSING_DATA",gap.getMessage()); }
              catch(TimingTrace.Contradiction bad) { record(Status.ERROR,"EVIDENCE_CONTRADICTION",bad.getMessage()); }
            mergeReview(protocol);
            for(var group:coverageTotals)if(!group.getAsJsonObject().get("met").getAsBoolean())uncovered.add(group);
            if(!uncovered.isEmpty() || !unexecuted.isEmpty())overall=overall.merge(Status.INCONCLUSIVE);
        }
        InstallationEvidence.resolve(bp,spec,raw,obligations);
        if(modern)SceneAudit.connections(bp,spec,raw,obligations);
        var unresolved=new JsonArray();
        for (var item:obligations) {
            var check=item.getAsJsonObject();
            if (check.has("status") && str(check,"status").equals("PASS")) continue;
            if(modern && "keepExisting".equals(TimingTrace.text(check,"operation"))) {
                var status=TimingTrace.text(check,"status").equals("ERROR")?Status.ERROR:Status.INCONCLUSIVE;
                diagnostics.add(obj("code","KEEP_EXISTING_"+status,"status",status,"stage","installation",
                        "responsibility",status==Status.ERROR?"environment":"evidence","basis","observations.json#keepExisting",
                        "partId",check.get("part"),"pos",check.get("pos"),"slot",check.get("slot"),"source",check.get("source")));
                overall=overall.merge(status);
            }
            if(modern && Set.of("FAIL","ERROR").contains(TimingTrace.text(check,"status"))) {
                overall=overall.merge(Status.valueOf(str(check,"status")));
                continue;
            }
            unresolved.add(check);
        }
        if (!bp.metadata().has("obligations") && bp.metadata().has("pendingChecks")) for (var item:bp.metadata().getAsJsonArray("pendingChecks")) {
            var check=item.getAsJsonObject();
            if ("latency".equals(str(check,"operation"))) unresolved.add(check);
        }
        Status tested=overall;
        if (!unresolved.isEmpty() && !metricOnly) overall=overall.merge(Status.INCONCLUSIVE);
        if (extended) diagnostics.forEach(row->classify(row.getAsJsonObject()));
        var result=obj("schema",1,
            "measurementOnly",metricOnly,"specId",spec.specId(),"profileId",bp.profileId(),
            "candidateId",bp.candidateId(),"designId",bp.designId(),"runId",str(raw,"runId"),
            "test",spec.name(),"runs",spec.trials().size(),"environment",obj("name",spec.environment(),
                "mounts",spec.mounts(),"conditions",spec.conditions(),"assumptions",List.of()),
            "assertions",assertionCount,"ports",byPort,"observedEdges",edgeTimes,
            "inputs",inputs,"checks",checks,"diagnostics",diagnostics,"trace","observations.json");
        if (!metricOnly || overall != Status.PASS) result.addProperty("status", overall.name());
        result.addProperty("semanticRevision",revision);
        if(logicWorld!=null)result.add("logicWorld",logicWorld.summary());
        if(!transport.isEmpty())result.add("transport",transport);
        if (extended) result.add("obligations",obligations);
        if(modern) {
            if(raw.has("initialStateChanges"))result.add("initialStateChanges",raw.get("initialStateChanges"));
            result.addProperty("timingSemantics",1);
            result.add("sampleCoverage",completeness);
            result.add("unexecuted",unexecuted);
            if(!teardownResults.isEmpty())result.add("teardown",teardownResults);
            result.add("uncovered",uncovered);
            result.addProperty("complete",unexecuted.isEmpty());
            if(!timing.protocols.isEmpty())result.add("protocols",timing.protocols);
            var truthCoverage=TruthCoverage.read(bp,spec,raw,result);
            if(truthCoverage!=null)result.add("truthCoverage",truthCoverage);
            if(!coverageHistory.isEmpty()) {
                result.add("coverage",Json.GSON.toJsonTree(coverageHistory));
                result.add("coverageTotals",coverageTotals);
            }
        }
        if (!unresolved.isEmpty()) {
            if (!metricOnly) result.addProperty("assertionStatus",tested.name());
            result.add("unverifiedRequirements",unresolved);
            result.add("warnings",Json.GSON.toJsonTree(List.of("有 "+unresolved.size()+
                    (extended?" 项独立硬条件待核验，测试体的断言结果只覆盖已执行的检查":
                            " 项独立延时约束尚未验算，测试体的断言结果只覆盖已执行的检查"))));
        }
        if(!metrics.isEmpty())result.add("metrics",metrics);
        if(!unapplied.isEmpty())result.add("unappliedActions",unapplied);
        if(raw.has("profileCheck"))result.add("profileCheck",raw.get("profileCheck"));
        if(raw.has("planId"))result.add("planId",raw.get("planId"));
        if(raw.has("site")) {
            var site=raw.getAsJsonObject("site");
            var environment=result.getAsJsonObject("environment");
            environment.add("site",site);
            if(site.has("assumptions"))environment.add("assumptions",site.get("assumptions"));
        }
        if(bp.metadata().has("environmentOnly")) {
            result.remove("candidateId");
            result.addProperty("fixtureId",bp.candidateId());
        }
        return result;
    }

    private Status observed(TrialChecks reader,Check check,int trialIndex,int executionIndex) {
        var capture=evidence==null?null:new ReadTrace();
        var result=reader.evaluate(check,capture);
        if(evidence!=null)evidence.bind(trialIndex,executionIndex,check,capture,result.detail(),result.diagnostic(),
                check.mode().equals("report")?metrics.size():checks.size());
        if(check.mode().equals("report"))metrics.add(result.detail());
        else {
            assertionCount++;
            checks.add(result.detail());
            for(String port:result.ports())byPort.merge(port,result.status(),Status::merge);
        }
        overall=overall.merge(result.status());
        edge=result.edge();
        if(edge!=null && edge.has("gt"))edgeTimes.put(trial+"/"+str(edge,"port")+"/"+str(edge,"kind"),n(edge,"gt"));
        var diag=result.diagnostic();
        if(diag==null)return result.status();
        if(edge!=null && edge.has("gt") && diag.has("observedGt")) {
            int gt=n(edge,"gt");
            String stage=TimingTrace.text(result.detail(),"stage");
            if(!edge.has("contacts"))locate(diag,str(edge,"port"),gt,stage);
            else {
                var contacts=edge.getAsJsonArray("contacts");
                diag.add("contacts",contacts);
                if(contacts.size()==1)locate(diag,contacts.get(0).getAsString(),gt,stage);
                else diag.addProperty("upstreamStatus","AMBIGUOUS");
            }
        }
        diagnostics.add(diag);
        return result.status();
    }

    private void mergeReview(JsonObject review) {
        if(review.has("status"))overall=overall.merge(Status.valueOf(str(review,"status")));
        for(var element:TimingTrace.rows(review,"checks")) {
            var row=element.getAsJsonObject();
            checks.add(row);
            assertionCount++;
            if(row.has("status") && Set.of("INCONCLUSIVE","FAIL","ERROR").contains(str(row,"status")))
                overall=overall.merge(Status.valueOf(str(row,"status")));
        }
        metrics.addAll(TimingTrace.rows(review,"metrics"));
        diagnostics.addAll(TimingTrace.rows(review,"diagnostics"));
        unexecuted.addAll(TimingTrace.rows(review,"unexecuted"));
        uncovered.addAll(TimingTrace.rows(review,"uncovered"));
    }

    private void skipped(Trial frozen,JsonObject actual,Set<String> reasons) {
        for(var item:TimingTrace.rows(actual,"skipped")) {
            var row=item.getAsJsonObject();
            if(!reasons.contains(TimingTrace.text(row,"reason")))continue;
            var gap=row.deepCopy();
            gap.addProperty("trial",trial);
            if(row.has("check"))gap.add("source",Json.GSON.toJsonTree(frozen.checks().get(n(row,"check")).source()));
            else if(row.has("action")) {
                var action=frozen.actions().get(n(row,"action"));
                gap.add("source",Json.GSON.toJsonTree(action.source()));
                gap.addProperty("kind",action.kind());
                gap.addProperty("port",action.port());
            }
            unexecuted.add(gap);
        }
    }

    private void coverage(Trial frozen,Trial plan,JsonObject actual) {
        for(var item:CoveragePath.read(spec,bp,frozen,plan,actual)) {
            var binding=item.getAsJsonObject();
            String tag=str(binding,"tag");
            coverageHistory.computeIfAbsent(tag,k->new JsonArray()).add(binding);
            switch(str(binding,"status")) {
                case "TRIGGERED","UNCOVERED" -> {}
                case "INCONCLUSIVE" -> record(Status.INCONCLUSIVE,"MISSING_DATA","缺少未覆盖记录 "+tag);
                default -> unexecuted.add(binding);
            }
        }
    }

    private List<Action> replay(Trial plan,JsonObject actual) {
        var issued=new ArrayList<Action>();
        actionValues=new ActionValues(bp);
        actionValues.history(actual.getAsJsonObject("history"));
        Boolean loadedSetup=null;
        var traces=actual.getAsJsonArray("evaluations");
        int index=0;
        for (var step:plan.actions()) {
            if (step.kind().equals("evaluate")) {
                if (traces==null || index>=traces.size()) throw new Gap("缺少动作阶段实读 "+index);
                var saved=traces.get(index++).getAsJsonObject();
                int id=n(step.data(),"slot");
                if (id!=n(saved,"slot") || step.gt()!=n(saved,"gt")) throw new Gap("动作阶段记录位置不符 "+id);
                var values=saved.getAsJsonObject("reads");
                boolean preparation=spec.timingSemantics() && actual.has("setupSamples") && "setup".equals(step.source().reason());
                int origin=preparation?plan.warmup():0;
                if(loadedSetup==null || loadedSetup!=preparation) {
                    actionValues.beginTimeline();
                    var snapshots=new SampleLevels();
                    for(var sample:TimingTrace.rows(actual,preparation?"setupSamples":"samples")) {
                        var row=sample.getAsJsonObject();
                        actionValues.sample(n(row,"gt")+origin,str(row,"phase"),snapshots.read(row,false));
                    }
                    loadedSetup=preparation;
                }
                var local=preparation?new Action(step.gt()+origin,step.kind(),step.port(),step.data(),step.source()):step;
                var capture=evidence==null?null:new ReadTrace();
                if(capture!=null) {
                    capture.begin(step.gt());
                    actionValues.observeWith(capture);
                }
                JsonObject replay;
                try {
                    replay=actionValues.capture(local,p->values==null||!values.has(p)?null:n(values,p),
                            ()->saved.getAsJsonArray("spatialReads"));
                } finally { if(capture!=null)actionValues.observeWith(null); }
                if(preparation)for(var row:TimingTrace.rows(replay,"history")) {
                    var read=row.getAsJsonObject();
                    read.addProperty("gt",n(read,"gt")-origin);
                }
                String status=str(replay,"status");
                if(evidence!=null)evidence.action(trial,id,step,index-1,replay,capture);
                if (status.equals("INCONCLUSIVE")) {
                    record(Status.INCONCLUSIVE,"MISSING_READ",str(replay,"message"));
                    continue;
                }
                for (String key:List.of("status","reads","uses","value","history")) if (!Objects.equals(replay.get(key),saved.get(key)))
                    throw new Gap("动作求值无法复现 "+id+" "+key);
                if (status.equals("ERROR")) {
                    overall=overall.merge(Status.ERROR);
                    prerequisite=Status.ERROR;
                    diagnostics.add(obj("trial",trial,"code","TEST_EVALUATION","message",str(replay,"message"),
                            "source",step.source(),"gt",step.gt(),"slot",id));
                }
            } else {
                var applied=actionValues.resolve(step);
                if (applied!=null) issued.add(applied);
                else {
                    int slot=n(step.data(),"slot");
                    if (!actionValues.skipped(slot)) unapplied.add(obj("trial",trial,"gt",step.gt(),
                            "kind",step.kind(),"port",step.port(),"slot",slot,"source",step.source(),
                            "reason",Objects.requireNonNullElse(actionValues.gap(slot),"TEST_EVALUATION")));
                }
            }
        }
        if (traces!=null && index!=traces.size()) throw new Gap("存在未匹配的动作记录");
        return issued;
    }

    private void prepare(Trial plan,JsonObject actual) {
        levels.clear(); signals.clear(); events.clear();
        trialData=actual;
        trace=null;
        var issued=replay(plan,actual);
        int first=-plan.warmup();
        if(!actual.has("samples"))throw new Gap("缺少采样");
        long previous=Long.MIN_VALUE;
        var contactMismatches=new LinkedHashMap<String,String>();
        Map<String,Status> inputStatus=spec.timingSemantics()?new TreeMap<>():byPort;
        var requiredInputs=new HashSet<String>();
        JsonObject previousPins=null;
        Map<String,Integer> measurement=Map.of();
        var drivesByTick=new HashMap<Integer,List<Action>>();
        for(var action:issued)if(action.kind().equals("drive"))
            drivesByTick.computeIfAbsent(action.gt(),ignored->new ArrayList<>()).add(action);
        for(var element:actual.getAsJsonArray("samples")) {
            JsonObject row=element.getAsJsonObject();
            int t=n(row,"gt"); String phase=str(row,"phase");
            long order=2L*t+(phase.equals("post")?1:0);
            if (t<first || t>plan.duration() || !(phase.equals("pre")||phase.equals("post")) || order<=previous)
                throw new Gap("边界顺序不合法 "+t+" "+phase);
            previous=order;
            var data=row.getAsJsonObject("values");
            if(data!=previousPins) {
                var current=new LinkedHashMap<String,Integer>();
                for(var p:bp.ports()) {
                    if(data==null || !data.has(p.name()))continue;
                    int v=n(data,p.name());
                    if(v>=0 && v<=15)current.put(p.name(),v);
                }
                if(!current.equals(measurement))measurement=Map.copyOf(current);
                previousPins=data;
            }
            levels.put(t+"/"+phase,measurement);
            if(phase.equals("post")) {
                var drivers=row.getAsJsonObject("drivers");
                for(var action:drivesByTick.getOrDefault(t,List.of())) {
                    signals.put(action.port(),n(action.data(),"value"));
                    requiredInputs.add(t+"/"+action.port());
                }
                for(var drive:signals.entrySet()) {
                    String port=drive.getKey();
                    boolean driverMissing=drivers==null||!drivers.has(port);
                    boolean contactMissing=!measurement.containsKey(port);
                    if(driverMissing || contactMissing) {
                        if(UnloadedBoundary.idle(bp,spec,plan,issued,raw,port,t,driverMissing,contactMissing))continue;
                        throw new Gap("未观测输入 "+port);
                    }
                    int power=measurement.get(port);
                    boolean match=bp.port(port).type().equals("Signal<Power>")?power==drive.getValue():(power==0)==(drive.getValue()==0);
                    if(n(drivers,port)!=drive.getValue() || !match && !spec.timingSemantics()) {
                        if(inputStatus.get(port)!=Status.ERROR)record(Status.ERROR,"DRIVE_MISMATCH",port+" @ "+t+"gt expected "+drive.getValue()+" observed "+power);
                        inputStatus.put(port,Status.ERROR);
                    } else if(!match) {
                        // A correct fixture can still be opposed by the machine.
                        // Use the driver's contact evidence before assigning cause.
                        contactMismatches.putIfAbsent(port,port+" @ "+t+"gt 夹具输出 "+drive.getValue()+" 触点实读 "+power);
                    }
                }
                if(t==0) {
                    Map<String,Integer> input=new TreeMap<>();
                    for(var p:bp.ports())if(p.direction().equals("input"))input.put(p.name(),measurement.get(p.name()));
                    inputs.put(trial,input);
                }
            }
        }
        for (var action:issued) if (action.kind().equals("drive") && !requiredInputs.contains(action.gt()+"/"+action.port()))
            record(Status.INCONCLUSIVE,"MISSING_INPUT",action.port()+" @ "+action.gt()+"gt");
        if (InputAudit.required(spec,actual)) InputAudit.verify(bp,spec,plan,actual,raw,issued,findings,inputStatus,teardownResults);
        else if (actual.has("driveReadbacks")) checkReadbacks(issued,actual.getAsJsonArray("driveReadbacks"));
        else if (issued.stream().anyMatch(a->a.kind().equals("drive") && bp.port(a.port()).type().equals("Signal<Power>")))
            record(Status.INCONCLUSIVE,"MISSING_READBACK","缺少模拟量驱动的单次读回");
        if(spec.timingSemantics()) {
            contactMismatches.forEach((pin,message)->{
                if(inputStatus.containsKey(pin))return;
                record(Status.INCONCLUSIVE,"INPUT_CAUSE_UNKNOWN",message);
                inputStatus.put(pin,Status.INCONCLUSIVE);
            });
            inputStatus.forEach((pin,status)->byPort.merge(pin,status,Status::merge));
        }
        eventCoverage=actual.has("events");lastEvent=0;
        if(eventCoverage)for(var e:actual.getAsJsonArray("events")) {
            JsonObject item=e.getAsJsonObject();
            if(!item.has("seq") || n(item,"seq")!=++lastEvent)eventCoverage=false;
            events.add(item);
        }
        if(raw.has("eventCounts")) {
            var counts=raw.getAsJsonObject("eventCounts");
            if(!counts.has(trial)||n(counts,trial)!=events.size())eventCoverage=false;
        }
    }
    private void checkReadbacks(List<Action> issued,JsonArray samples) {
        var expected=issued.stream().filter(a->a.kind().equals("drive") &&
                bp.port(a.port()).type().equals("Signal<Power>")).toList();
        if (samples.size()!=expected.size())record(Status.INCONCLUSIVE,"DRIVE_COUNT","模拟量输入读回数与请求数不符");
        for (int i=0;i<Math.min(expected.size(),samples.size());i++) {
            var a=expected.get(i);
            var row=samples.get(i).getAsJsonObject();
            int power=n(a.data(),"value");
            if (!row.has("driver")||!row.has("contact")) {
                record(Status.INCONCLUSIVE,"MISSING_READBACK",a.port()+" @ "+a.gt()+"gt");
                continue;
            }
            if (!a.port().equals(str(row,"port")) || n(row,"gt")!=a.gt() || power!=n(row,"requested")
                    || power!=n(row,"driver") || power!=n(row,"contact")) {
                record(Status.ERROR,"DRIVE_READBACK",a.port()+" @ "+a.gt()+"gt expected "+power+" "+row);
                byPort.put(a.port(),Status.ERROR);
            }
        }
    }
    private int level(String name,int t,String phase) {
        var values=levels.get(t+"/"+phase);
        seen.add(name);
        if(legacyCapture!=null)legacyCapture.sample(name,t,phase,values==null?null:values.get(name));
        if(values==null||!values.containsKey(name))throw new Gap(name+" @ "+t+" "+phase);
        return values.get(name);
    }
    private Object observed(JsonObject request,int t,String phase) {
        return Signals.read(bp,request,name->level(name,t,phase));
    }

    private Tag first(JsonObject expr,int until,String boundary) {
        String port=str(expr,"port"),phase=str(expr,"phase");
        var found=SignalHistory.first(str(expr,"op").equals("firstRise"),until,boundary,
                (tick,at)->observed(expr,tick,at));
        var query=obj("port",port,"phase",found==null?"none":found.phase(),"requestedPhase",phase);
        if (extended) query.addProperty("kind",str(expr,"op"));
        if (found!=null) {
            edgeTimes.put(trial+"."+port+"."+str(expr,"op"),found.gt());
            query.addProperty("gt",found.gt());
            if (extended) {
                var lanes=Signals.channels(bp,port);
                if (Signals.aggregate(port,lanes)) {
                    if (expr.has("lanes")) lanes=Signals.select(lanes,expr.getAsJsonArray("lanes").asList().stream()
                            .map(JsonElement::getAsInt).toList());
                    var before=levels.get(found.phase().equals("pre")?(found.gt()-1)+"/post":found.gt()+"/pre");
                    var after=levels.get(found.gt()+"/"+found.phase());
                    var changed=lanes.stream().map(Blueprint.Port::name).distinct().filter(name->
                            (before.get(name)==0)!=(after.get(name)==0)).toList();
                    query.add("contacts",Json.GSON.toJsonTree(changed));
                }
            }
        }
        var result=SignalHistory.result(found);
        edgeQueries.put(result,query);
        return result;
    }

    private boolean edgeComparison(JsonObject query,String op,Object limit,boolean reversed) {
        edge=query;
        if (limit instanceof Numbers.Quantity q && q.denominator().equals(BigInteger.ONE))
            edge.addProperty("expected",Numbers.ticks(q));
        if (!edge.has("gt") || !(str(edge,"requestedPhase").equals("any") ||
                str(edge,"requestedPhase").equals(str(edge,"phase")))) {
            failedPrerequisite=true;
            return false;
        }
        var time=Numbers.duration(n(edge,"gt"));
        return Numbers.bool(reversed?Numbers.binary(op,limit,time):Numbers.binary(op,time,limit));
    }

    private Object spatial(JsonObject e,int t,String phase) {
        if (e.has("positions")) {
            var request=e.deepCopy();
            var cells=request.remove("positions").getAsJsonArray();
            int total=0;
            for (var pos:cells) {
                request.add("pos",pos);
                total=Math.addExact(total,(Integer)spatial(request,t,phase));
            }
            return total;
        }
        Probe key=Probe.key(trial,t,phase,e);
        var row=spatial.get(key);
        if(legacyCapture!=null)legacyCapture.probe(key.part(),key.pos(),row);
        if(row==null||row.has("loaded")&&!row.get("loaded").getAsBoolean())throw new Gap("缺少空间采样 "+key);
        return switch(str(e,"op")) {
            case "blockAt" -> str(row,"block");
            case "stateAt" -> {
                String prop=str(e,"property");
                var values=row.getAsJsonObject("state");
                if(values==null||!values.has(prop))throw new Gap("缺少状态 "+prop+" "+key);
                yield str(values,prop);
            }
            case "quantity" -> {
                if(!row.has("quantity"))throw new Gap("缺少库存 "+key);
                if(!e.has("item"))yield n(row,"quantity");
                if(!row.has("stacks"))throw new Gap("缺少物品记录 "+key);
                int count=0;
                for(var entry:row.getAsJsonArray("stacks")) {
                    var stack=entry.getAsJsonObject();
                    if(str(stack,"id").equals(str(e,"item")))count+=n(stack,"count");
                }
                yield count;
            }
            case "entityCount" -> {
                var counts=row.getAsJsonObject("entityCounts");
                if(counts==null)throw new Gap("缺少实体记录 "+key);
                if(!e.has("entity"))yield counts.entrySet().stream().mapToInt(x->x.getValue().getAsInt()).sum();
                String type=str(e,"entity");
                yield counts.has(type)?n(counts,type):0;
            }
            default -> throw new IllegalArgumentException("未支持的空间断言");
        };
    }
    private boolean ordered(JsonObject expression,int until,String phase) {
        if(!eventCoverage)throw new Gap("事件流缺失或序号不连续");
        var requested=expression.getAsJsonArray("events");
        int next=0;
        for(var event:events) {
            int gt=n(event,"gt");
            if(gt<0||gt>until||gt==until&&phase.equals("pre")&&dev.rsl.history.TrialArchive.samplePhase(event,"tick").equals("post"))continue;
            if(!event.has("port")||!event.has("before")||!event.has("after")||str(event,"kind").equals("drive"))continue;
            JsonObject requirement=requested.get(next).getAsJsonObject();
            if(!str(requirement,"port").equals(str(event,"port")))continue;
            boolean before=n(event,"before")!=0,after=n(event,"after")!=0;
            if(before!=after && after==str(requirement,"kind").equals("rise")) {
                if(++next==requested.size())return true;
            }
        }
        return false;
    }
    private void legacy(Check c,int trialIndex,int executionIndex) {
        if(evidence==null) { check(c);return; }
        int before=diagnostics.size(),from=checks.size(),metric=metrics.size();
        var trace=new ReadTrace();
        legacyCapture=trace;
        trace.begin(c.gt());
        expressions.observeWith(trace);
        try { check(c); }
        finally { expressions.observeWith(null);legacyCapture=null; }
        var diag=diagnostics.size()>before?diagnostics.get(before).getAsJsonObject():null;
        if(metrics.size()>metric)evidence.bind(trialIndex,executionIndex,c,trace,metrics.get(metric).getAsJsonObject(),null,metric);
        if(checks.size()>from)evidence.bind(trialIndex,executionIndex,c,trace,checks.get(from).getAsJsonObject(),diag,from);
    }
    private void check(Check c) {
        edge=null;heldViolation=null;seen.clear();edgeQueries.clear();queryGap=null;
        try {
            evaluateCheck(c);
        } catch (Gap gap) {
            incomplete(c,Status.INCONCLUSIVE,"MISSING_DATA",gap.getMessage());
        } catch (IllegalArgumentException | ArithmeticException | UnsupportedOperationException | IndexOutOfBoundsException e) {
            if (queryGap!=null) incomplete(c,Status.INCONCLUSIVE,"MISSING_DATA",queryGap.getMessage());
            else incomplete(c,Status.ERROR,"TEST_EVALUATION",e.getMessage());
        }
    }

    private void incomplete(Check c,Status status,String code,String message) {
        overall=overall.merge(status);
        for (String p:seen) byPort.merge(p,status,Status::merge);
        var skipped=obj("trial",trial,"gt",c.gt(),"source",c.source(),"status",status,"mode",c.mode(),"ports",seen);
        if (queryGap!=null) skipped.add("gap",Json.GSON.toJsonTree(SignalHistory.missing(queryGap.getMessage())));
        checks.add(skipped);
        diagnostics.add(obj("trial",trial,"code",code,"source",c.source(),"message",message,"ports",seen));
    }

    private void evaluateCheck(Check c) {
        String phase=c.source().reason().equals("setup")&&c.gt()==0?"pre":"post";
        if(c.mode().equals("report")) {
            metrics.add(obj("trial",trial,"gt",c.gt(),"phase",phase,"source",c.source(),"value",expressions.evaluate(c.expression(),c.gt(),phase)));
            if (queryGap!=null) throw queryGap;
            return;
        }
        assertionCount++;
        boolean until=c.mode().equals("eventually");
        int end=c.gt()+c.window(), tick=c.gt();
        boolean result=!until;
        for(;tick<=end;tick++) {
            if(legacyCapture!=null)legacyCapture.begin(tick);
            failedPrerequisite=false;
            edgeQueries.clear();
            edge=null;
            result=Numbers.bool(expressions.evaluate(c.expression(),tick,phase)) && !failedPrerequisite;
            if (queryGap!=null) throw queryGap;
            if(until==result)break;
        }
        Status status=result?Status.PASS:(!seen.isEmpty()&&seen.stream().allMatch(p->bp.port(p).direction().equals("input"))?Status.ERROR:Status.FAIL);
        overall=overall.merge(status);
        for(String port:seen)byPort.merge(port,status,Status::merge);
        checks.add(obj("trial",trial,"gt",c.gt(),"mode",c.mode(),"window",c.window(),"source",c.source(),
                "status",status,"ports",seen,"edge",edge));
        if(result)return;
        JsonObject diag=obj("trial",trial,"code",status==Status.ERROR?"TEST_INPUT":"ASSERTION_FAILED","source",c.source(),
                "firstViolationGt",Math.min(tick,end),"evaluatedGt",end,"ports",seen);
        if(heldViolation!=null && str(c.expression(),"op").equals("held"))
            diag.addProperty("firstViolationGt",heldViolation);
        // A composite predicate can fail even when its last inspected signal was correct.
        if(edge!=null && (!extended || status!=Status.ERROR && edgeQueries.size()==1 &&
                !Set.of("&&","||").contains(str(c.expression(),"op")))) {
            String p=str(edge,"port");
            int observed=edge.has("gt")?n(edge,"gt"):-1,expected=edge.has("expected")?n(edge,"expected"):end;
            String code=observed<0?"NO_EDGE":observed>expected?"TIMING_LATE":observed<expected?"TIMING_EARLY":"TIMING_PHASE";
            diag.addProperty("code",code);diag.addProperty("port",p);
            diag.addProperty("expectedGt",expected);
            if(observed>=0)diag.addProperty("observedGt",observed);
            diag.addProperty("firstViolationGt",observed<0?expected:Math.min(observed,expected));
            if (extended) {
                diag.add("assertionSource",diag.remove("source"));
                diag.add("observedPhase",edge.get("phase"));
                diag.add("requestedPhase",edge.get("requestedPhase"));
                diag.add("edgeKind",edge.get("kind"));
                diag.addProperty("sourceStatus","UNKNOWN");
            }
            if (observed>=0) {
                if (!edge.has("contacts")) locate(diag,p,observed);
                else {
                    var contacts=edge.getAsJsonArray("contacts");
                    diag.add("contacts",contacts);
                    if (contacts.size()==1) locate(diag,contacts.get(0).getAsString(),observed);
                    else diag.addProperty("upstreamStatus","AMBIGUOUS");
                }
            }
        }
        diagnostics.add(diag);
    }

    private void locate(JsonObject diag,String port,int gt) {
        locate(diag,port,gt,gt<0?"setup":"timeline");
    }
    private void locate(JsonObject diag,String port,int gt,String stage) {
        var p=bp.port(port);
        var offset=spec.mount(p.part()).sub(bp.part(p.part()).anchor());
        Pos probe=offset.add(p.pos());
        diag.add("probeWorld",Json.GSON.toJsonTree(probe));
        if (index==null) index=new SourceIndex(bp);
        if (trace==null) trace=new PowerTrace(index,raw,trialData);
        var contact=index.cell(p.part(),p.pos());
        if (extended) {
            diag.addProperty("upstreamStatus","UNKNOWN");
            diag.addProperty("partId",p.part());
            diag.add("probeMachinePos",Json.GSON.toJsonTree(p.pos()));
        }
        if (!eventCoverage || contact==null || !probe.equals(trace.world(contact))) return;
        String phase=str(edge,"phase").equals("pre")?"tick":"action";
        boolean rising=extended?str(edge,"kind").equals("firstRise"):levels.get(gt+"/"+str(edge,"phase")).getOrDefault(port,0)!=0;
        var observed=trace.edge(contact,gt,phase,rising,stage);
        if (observed==null) return;
        var detail=extended?diag:obj();
        trace.upstream(detail,contact,observed);
        if (extended) diag.add("probeEvent",observed.get("seq"));
        if (!detail.has("upstreamEvent")) return;
        diag.add("event",detail.remove("upstreamEvent"));
        if (extended) {
            diag.add("provenance",detail.remove("upstreamProvenance"));
            if (detail.has("upstreamValue")) diag.add("effectiveValue",detail.remove("upstreamValue"));
        } else {
            diag.add("upstreamWorld",detail.get("upstreamWorld"));
            diag.add("upstream",detail.get("upstream"));
        }
        if (detail.has("upstreamSource")) {
            diag.add("source",detail.remove("upstreamSource"));
            if (extended) diag.addProperty("sourceStatus","KNOWN");
        }
    }
}
