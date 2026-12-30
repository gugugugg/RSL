package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** Re-evaluate the original checks using the sealed samples, including post of the
 * last setup batch. A successful eventual check stops reading at its first match. */
final class TrialChecks {
    record Result(Judge.Status status, JsonObject detail, JsonObject diagnostic,Set<String> ports,JsonObject edge) {}
    private final Blueprint bp;
    private final Scenario.Trial plan;
    private final AssertionRead setup, timeline;
    private final int sampleCount;

    TrialChecks(Blueprint bp,Scenario.Trial trial,JsonObject raw,JsonObject actual, ActionValues values,boolean eventCoverage) {
        this.bp=bp; plan=trial;
        setup=new AssertionRead(bp,values);
        timeline=new AssertionRead(bp,values);
        setup.setup(true); setup.baseline(-trial.warmup());
        timeline.setup(false);
        sampleCount=populate(timeline,rows(actual,"samples"),rows(raw,"spatialSamples"));
        populate(setup,rows(actual,"setupSamples"),rows(actual,"setupSpatial"));
        for(var read:List.of(setup,timeline)) {
            read.eventsComplete(eventCoverage && raw.has("eventCounts"));
            for(var row:rows(actual,"events"))read.event(row.getAsJsonObject());
        }
    }
    private int populate(AssertionRead read,JsonArray samples,JsonArray probes) {
        int count=0;
        for(var e:samples) {
            var row=e.getAsJsonObject();
            int gt=number(row,"gt");
            var map=new LinkedHashMap<String,Integer>();
            if(row.has("values")) for(var value:row.getAsJsonObject("values").entrySet())
                if(!value.getValue().isJsonNull())map.put(value.getKey(),value.getValue().getAsInt());
            read.sample(gt,text(row,"phase"),map);
            if(gt>=0)count++;
        }
        for(var e:probes) {
            var row=e.getAsJsonObject();
            if(row.has("trial") && !text(row,"trial").equals(plan.id())) continue;
            read.spatial(number(row,"gt"),text(row,"phase"),row);
        }
        return count;
    }

    AssertionRead timeline() { return timeline; }

    JsonObject completeness() {
        long required=2L*(1L+plan.duration());
        return obj("trial",plan.id(),"timelineBoundaries",sampleCount,"expectedBoundaries",required,
                "complete",sampleCount==required,"eventStreamComplete",timeline.eventsComplete());
    }
    private boolean input(String name) {
        var channels=Signals.channels(bp,name);
        return !channels.isEmpty() && channels.stream().allMatch(p->p.direction().equals("input"));
    }
    Result evaluate(Scenario.Check check,ReadTrace capture) {
        boolean preparing="setup".equals(check.source().reason());
        var read=preparing?setup:timeline;
        if(capture==null)return evaluate(check,read,preparing,null);
        read.observeWith(capture);
        try { return evaluate(check,read,preparing,capture); }
        finally { read.observeWith(null); }
    }
    private Result evaluate(Scenario.Check check,AssertionRead read,boolean preparing,ReadTrace capture) {
        var expression=check.expression();
        boolean eventually=check.mode().equals("eventually");
        int start=eventually?number(expression,"eventStartGt",check.gt()):preparing?-plan.warmup():0;
        int consumed=eventually?number(expression,"cursorSeq",0):0;
        read.cursor(consumed);read.start(start);
        boolean report=check.mode().equals("report");
        int deadline=Math.addExact(eventually?start:check.gt(),check.window());
        int tick=check.mode().equals("always")?Math.addExact(check.gt(),1):Math.min(check.gt(),deadline);
        var seen=new LinkedHashSet<String>();
        AssertionRead.Result chosen=null,missing=null;
        int missedAt=tick;
        while(true) {
            if(capture!=null)capture.begin(tick);
            var outcome=eventually?read.evaluateEventually(expression,tick,"post"):read.evaluateAt(expression,tick,"post");
            if(capture!=null)capture.finish(outcome);
            seen.addAll(outcome.ports());
            chosen=outcome;
            if(outcome.status().equals("ERROR") || report)break;
            if(outcome.status().equals("INCONCLUSIVE")) {
                if(missing==null) { missing=outcome;missedAt=tick; }
            } else if(eventually==outcome.status().equals("PASS"))break;
            if(tick>=deadline) {
                if(missing!=null) {chosen=missing;tick=missedAt;}
                break;
            }
            tick++;
        }
        if(capture!=null)capture.select(tick,chosen.value());
        var status=Judge.Status.valueOf(chosen.status());
        boolean effect=eventually && expression.has("inputEffect") && expression.get("inputEffect").getAsBoolean();
        boolean ineffective=effect && status==Judge.Status.FAIL;
        var edge=chosen.edge();
        var detail=obj("trial",plan.id(),"gt",check.gt(),"phase","post","stage",preparing?"setup":"timeline",
                "source",check.source(),"evaluatedGt",tick,"mode",check.mode(),"ports",seen);
        if(report) {
            detail.add("value",Json.GSON.toJsonTree(chosen.value()));
            if(status==Judge.Status.FAIL)status=Judge.Status.PASS;
        } else {
            if(ineffective || status==Judge.Status.FAIL && !seen.isEmpty() && seen.stream().allMatch(this::input))status=Judge.Status.ERROR;
            detail.addProperty("status",status.name());
            detail.addProperty("window",check.window());
            if(eventually || check.mode().equals("always"))detail.addProperty("deadlineGt",deadline);
        }
        if(chosen.gap()!=null)detail.addProperty("message",chosen.gap());
        if(!chosen.queries().isEmpty())detail.add("queries",chosen.queries());
        if(edge!=null)detail.add("edge",edge);
        if(chosen.matchedSeq()!=null)detail.addProperty("matchedSeq",chosen.matchedSeq());
        if(eventually && expression.has("cursorSeq")) {
            detail.addProperty("cursorSeq",consumed);detail.addProperty("eventStartGt",start);
        }
        if(effect) {
            detail.addProperty("inputEffect",true);
            detail.add("inputAction",expression.get("inputAction"));
            detail.addProperty("requestGt",start);
            detail.addProperty("requestSeq",consumed);
            if(status==Judge.Status.PASS) {
                detail.addProperty("effectiveGt",tick);
                if(chosen.matchedSeq()!=null)detail.addProperty("effectiveSeq",chosen.matchedSeq());
            }
        }
        if(status==Judge.Status.PASS)return new Result(status,detail,null,seen,edge);
        String code=switch(status) {
            case ERROR -> ineffective?"INPUT_NOT_EFFECTIVE":chosen.status().equals("ERROR")?"TEST_EVALUATION":"TEST_INPUT";
            case FAIL -> "ASSERTION_FAILED";
            default -> "MISSING_DATA";
        };
        var diag=obj("trial",plan.id(),"status",status,"code",code,"source",check.source(),"ports",seen,"evaluatedGt",tick);
        if(effect) {
            diag.add("inputAction",expression.get("inputAction"));
            diag.addProperty("requestGt",start);
            diag.addProperty("requestSeq",consumed);
            diag.addProperty("deadlineGt",deadline);
            if(ineffective) {
                diag.addProperty("firstViolationGt",deadline);
                diag.addProperty("message","激励在生效期限内没有得到确认");
            }
        }
        if(chosen.gap()!=null)diag.addProperty("message",chosen.gap());
        if(status==Judge.Status.FAIL || code.equals("TEST_INPUT")) {
            if(chosen.firstViolationGt()!=null)diag.addProperty("firstViolationGt",chosen.firstViolationGt());
            if(edge!=null && !code.equals("TEST_INPUT")) {
                if("DEADLINE_ELAPSED".equals(text(edge,"independentProof")))
                    diag.addProperty("code","TIMING_DEADLINE");
                else if(edge.has("independentProof")) {
                    diag.addProperty("code","TIMING_INTERVAL");
                    diag.add("firstViolationIntervalGt",obj("from",edge.get("earliestGt"),"to",edge.get("latestGt")));
                } else if(!edge.has("gt"))diag.addProperty("code","NO_EDGE");
                else if("FAIL".equals(text(edge,"prerequisite")))diag.addProperty("code","TIMING_PHASE");
                else if(edge.has("expected")) {
                    int d=Integer.compare(number(edge,"gt"),number(edge,"expected"));
                    diag.addProperty("code",d>0?"TIMING_LATE":d<0?"TIMING_EARLY":"TIMING_EXCLUDED");
                }
                if(edge.has("expected"))diag.add("expectedGt",edge.get("expected"));
                if(edge.has("gt"))diag.add("observedGt",edge.get("gt"));
                diag.add("port",edge.get("port"));
                diag.add("assertionSource",diag.remove("source"));
                if(edge.has("phase"))diag.add("observedPhase",edge.get("phase"));
                if(edge.has("requestedPhase"))diag.add("requestedPhase",edge.get("requestedPhase"));
                diag.add("edgeKind",edge.get("kind"));
                diag.addProperty("sourceStatus","UNKNOWN");
            }
        }
        return new Result(status,detail,diag,seen,edge);
    }
}
