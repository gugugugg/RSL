package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import static dev.rsl.core.Json.obj;

/** Offline controls. Each edit affects only an in-memory copy of one sealed run. */
public final class TimingControls {
    private static final JsonArray observations=new JsonArray();
    private record Run(Blueprint bp,Scenario spec,JsonObject raw) {
        static Run read(Path path) throws IOException {
            if(!Files.isRegularFile(path.resolve("observations.json"))) {
                var runs=Files.isDirectory(path.resolve("runs"))?path.resolve("runs"):path;
                try(var files=Files.list(runs)) {
                    var matches=files.filter(f->Files.isRegularFile(f.resolve("observations.json"))).toList();
                    if(matches.size()!=1)throw new IllegalArgumentException("Expected one recorded run in "+path);
                    path=matches.getFirst();
                }
            }
            return new Run(BlueprintIO.read(path.resolve("candidate.rsbp")),
                    Json.read(path.resolve("scenario.json"),Scenario.class),Json.read(path.resolve("observations.json")));
        }
        JsonObject copy(Consumer<JsonObject> edit) {
            var changed=raw.deepCopy();
            edit.accept(changed.getAsJsonArray("trials").get(0).getAsJsonObject());
            return changed;
        }
        JsonObject review(Consumer<JsonObject> edit) {
            return new Judge(bp,spec,copy(edit)).evaluate();
        }
        Run through(int last) {
            var trial=spec.trials().getFirst();
            var plan=new Scenario.Trial(trial.id(),trial.warmup(),last,trial.actions(),trial.checks());
            return new Run(bp,new Scenario(spec.specId(),spec.name(),spec.target(),spec.environment(),spec.mounts(),
                    spec.conditions(),List.of(plan),spec.dependencies()),raw);
        }
        JsonObject latency(Consumer<JsonObject> edit) {
            var changed=copy(edit);
            var trial=changed.getAsJsonArray("trials").get(0).getAsJsonObject();
            trial.remove("events");
            var trace=new TimingTrace(bp,spec,changed,trial,spec.trials().getFirst());
            var requirements=spec.obligations(bp);
            var audit=new LatencyAudit(trace,requirements,new JsonArray());
            var rule=requirements.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(item->"latency".equals(TimingTrace.text(item,"operation"))).findFirst().orElseThrow();
            return audit.evaluate(rule);
        }
        TrialChecks.Result check(Consumer<JsonObject> edit,JsonObject expression) {
            var trial=spec.trials().getFirst();
            var changed=copy(edit);
            var actual=changed.getAsJsonArray("trials").get(0).getAsJsonObject();
            actual.remove("events");
            var reader=new TrialChecks(bp,trial,changed,actual,new ActionValues(bp),false);
            return reader.evaluate(new Scenario.Check(12,"instant",0,expression,trial.checks().getFirst().source()));
        }
        JsonObject clock(Consumer<JsonObject> edit,Consumer<JsonObject> requirement,boolean internal) {
            var changed=copy(edit);
            var plan=spec.trials().getFirst();
            var hardware=bp;
            if(internal)hardware=new Blueprint(bp.candidateId(),bp.designId(),bp.profileId(),bp.name(),
                    bp.parts(),bp.cells(),bp.ports().stream().filter(p->!p.direction().equals("input")).toList(),
                    bp.entities(),bp.blockEntities(),bp.metadata());
            var trial=changed.getAsJsonArray("trials").get(0).getAsJsonObject();
            var trace=new TimingTrace(hardware,spec,changed,trial,plan);
            var dataset=spec.obligations(bp);
            for(var e:dataset) {
                var row=e.getAsJsonObject();
                if(!"timing".equals(TimingTrace.text(row,"operation")))continue;
                requirement.accept(row);
                return new ClockAudit(trace,dataset).evaluate(row);
            }
            throw new IllegalArgumentException("Need a physical counter run");
        }
    }
    private static JsonObject values(JsonObject row,int gt,String phase) {
        return sample(row,gt,phase).getAsJsonObject("values");
    }
    private static JsonObject sample(JsonObject row,int gt,String phase) {
        for(var data:row.getAsJsonArray("samples")) {
            var sample=data.getAsJsonObject();
            if(sample.get("gt").getAsInt()==gt && sample.get("phase").getAsString().equals(phase))
                return sample;
        }
        throw new IllegalArgumentException("Missing "+gt+" "+phase);
    }
    private static void bit(JsonObject row,int gt,String phase,String port,Integer strength) {
        var sample=sample(row,gt,phase);
        for(String k:List.of("values","contacts")) {
            var pins=sample.getAsJsonObject(k);
            if(pins==null || !pins.has(port))continue;
            if(strength==null)pins.remove(port);
            else pins.addProperty(port,strength);
        }
    }
    private static void expect(String name,JsonObject result,String status,String code) {
        var diagnostics=TimingTrace.rows(result,"diagnostics");
        var diagnostic=diagnostics.isEmpty()?result:diagnostics.get(0).getAsJsonObject();
        var row=obj("name",name,"status",result.get("status"),"code",diagnostic.get("code"));
        for(String k:List.of("responsibility","firstViolationGt","firstViolationPhase","firstViolationIntervalGt",
                "expectedGt","observedGt","observedPhase","evaluatedGt","triggerCount"))
            if(diagnostic.has(k))row.add(k,diagnostic.get(k));
        if(result.has("unexecuted"))row.addProperty("unexecuted",result.getAsJsonArray("unexecuted").size());
        if(!status.equals(TimingTrace.text(result,"status")) || code!=null&&!code.equals(TimingTrace.text(diagnostic,"code")))
            throw new AssertionError(name+" expected "+status+" "+code+" got "+row);
        observations.add(row);
    }
    private static void timing(Path root) throws Exception {
        var original=Run.read(root.resolve("looser"));
        var tighter=Run.read(root.resolve("tighter"));
        var negative=Run.read(root.resolve("negative"));
        var oknone=Run.read(root.resolve("oknone"));
        Consumer<JsonObject> missing=r->values(r,3,"pre").remove("arrival");
        expect("negated gap",negative.review(missing),"INCONCLUSIVE","MISSING_DATA");
        expect("Ok(None) gap",oknone.review(missing),"INCONCLUSIVE","MISSING_DATA");
        var elapsed=negative.review(r->values(r,8,"post").remove("arrival"));
        expect("gap after proved deadline",elapsed,"FAIL","TIMING_DEADLINE");
        if(elapsed.getAsJsonArray("diagnostics").get(0).getAsJsonObject().get("firstViolationGt").getAsInt()!=6)
            throw new AssertionError("a later gap cannot move the expired deadline");
        for(int tick:List.of(3,4,9)) {
            var partial=tighter.review(trial->{
                values(trial,tick,"post").remove("arrival");
                sample(trial,tick,"post").remove("contacts");
            });
            var check=partial.getAsJsonArray("obligations").asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(r->"latency".equals(TimingTrace.text(r,"operation"))).findFirst().orElseThrow();
            var proof=check.getAsJsonArray("trials").get(0).getAsJsonObject();
            expect("latency missing post("+tick+")",proof,tick==3?"INCONCLUSIVE":"FAIL",
                    tick==3?"LATENCY_GAP":tick==4?"MISSING_RESPONSE":"LATENCY_EXCEEDED");
            if(!partial.get("status").equals(proof.get("status")))throw new AssertionError("unrelated gap masked known failure");
        }
        expect("first post before first pre",original.review(r->values(r,2,"post").addProperty("arrival",15)),
                "FAIL","TIMING_PHASE");
        var interval=original.review(r->{
            values(r,1,"post").remove("arrival");
            values(r,2,"post").addProperty("arrival",15);
        });
        expect("earlier provable despite query gap",interval,"FAIL","TIMING_INTERVAL");
        var diagnostic=interval.getAsJsonArray("diagnostics").get(0).getAsJsonObject();
        if(diagnostic.has("observedGt") || !diagnostic.has("firstViolationIntervalGt"))
            throw new AssertionError("ambiguous first transition given a precise time");
        var invalid=original.review(r->r.getAsJsonArray("driveReadbacks").get(1).getAsJsonObject().addProperty("contact",0));
        expect("invalid stimulus",invalid,"ERROR","DRIVE_READBACK");
        if(!invalid.getAsJsonArray("checks").isEmpty() || invalid.getAsJsonArray("unexecuted").isEmpty())
            throw new AssertionError("invalid stimulus counted as a machine counterexample");
        var swapped=original.review(row->row.getAsJsonArray("driveReadbacks").get(1).getAsJsonObject()
                .getAsJsonObject("contactWorld").addProperty("x",28));
        expect("wrong fixture address",swapped,"ERROR","DRIVE_REQUEST");
        var unknown=oknone.review(row->{
            var mismatch=row.getAsJsonArray("driveReadbacks").get(0).getAsJsonObject();
            mismatch.addProperty("status","MISMATCH");mismatch.addProperty("contact",15);
            bit(row,-12,"post","start",15);
        });
        expect("driver powered off but cause unobserved",unknown,"INCONCLUSIVE","INPUT_CAUSE_UNKNOWN");
        var later=oknone.review(row->bit(row,4,"post","start",15));
        expect("unexplained contact after an applied drive",later,"INCONCLUSIVE","INPUT_CAUSE_UNKNOWN");
        for(var blocked:List.of(swapped,unknown,later))
            if(!blocked.getAsJsonArray("checks").isEmpty() || blocked.getAsJsonArray("unexecuted").isEmpty())
                throw new AssertionError("uncertain input credited dependent checks");
        var missingTrial=original.raw.deepCopy();
        missingTrial.getAsJsonArray("trials").remove(0);
        expect("missing required trial",new Judge(original.bp,original.spec,missingTrial).evaluate(),"INCONCLUSIVE","TRIAL_COUNT");
        var trial=original.raw.getAsJsonArray("trials").get(0).getAsJsonObject();
        var reads=new AssertionRead(original.bp,null);
        reads.eventsComplete(true);
        for(var e:trial.getAsJsonArray("events"))reads.event(e.getAsJsonObject());
        var rise=obj("op","rise","port","arrival");
        var at=obj("op","atEvent","event",rise,"signal",obj("op","value","port","start"));
        var first=reads.evaluateAt(at,6,"pre");
        if(!"PASS".equals(first.status()) || first.matchedSeq()==null)throw new AssertionError("missing event signal");
        reads.cursor(first.matchedSeq());
        var again=reads.evaluateAt(rise,6,"post");
        if(!"FAIL".equals(again.status()))throw new AssertionError("consumed event reused");
        observations.add(obj("name","event cursor","seq",first.matchedSeq(),"status",first.status(),"reused",again.status()));
        var stream=new AssertionRead(original.bp,null);
        for(int seq=1;seq<=3;seq++) {
            boolean high=seq!=2;
            stream.event(obj("gt",6,"phase","tick","seq",seq,"port","arrival","kind","power",
                    "before",high?0:15,"after",high?15:0,"afterValues",obj("start",seq==3?15:0)));
        }
        var filtered=stream.evaluateEventually(at,6,"post");
        if(!"PASS".equals(filtered.status()) || !Objects.equals(filtered.matchedSeq(),3))
            throw new AssertionError("a nonmatching rise masked a later event in the same tick");
        observations.add(obj("name","same tick atEvent filter","seq",filtered.matchedSeq(),"status",filtered.status()));
        var bounded=new AssertionRead(original.bp,null);
        bounded.sample(0,"pre",Map.of("arrival",0));
        bounded.sample(0,"post",Map.of("arrival",0));
        bounded.sample(1,"pre",Map.of("arrival",0));
        bounded.sample(2,"pre",Map.of("arrival",0));
        bounded.sample(2,"post",Map.of("arrival",15));
        var comparison=negative.spec.trials().getFirst().checks().getFirst().expression().deepCopy();
        comparison.getAsJsonObject("arg").getAsJsonObject("left").remove("phase");
        var upper=bounded.evaluateAt(comparison,2,"post");
        if(!"PASS".equals(upper.status()) || !"GAP".equals(TimingTrace.text(upper.edge(),"outcome"))
                || upper.edge().has("gt"))throw new AssertionError("witnessed upper bound and uncertain query must stay distinct");
        observations.add(obj("name","independent upper bound","status",upper.status(),"query",upper.edge()));
        comparison.getAsJsonObject("arg").getAsJsonObject("left").addProperty("phase","pre");
        var impossiblePhase=bounded.evaluateAt(comparison,2,"post");
        if(!"INCONCLUSIVE".equals(impossiblePhase.status()))throw new AssertionError("a time bound cannot prove the phase");
        observations.add(obj("name","unproved phase","status",impossiblePhase.status()));
        var lazy=obj("op","||","left",obj("op","const","value",true),
                "right",obj("op","==","left",obj("op","stateAt","part","main","pos",obj("x",0,"y",1,"z",0),
                        "property","power"),"right",obj("op","const","value","0")));
        var skipped=reads.evaluateAt(lazy,12,"post");
        if(!"PASS".equals(skipped.status()) || !skipped.queries().isEmpty())throw new AssertionError("eager unused query");
        observations.add(obj("name","lazy right side","status",skipped.status(),"queries",skipped.queries().size()));
        var pair=Run.read(root.resolve("pair"));
        expect("response at second inclusive deadline",pair.latency(t->{
            for(int gt=8;gt<11;gt++)for(String phase:List.of("pre","post"))
                bit(t,gt,phase,"arrival",0);
            bit(t,11,"pre","arrival",0);
        }),"PASS",null);
        expect("held level with later real arrival",tighter.latency(t->{
            for(int gt=0;gt<3;gt++)for(String phase:List.of("pre","post"))
                bit(t,gt,phase,"start",0);
        }),"PASS",null);
        var shifted=pair.latency(t->{
            for(int gt=0;gt<=12;gt++)for(String phase:List.of("pre","post")) {
                long point=TimingTrace.boundary(gt,phase);
                bit(t,gt,phase,"start",point>=3 && point<7 || point>=11?15:0);
                bit(t,gt,phase,"arrival",point>=12 && point<16 || point>=22?15:0);
            }
        });
        expect("paired requests delayed by one tick",shifted,"PASS",null);
        var requests=shifted.getAsJsonArray("requests");
        if(requests.size()!=2 || TimingTrace.number(requests.get(0).getAsJsonObject(),"latencyGt")!=5 ||
                TimingTrace.number(requests.get(1).getAsJsonObject(),"latencyGt")!=6)
            throw new AssertionError("request time substituted for observed contact "+shifted);
        observations.get(observations.size()-1).getAsJsonObject().add("requests",requests);
        var one=pair.spec.trials().getFirst().checks().getFirst().expression().deepCopy();
        one.getAsJsonObject("right").getAsJsonObject("value").addProperty("value","8");
        var two=one.deepCopy();
        two.getAsJsonObject("left").addProperty("port","start");
        for(int seen:List.of(6,10))for(boolean reversed:List.of(false,true)) {
            var r=pair.check(t->{
                for(int gt=0;gt<=12;gt++)for(String phase:List.of("pre","post")) {
                    bit(t,gt,phase,"arrival",gt>=seen?15:0);
                    bit(t,gt,phase,"start",gt>=8?15:0);
                }
            },obj("op","&&","left",reversed?two:one,"right",reversed?one:two));
            var diag=r.diagnostic();
            if(r.status()!=Judge.Status.FAIL || !TimingTrace.text(diag,"port").equals("arrival") ||
                    TimingTrace.number(diag,"firstViolationGt")!=Math.min(8,seen) || TimingTrace.number(diag,"observedGt")!=seen ||
                    TimingTrace.number(diag,"evaluatedGt")!=12 || TimingTrace.number(diag,"expectedGt")!=8)
                throw new AssertionError("Conjunction lost the violating operand: "+diag);
            observations.add(obj("name","conjunction "+seen+" reversed="+reversed,"status",r.status(),"diagnostic",diag));
        }
        for(boolean actionOnly:List.of(false,true)) {
            var result=pair.check(t->{
                for(int gt=0;gt<=12;gt++)for(String phase:List.of("pre","post"))
                    bit(t,gt,phase,"arrival",gt>8 || gt==8 && (!actionOnly || phase.equals("post"))
                            || !actionOnly && gt==2 && phase.equals("post")?15:0);
            },one);
            if(result.status()!=Judge.Status.FAIL || TimingTrace.number(result.diagnostic(),"observedGt")!=(actionOnly?8:2))
                throw new AssertionError(result);
            observations.add(obj("name","pre(8) required, actionOnly="+actionOnly,"status",result.status(),"diagnostic",result.diagnostic()));
        }
        var gap=pair.check(t->{bit(t,1,"post","arrival",null);bit(t,2,"post","arrival",15);},one);
        if(gap.status()!=Judge.Status.FAIL || !TimingTrace.text(gap.edge(),"outcome").equals("GAP") || gap.edge().has("gt"))
            throw new AssertionError(gap);
        observations.add(obj("name","first edge at 8 disproved despite gap","status",gap.status(),"edge",gap.edge(),"detail",gap.diagnostic()));
        var high=pair.check(t->{
            for(int gt=0;gt<=12;gt++)for(String phase:List.of("pre","post"))bit(t,gt,phase,"arrival",15);
        },one);
        if(high.status()!=Judge.Status.FAIL || high.edge().has("gt"))throw new AssertionError(high);
        observations.add(obj("name","initial high is not a rise","status",high.status(),"edge",high.edge()));
        evidenceReads(pair);
        retries(pair);
        mixed(oknone);
    }
    /** Replay the same stimulus under two orders of independent checks. */
    private static void mixed(Run run) {
        var trial=run.spec.trials().getFirst();
        var origin=trial.checks().getFirst().source();
        var missing=new Scenario.Check(trial.duration(),"instant",0,obj("op","==",
                "left",obj("op","stateAt","part","main","pos",obj("x",96,"y",7,"z",3),"property","power"),
                "right",obj("op","const","value","0")),origin);
        var failed=new Scenario.Check(trial.duration(),"instant",0,obj("op","value","port","arrival"),origin);
        for(boolean reverse:List.of(false,true)) {
            var checks=reverse?List.of(failed,missing):List.of(missing,failed);
            var planned=new Scenario.Trial(trial.id(),trial.warmup(),trial.duration(),trial.actions(),checks);
            var original=run.spec;
            var deps=original.dependencies().deepCopy();
            var timeline=deps.getAsJsonObject("inputPolicy").getAsJsonObject("trials").getAsJsonObject(trial.id())
                    .getAsJsonObject("script").getAsJsonArray("timeline");
            timeline.get(timeline.size()-1).getAsJsonObject().getAsJsonArray("checks").add(1);
            var edited=new Scenario(null,original.name(),original.target(),original.environment(),original.mounts(),
                    original.conditions(),List.of(planned),deps).withDependencies(deps);
            var evidence=run.raw.deepCopy();
            evidence.addProperty("specId",edited.specId());evidence.addProperty("planId",edited.planId());
            var verdict=new Judge(run.bp,edited,evidence).evaluate();
            var statuses=verdict.getAsJsonArray("checks").asList().stream()
                    .map(t->TimingTrace.text(t.getAsJsonObject(),"status")).toList();
            if(!TimingTrace.text(verdict,"status").equals("FAIL") || !statuses.containsAll(List.of("FAIL","INCONCLUSIVE")))
                throw new AssertionError("mixed result order "+statuses+" "+verdict.get("diagnostics"));
            var trialData=evidence.getAsJsonArray("trials").get(0).getAsJsonObject();
            trialData.getAsJsonArray("driveReadbacks").get(0).getAsJsonObject().addProperty("contact",15);
            var fault=new Judge(run.bp,edited,evidence).evaluate();
            if(!TimingTrace.text(fault,"status").equals("ERROR") || fault.getAsJsonArray("unexecuted").isEmpty())
                throw new AssertionError("invalid stimulus did not block conclusions "+fault.get("diagnostics"));
            observations.add(obj("name","mixed checks reversed="+reverse,"status",verdict.get("status"),
                    "checks",statuses,"stimulusFault",fault.get("status"),"unexecuted",fault.get("unexecuted")));
        }
    }
    private static void evidenceReads(Run source) throws IOException {
        var history=obj("op","history","port","arrival","from",0,"to",0);
        var read=new AssertionRead(source.bp,null);
        var missing=read.evaluateAt(history,0,"post");
        if(!missing.status().equals("INCONCLUSIVE") || missing.gap()==null ||
                !(missing.value() instanceof ValueProgram.Tag err) || !err.tag().equals("Err"))
            throw new AssertionError("missing history received a value "+missing);
        read.sample(0,"pre",Map.of("arrival",0));
        read.sample(0,"post",Map.of("arrival",0));
        var zero=read.evaluateAt(history,0,"post");
        if(!zero.status().equals("PASS") || !(zero.value() instanceof ValueProgram.Tag ok)
                || !ok.tag().equals("Ok") || !ok.items().getFirst().equals(List.of(false)))throw new AssertionError(zero);
        observations.add(obj("name","zero and missing history","status",zero.status(),"recorded",zero.value(),
                "missing",missing.value(),"reason",missing.gap()));
        var board=source.bp;
        var powerBoard=new Blueprint(board.candidateId(),board.designId(),board.profileId(),board.name(),board.parts(),
                board.cells(),board.ports().stream().map(p->p.name().equals("arrival")?
                        new Blueprint.Port(p.name(),p.direction(),"Signal<Power>",p.part(),p.pos(),p.face(),p.owner()):p).toList(),
                board.entities(),board.blockEntities(),board.metadata());
        var analogue=new AssertionRead(powerBoard,null);
        analogue.sample(0,"post",Map.of("arrival",0));
        analogue.sample(1,"post",Map.of("arrival",7));
        var levels=analogue.evaluateAt(obj("op","history","port","arrival","from",0,"to",1),1,"post");
        if(!levels.status().equals("PASS") || !(levels.value() instanceof ValueProgram.Tag samples)
                || !(samples.items().getFirst() instanceof List<?> values) || values.size()!=2
                || Numbers.integer(values.get(0))!=0 || Numbers.integer(values.get(1))!=7)throw new AssertionError(levels);
        observations.add(obj("name","analogue history 0 and 7","status",levels.status(),"recorded",levels.value()));
        var first=obj("op","firstRise","port","arrival");
        var none=read.evaluateAt(first,0,"post");
        read.sample(0,"post",Map.of("arrival",15));
        var immediate=read.evaluateAt(first,0,"post");
        var absent=new AssertionRead(source.bp,null).evaluateAt(first,0,"post");
        if(!SignalHistory.result(null).equals(none.value()) ||
                !SignalHistory.result(new SignalHistory.Edge(0,"post")).equals(immediate.value()) ||
                !(absent.value() instanceof ValueProgram.Tag tag) || !tag.tag().equals("Err"))
            throw new AssertionError("typed first-edge outcomes");
        observations.add(obj("name","first post, no edge, unavailable","status","PASS",
                "firstPost",immediate.value(),"none",none.value(),"missing",absent.value()));
        var inner=obj("op","match","type","Int","subject",obj("op","local","name","maybe"),"arms",List.of(
                obj("tag","Some","names",List.of("edge"),"value",obj("op","const","value",1)),
                obj("tag","None","names",List.of(),"value",obj("op","const","value",0))));
        var classify=obj("op","match","type","Int","subject",first,"arms",List.of(
                obj("tag","Err","names",List.of("problem"),"value",obj("op","const","value",-1)),
                obj("tag","Ok","names",List.of("maybe"),"value",inner)));
        var firstCase=read.evaluateAt(classify,0,"post");
        read.sample(0,"post",Map.of("arrival",0));
        var emptyCase=read.evaluateAt(classify,0,"post");
        var errorCase=new AssertionRead(source.bp,null).evaluateAt(classify,0,"post");
        if(!"PASS".equals(firstCase.status()) || !"PASS".equals(emptyCase.status()) ||
                !"INCONCLUSIVE".equals(errorCase.status()) || Numbers.integer(firstCase.value())!=1 ||
                Numbers.integer(emptyCase.value())!=0 || Numbers.integer(errorCase.value())!=-1)
            throw new AssertionError("nested Result and Optional arms: "+List.of(firstCase,emptyCase,errorCase));
        observations.add(obj("name","nested edge match","status","PASS","some",firstCase.value(),
                "none",emptyCase.value(),"err",errorCase.value(),"missingStatus",errorCase.status()));
        var arm=obj("op","match","type","Bool","subject",first,"arms",List.of(
                obj("tag","Err","names",List.of("problem"),"value",obj("op","const","value",true)),
                obj("tag","Ok","names",List.of("maybe"),"value",obj("op","const","value",false))));
        var asserted=new AssertionRead(source.bp,null).evaluateAt(arm,1,"post");
        if(!asserted.status().equals("INCONCLUSIVE") || !Boolean.TRUE.equals(asserted.value()))
            throw new AssertionError("a constant Err arm masked a required read "+asserted);
        var actionValues=new ActionValues(source.bp);
        var origin=source.spec.trials().getFirst().checks().getFirst().source();
        var captured=actionValues.capture(new Scenario.Action(1,"evaluate","",obj("slot",0,"expression",arm),origin),p->null);
        var action=actionValues.resolve(new Scenario.Action(1,"drive","start",obj("slot",0),origin));
        if(!TimingTrace.text(captured,"status").equals("INCONCLUSIVE") || action!=null)
            throw new AssertionError("a drive depended on an absent reading");
        observations.add(obj("name","constant from missing branch","status",asserted.status(),
                "value",asserted.value(),"gap",asserted.gap(),"driveIssued",false,"capture",captured));
        var drive=new Scenario.Action(1,"drive","start",obj("value",15),origin);
        var guarded=new Scenario.Trial("guard",0,1,List.of(drive),List.of());
        var program=obj("setup",List.of(),"timeline",List.of(obj("action",0,"needsOpen",true,
                "when",obj("op","slot","slot",0))));
        var deps=obj("inputPolicy",obj("trials",obj("guard",obj("script",program))));
        var plan=new Scenario(null,"guard",source.spec.target(),source.spec.environment(),source.spec.mounts(),
                source.spec.conditions(),List.of(guarded),deps);
        var interpreter=new TrialScript(source.bp,plan,guarded,actionValues);
        interpreter.run(1,false,new TrialScript.Effects() {
            @Override public JsonObject history() { return null; }
            @Override public TrialScript.Position perform(Scenario.Action step) { throw new AssertionError(step); }
        });
        if(interpreter.skipped().size()!=1 || !TimingTrace.text(interpreter.skipped().getFirst(),"reason").equals("DEPENDENCY_GAP")
                || TimingTrace.number(interpreter.skipped().getFirst(),"action")!=0)throw new AssertionError(interpreter.skipped());
        observations.add(obj("name","conditional drive retained as unexecuted","status","INCONCLUSIVE",
                "skipped",interpreter.skipped()));
    }
    private static void retries(Run source) {
        var scope=CoveragePath.scope(source.spec,source.bp);
        var sample=obj("source","test:17","checks",List.of(0),"minimum",2,"scope",scope,"status","TRIGGERED");
        var opposite=sample.deepCopy();
        opposite.getAsJsonObject("scope").add("poses",Json.GSON.toJsonTree(List.of(obj("forward","-Z"))));
        var normal=sample.deepCopy();
        normal.addProperty("status","UNCOVERED");
        var observationsByTag=new JsonArray();
        observationsByTag.add(normal);observationsByTag.add(sample);observationsByTag.add(opposite);
        var history=Map.of("relay",observationsByTag);
        var shortfall=CoveragePath.totals(history);
        if(shortfall.size()!=2 || shortfall.get(0).getAsJsonObject().get("met").getAsBoolean())
            throw new AssertionError("foreign orientation covered relay");
        observationsByTag.add(sample.deepCopy());
        var completed=CoveragePath.totals(history);
        if(!completed.get(0).getAsJsonObject().get("met").getAsBoolean() ||
                completed.get(1).getAsJsonObject().get("met").getAsBoolean())throw new AssertionError(completed);
        observations.add(obj("name","coverage scoped retry","status","PASS","minimum",2,"before",shortfall,"after",completed));
    }
    private static void pairing(Path root) throws IOException {
        var run=Run.read(root.resolve("pair"));
        var trial=run.raw.getAsJsonArray("trials").get(0).getAsJsonObject();
        var trace=new TimingTrace(run.bp,run.spec,run.raw,trial,run.spec.trials().getFirst());
        for(String mode:List.of("MERGE","BROADCAST")) {
            var checks=run.spec.obligations(run.bp);
            var groups=new JsonArray();
            for(var item:checks) {
                var row=item.getAsJsonObject();
                if(LatencyAudit.applies(row))row.addProperty("pairing",mode);
            }
            var audit=new LatencyAudit(trace,checks,groups);
            var rule=checks.asList().stream().map(JsonElement::getAsJsonObject).filter(LatencyAudit::applies)
                    .findFirst().orElseThrow();
            var verdict=audit.evaluate(rule);
            var group=groups.get(0).getAsJsonObject();
            if(groups.size()!=1 || TimingTrace.number(group,"matchedCount")!=2 ||
                    TimingTrace.number(group,"responseCount")!=1)throw new AssertionError(mode+" "+groups);
            expect("explicit shared response "+mode,verdict,"PASS",null);
        }
        if(!Files.isDirectory(root.resolve("keyed")))return;
        var keyed=Run.read(root.resolve("keyed"));
        var missing=keyed.latency(t->{
            bit(t,10,"pre","reply",null);
            bit(t,10,"pre","gate.echoed",null);
        });
        expect("missing measured reply identifier",missing,"INCONCLUSIVE","LATENCY_KEY_GAP");
    }
    private static void triggerCases(Path root) throws IOException {
        if(!Files.isDirectory(root.resolve("triggers")))return;
        var run=Run.read(root.resolve("triggers"));
        var original=new Judge(run.bp,run.spec,run.raw).evaluate();
        var count=original.getAsJsonArray("coverageTotals").get(0).getAsJsonObject();
        if(!"PASS".equals(TimingTrace.text(original,"status")) || TimingTrace.number(count,"triggered")!=2 ||
                TimingTrace.number(count,"minimum")!=2 || original.getAsJsonArray("metrics").size()!=3)
            throw new AssertionError("trigger count "+count);
        var skipped=run.raw.deepCopy();
        var middle=skipped.getAsJsonArray("trials").remove(1).getAsJsonObject();
        var remainder=new Judge(run.bp,run.spec,skipped).evaluate();
        var outstanding=remainder.getAsJsonArray("unexecuted");
        if(!TimingTrace.text(remainder,"status").equals("INCONCLUSIVE") || outstanding.size()!=1 ||
                !TimingTrace.text(outstanding.get(0).getAsJsonObject(),"trial").equals(TimingTrace.text(middle,"id")) ||
                remainder.getAsJsonArray("metrics").size()!=2)throw new AssertionError("missing middle trial "+outstanding);
        observations.add(obj("name","missing middle trial","status",remainder.get("status"),"unexecuted",outstanding));
        for(boolean missing:List.of(false,true)) {
            var copy=run.raw.deepCopy();
            var hit=copy.getAsJsonArray("trials").get(1).getAsJsonObject();
            bit(hit,12,"post","arrival",missing?null:0);
            var again=new Judge(run.bp,run.spec,copy).evaluate();
            if(!TimingTrace.text(again,"status").equals(missing?"INCONCLUSIVE":"FAIL"))
                throw new AssertionError("A subsequent success erased a triggered result "+again.get("diagnostics"));
            observations.add(obj("name","triggered retry missing="+missing,"status",again.get("status"),
                    "checks",again.get("checks"),"uncovered",again.get("uncovered")));
        }
        for(int kept:List.of(1,2)) {
            var copy=run.raw.deepCopy();
            var s=run.spec;
            var dependencies=s.dependencies().deepCopy();
            var controls=dependencies.getAsJsonObject("inputPolicy").getAsJsonObject("trials");
            var trials=copy.getAsJsonArray("trials");
            while(trials.size()>kept) {
                var removed=trials.remove(trials.size()-1).getAsJsonObject();
                var id=TimingTrace.text(removed,"id");
                controls.remove(id);copy.getAsJsonObject("eventCounts").remove(id);
            }
            var subset=new Scenario(null,s.name(),s.target(),s.environment(),s.mounts(),s.conditions(),
                    s.trials().subList(0,kept),dependencies).withDependencies(dependencies);
            copy.addProperty("specId",subset.specId());copy.addProperty("planId",subset.planId());
            var ticks=copy.getAsJsonArray("tickUsage");
            while(ticks.size()>kept)ticks.remove(ticks.size()-1);
            long elapsed=0;
            for(var tick:ticks)elapsed+=tick.getAsJsonObject().get("advancedGt").getAsLong();
            copy.addProperty("advancedGt",elapsed);
            copy.addProperty("maxGt",InputPolicy.maxTicks(subset));
            var reviewed=new Judge(run.bp,subset,copy).evaluate();
            var uncovered=reviewed.getAsJsonArray("uncovered");
            if(!TimingTrace.text(reviewed,"status").equals("INCONCLUSIVE") ||
                    reviewed.get("measurementOnly").getAsBoolean() || uncovered.size()!=1 ||
                    !TimingTrace.text(uncovered.get(0).getAsJsonObject(),"code")
                            .equals(kept==1?"NO_TRIGGER":"INSUFFICIENT_TRIGGERS"))
                throw new AssertionError("no trigger must not become measurement-only "+reviewed.get("diagnostics")+" "+uncovered);
            observations.add(obj("name","required two, measured "+(kept-1),"status",reviewed.get("status"),
                    "measurementOnly",reviewed.get("measurementOnly"),"uncovered",uncovered));
        }
    }
    private static void contactEvidence(Path fixture) throws IOException {
        var sample=Run.read(fixture);
        for(String code:List.of("INPUT_BACKFEED","INPUT_CAUSE_UNKNOWN","DRIVE_REQUEST")) {
            var output=sample.review(trial->{
                var row=trial.getAsJsonArray("driveReadbacks").get(0).getAsJsonObject();
                if(code.equals("INPUT_CAUSE_UNKNOWN"))row.remove("backfeed");
                if(code.equals("DRIVE_REQUEST"))row.add("contactWorld",row.get("driverWorld").deepCopy());
            });
            var status=switch(code) {
                case "INPUT_BACKFEED" -> "FAIL";
                case "DRIVE_REQUEST" -> "ERROR";
                default -> "INCONCLUSIVE";
            };
            expect("isolated input responsibility "+code,output,status,code);
            if(!output.getAsJsonArray("checks").isEmpty() || output.getAsJsonArray("unexecuted").size()!=1 ||
                    output.has("coverageTotals") || output.getAsJsonArray("diagnostics").size()!=1)
                throw new AssertionError("an invalid stimulus credited output or coverage "+output.get("diagnostics"));
            var row=observations.get(observations.size()-1).getAsJsonObject();
            row.add("runId",sample.raw.get("runId"));row.add("unexecuted",output.get("unexecuted"));
        }
    }
    private static void counter(Path root) throws Exception {
        var source=Run.read(root);
        Consumer<JsonObject> same=x->{};
        expect("counter 0111 to 1000",source.clock(same,same,false),"PASS",null);
        var recording=source.raw.getAsJsonArray("trials").get(0).getAsJsonObject();
        var bus=new TimingTrace(source.bp,source.spec,source.raw,recording,source.spec.trials().getFirst());
        var oldWord=bus.messageKey("count",new TimingTrace.Edge(TimingTrace.boundary(96,"post"),true,null),false);
        var newWord=bus.messageKey("count",new TimingTrace.Edge(TimingTrace.boundary(104,"post"),true,null),false);
        if(!oldWord.equals(Json.GSON.toJsonTree(List.of(true,true,true,false))) ||
                !newWord.equals(Json.GSON.toJsonTree(List.of(false,false,false,true))))
            throw new AssertionError("message identifier collapsed distinct nonzero words");
        observations.add(obj("name","distinct measured multi-bit identifiers","status","PASS","lowBitFirst",List.of(oldWord,newWord)));
        expect("early bit before validAfter",source.clock(r->bit(r,104,"pre","count[3]",0),same,false),"PASS",null);
        expect("late bit at validAfter",source.clock(r->bit(r,104,"post","count[3]",0),same,false),"FAIL","OUTPUT_VALID");
        expect("glitch after group ready",source.clock(r->bit(r,105,"pre","count[2]",15),same,false),"FAIL","OUTPUT_STABILITY");
        expect("missing data bit",source.clock(r->bit(r,104,"post","count[3]",null),same,false),"INCONCLUSIVE","TIMING_GAP");
        expect("missing later clock",source.clock(r->bit(r,120,"pre","clk",null),same,false),
                "INCONCLUSIVE","TIMING_GAP");
        expect("known bad output before clock gap",source.clock(r->{
            bit(r,104,"post","count[3]",0);
            bit(r,120,"pre","clk",null);
        },same,false),"FAIL","OUTPUT_VALID");
        expect("change before setup",source.clock(r->bit(r,10,"pre","reset",0),same,false),"PASS",null);
        Consumer<JsonObject> late=r->bit(r,10,"post","reset",15);
        expect("external setup",source.clock(late,same,false),"ERROR","SETUP");
        expect("internal setup",source.clock(late,same,true),"FAIL","SETUP");
        expect("hold endpoint",source.clock(r->bit(r,2,"post","reset",0),same,false),"ERROR","HOLD");
        expect("immediately after hold",source.clock(r->bit(r,3,"pre","reset",0),same,false),"PASS",null);
        Consumer<JsonObject> shortPeriod=r->{
            bit(r,10,"pre","reset",0);
            bit(r,12,"pre","clk",15);
        };
        expect("post(0) to pre(12) external",source.clock(shortPeriod,same,false),"ERROR","MIN_PERIOD");
        expect("post(0) to pre(12) internal",source.clock(shortPeriod,same,true),"FAIL","MIN_PERIOD");
        expect("high width",source.clock(same,c->c.getAsJsonObject("windowGt").addProperty("minHigh",7),false),"ERROR","MIN_HIGH");
        expect("low width",source.clock(same,c->c.getAsJsonObject("windowGt").addProperty("minLow",7),false),"ERROR","MIN_LOW");
        Consumer<JsonObject> lowSix=c->c.getAsJsonObject("windowGt").addProperty("minLow",6);
        expect("setup pulse ends at post(-6)",source.clock(r->bit(r,-6,"pre","clk",15),lowSix,false),"PASS",null);
        var shortLow=source.clock(r->bit(r,-6,"post","clk",15),lowSix,false);
        expect("setup pulse ends at pre(-5)",shortLow,"ERROR","MIN_LOW");
        if(TimingTrace.number(shortLow,"triggerCount")!=0 ||
                !TimingTrace.text(shortLow.getAsJsonArray("cycles").get(0).getAsJsonObject(),"outputsStatus").equals("UNEXECUTED"))
            throw new AssertionError("a malformed clock pulse credited output");
        expect("short final clock observation",source.through(258).clock(same,same,false),"INCONCLUSIVE","TIMING_GAP");
        Consumer<JsonObject> preEdge=trial->{
            trial.remove("events");
            for(int i=0;i<=22;i++)for(String phase:List.of("pre","post")) {
                bit(trial,i,phase,"clk",i>=10 && i<16?15:0);
                bit(trial,i,phase,"reset",i<12 || i==12 && phase.equals("pre")?15:0);
                for(int j=0;j<4;j++)bit(trial,i,phase,"count["+j+"]",0);
            }
        };
        expect("post(12) follows inclusive pre(12) hold",source.through(22).clock(preEdge,same,false),"PASS",null);
        expect("pre(12) breaks inclusive hold",source.through(22).clock(preEdge.andThen(
                t->bit(t,12,"pre","reset",0)),same,false),"ERROR","HOLD");
        // Reuse the counter's first reset cycle as an event-level control. Only the
        // clock transitions and their adjacent readings are needed for this cycle.
        var raw=source.raw.deepCopy();
        var row=raw.getAsJsonArray("trials").get(0).getAsJsonObject();
        String id=TimingTrace.text(row,"id");
        var events=new JsonArray();
        for(var item:row.getAsJsonArray("events")) {
            var e=item.getAsJsonObject();
            int gt=TimingTrace.number(e,"gt");
            if(gt<0 || gt>=12 || !TimingTrace.text(e,"port").equals("clk")||!TimingTrace.text(e,"kind").equals("power"))continue;
            var sample=values(row,gt,"post");
            e.addProperty("seq",events.size()+1);
            e.add("beforeValues",values(row,gt,"pre").deepCopy());
            e.add("afterValues",sample.deepCopy());
            events.add(e);
        }
        row.add("events",events);raw.getAsJsonObject("eventCounts").addProperty(id,events.size());
        bit(row,12,"post","clk",0);
        var plan=new Scenario.Trial(id,0,12,List.of(),List.of());
        var spec=source.spec;
        var segment=new Scenario(spec.specId(),spec.name(),spec.target(),spec.environment(),spec.mounts(),spec.conditions(),
                List.of(plan),spec.dependencies());
        var cycle=new Run(source.bp,segment,raw);
        Consumer<JsonObject> physical=rule->{
            rule.addProperty("observation","event");
            for(String k:List.of("setup","hold","validAfter"))rule.getAsJsonObject("windowGt").addProperty(k,0);
        };
        expect("immediate physical reset",cycle.clock(same,physical,false),"PASS",null);
        expect("late repair in same phase",cycle.clock(t->t.getAsJsonArray("events").get(0).getAsJsonObject()
                .getAsJsonObject("afterValues").addProperty("count[0]",15),physical,false),"FAIL","OUTPUT_VALID");
        expect("missing physical input",cycle.clock(t->t.getAsJsonArray("events").get(0).getAsJsonObject()
                .getAsJsonObject("beforeValues").remove("reset"),physical,false),"INCONCLUSIVE","TIMING_GAP");
        var pulse=raw.deepCopy();
        var run=pulse.getAsJsonArray("trials").get(0).getAsJsonObject();
        var previous=run.getAsJsonArray("events");
        var altered=new JsonArray();
        var rise=previous.get(0).getAsJsonObject();
        // Both post(0) and pre(0) have reset high. Only the adjacent reads
        // show that the register sampled low and advanced to 0001.
        var before=rise.getAsJsonObject("beforeValues");
        var after=rise.getAsJsonObject("afterValues");
        before.addProperty("reset",0);
        after.addProperty("reset",0);
        after.addProperty("count[0]",15);
        for(int tick=0;tick<=12;tick++)for(String phase:List.of("pre","post"))
            if(tick>0 || phase.equals("post"))bit(run,tick,phase,"count[0]",15);
        altered.add(obj("kind","power","seq",1,"port","reset","phase","action","gt",0,
                "before",15,"after",0,"beforeValues",values(run,0,"pre"),"afterValues",before));
        rise.addProperty("seq",2);altered.add(rise);
        altered.add(obj("kind","power","seq",3,"port","reset","phase","action","gt",0,
                "before",0,"after",15,"beforeValues",after,"afterValues",values(run,0,"post")));
        for(int i=1;i<previous.size();i++) {
            var fall=previous.get(i).getAsJsonObject();
            fall.addProperty("seq",altered.size()+1);
            for(String key:List.of("beforeValues","afterValues"))fall.getAsJsonObject(key).addProperty("count[0]",15);
            altered.add(fall);
        }
        run.add("events",altered);
        pulse.getAsJsonObject("eventCounts").addProperty(id,altered.size());
        var adjacent=new Run(source.bp,segment,pulse);
        var sampled=adjacent.clock(same,physical,false);
        expect("reset low only around sampling event",sampled,"PASS",null);
        var edge=sampled.getAsJsonArray("cycles").get(0).getAsJsonObject();
        if(edge.getAsJsonObject("inputs").get("reset").getAsBoolean() ||
                !edge.getAsJsonObject("observed").get("count[0]").getAsBoolean())throw new AssertionError(edge);
        observations.get(observations.size()-1).getAsJsonObject().add("cycle",edge);
        expect("zero latency change one event late",adjacent.clock(t->t.getAsJsonArray("events").get(1)
                .getAsJsonObject().getAsJsonObject("afterValues").addProperty("count[0]",0),physical,false),
                "FAIL","OUTPUT_VALID");
    }
    private static void wires(Path root) throws Exception {
        var route=Run.read(root.resolve("route"));
        var obligations=route.spec.obligations(route.bp);
        var trace=new TimingTrace(route.bp,route.spec,route.raw,
                route.raw.getAsJsonArray("trials").get(0).getAsJsonObject(),route.spec.trials().getFirst());
        var link=obligations.asList().stream().map(JsonElement::getAsJsonObject)
                .filter(ConnectionAudit::applies).findFirst().orElseThrow();
        var tested=new JsonArray();
        tested.add(link);
        var proof=new ConnectionAudit(trace,tested).evaluate(link);
        expect("digital receiver 15 to 12",proof,"PASS",null);
        var change=proof.getAsJsonArray("arrivals").get(0).getAsJsonObject();
        if(change.get("receiverPower").getAsInt()!=12 || change.get("latencyGt").getAsInt()!=2)
            throw new AssertionError("Use the recorded receiving contact");
        var rule=link.getAsJsonObject("protocol");
        rule.addProperty("earliestGt",2);rule.addProperty("latestGt",2);
        expect("action to tick with equal propagation bound",new ConnectionAudit(trace,tested).evaluate(link),"PASS",null);
        rule.addProperty("medium","ANALOG");rule.addProperty("relation","threshold");rule.addProperty("threshold",1);
        expect("threshold receiver",new ConnectionAudit(trace,tested).evaluate(link),"PASS",null);
        rule.addProperty("relation","equalPower");
        expect("analogue receiver 15 to 12",new ConnectionAudit(trace,tested).evaluate(link),"FAIL","RECEIVER_VALUE");
        rule.addProperty("medium","DIGITAL");rule.addProperty("relation","level");rule.addProperty("minimumPower",13);
        expect("weak receiver",new ConnectionAudit(trace,tested).evaluate(link),"FAIL","RECEIVER_POWER");
        rule.addProperty("minimumPower",1);rule.addProperty("earliestGt",0);rule.addProperty("latestGt",1);
        expect("late receiver",new ConnectionAudit(trace,tested).evaluate(link),"FAIL","RECEIVER_LATE");
    }
    private static void cascade(Run original,int next,int sample,String guarantee,String status) {
        var data=original.copy(r->{
            for(var e:r.getAsJsonArray("samples")) {
                var row=e.getAsJsonObject();
                long time=TimingTrace.time(row);
                var levels=row.getAsJsonObject("values");
                levels.addProperty("senderClock",time>=1 && time<13 || time>=2L*next+1 && time<38?15:0);
                levels.addProperty("sense",time>=sample && time<35?15:0);
                levels.addProperty("earlyLoss",time>=20 && time<31?15:0);
            }
        });
        var b=original.bp;
        var metadata=b.metadata().deepCopy();
        metadata.getAsJsonObject("traceData").getAsJsonArray("networks").add(obj(
                "kind","connect","from","upstream","to","sense","protocol",obj("earliestGt",2,"latestGt",2)));
        metadata.getAsJsonObject("traceData").getAsJsonArray("networks").add(obj(
                "kind","connect","from","earlier","to","earlyLoss","protocol",obj("earliestGt",2,"latestGt",2)));
        var bp=new Blueprint(b.candidateId(),b.designId(),b.profileId(),b.name(),b.parts(),b.cells(),b.ports(),
                b.entities(),b.blockEntities(),metadata);
        var spec=original.spec;
        var checks=spec.obligations(bp);
        var receiver=checks.asList().stream().map(JsonElement::getAsJsonObject)
                .filter(c->"timing".equals(TimingTrace.text(c,"operation"))).findFirst().orElseThrow();
        receiver.getAsJsonArray("inputs").add("sense");
        receiver.getAsJsonArray("inputs").add("earlyLoss");
        var sender=obj("operation","timing","outputs",List.of("upstream","earlier"),"clock","senderClock",
                "windowGt",receiver.get("windowGt"));
        checks.add(sender);
        var trace=new TimingTrace(bp,spec,data,data.getAsJsonArray("trials").get(0).getAsJsonObject(),spec.trials().getFirst());
        var proof=new ClockAudit(trace,checks).evaluate(receiver);
        String label="cascade next="+next+" change="+TimingTrace.coordinate(sample);
        expect(label,proof,status,status.equals("FAIL")?"SETUP":null);
        var row=proof.getAsJsonArray("cycles").get(1).getAsJsonObject().getAsJsonArray("cascades").get(0).getAsJsonObject();
        if(!guarantee.equals(TimingTrace.text(row,"guarantee")))throw new AssertionError(row);
        var window=proof.getAsJsonArray("cycles").get(1).getAsJsonObject().getAsJsonObject("intersection");
        var observed=window.getAsJsonObject("observed");
        if(!TimingTrace.text(observed,"slowestLane").equals("sense") ||
                !TimingTrace.text(observed,"limitingLane").equals("earlyLoss") ||
                observed.get("covers").getAsBoolean()!=status.equals("PASS") ||
                window.getAsJsonObject("guaranteed").get("covers").getAsBoolean()!=guarantee.equals("COVERS"))
            throw new AssertionError(window);
        observations.get(observations.size()-1).getAsJsonObject().add("window",row);
        observations.get(observations.size()-1).getAsJsonObject().add("intersection",window);
    }
    static void replay(Path parent,Path counter,Path output) throws IOException {
        var entries=new LinkedHashMap<String,Path>();
        try(var dirs=Files.list(parent)) {
            for(var folder:dirs.sorted().toList())if(Files.isDirectory(folder.resolve("runs")))
                entries.put(folder.getFileName().toString(),folder.resolve("runs"));
        }
        entries.put("counter",counter);
        var rows=new JsonArray();
        for(var entry:entries.entrySet()) {
            var recorded=Run.read(entry.getValue());
            var recomputed=new Judge(recorded.bp,recorded.spec,recorded.raw).evaluate();
            Path dir=entry.getValue();
            if(!Files.isRegularFile(dir.resolve("report.json")))dir=dir.resolve(recorded.raw.get("runId").getAsString());
            var saved=Json.read(dir.resolve("report.json"));
            var differences=new ArrayList<String>();
            for(String key:List.of("runId","candidateId","designId","profileId","specId","planId",
                    "status","measurementOnly","timingSemantics","assertions","checks","diagnostics","ports",
                    "observedEdges","metrics","sampleCoverage","inputs","complete","uncovered","unexecuted","protocols",
                    "coverage","coverageTotals","unappliedActions","truthCoverage","obligations"))
                if(!Objects.equals(saved.get(key),recomputed.get(key)))differences.add(key);
            rows.add(obj("case",entry.getKey(),"runId",saved.get("runId"),"verdict",recomputed.get("status"),
                    "measurementOnly",recomputed.get("measurementOnly"),"differences",differences));
        }
        Json.write(output,obj("replayed",rows.size(),"records",rows));
        for(var e:rows)if(!e.getAsJsonObject().getAsJsonArray("differences").isEmpty())
            throw new AssertionError("Archived observations and judgment disagree "+e);
        System.out.println("Replayed "+rows.size()+" sealed judgments");
    }
    public static void main(String[] args) throws Exception {
        if(args[0].equals("--input")) {
            contactEvidence(Path.of(args[1]));
            Json.write(Path.of(args[2]),obj("count",observations.size(),"controls",observations));
            System.out.println("Verified three stimulus outcomes");
            return;
        }
        if(args.length>3)replay(Path.of(args[0]),Path.of(args[2]),Path.of(args[3]));
        timing(Path.of(args[0]));
        wires(Path.of(args[0]));
        pairing(Path.of(args[0]));
        triggerCases(Path.of(args[0]));
        if(args.length>2) {
            var source=Run.read(Path.of(args[2]));
            counter(Path.of(args[2]));
            cascade(source,12,21,"INSUFFICIENT","PASS");
            cascade(source,13,21,"COVERS","PASS");
            cascade(source,13,22,"COVERS","FAIL");
        }
        Json.write(Path.of(args[1]),obj("count",observations.size(),"controls",observations));
        System.out.println("Verified "+observations.size()+" controls");
    }
}
