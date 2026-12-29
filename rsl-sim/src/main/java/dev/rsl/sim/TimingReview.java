package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** Coverage is local to the frozen requirement. A different orientation, test,
 * candidate, or wider limit does not discharge a missing measurement. */
final class TimingReview {
    private final JsonArray requirements;
    private final List<JsonObject> checks=new ArrayList<>();
    private final Map<JsonObject,JsonArray> observations=new IdentityHashMap<>();
    private final Set<String> assessed=new HashSet<>(), emitted=new HashSet<>();
    final JsonArray protocols=new JsonArray(),uncovered=new JsonArray(),unexecuted=new JsonArray(),diagnostics=new JsonArray();
    private final Scenario spec;
    private final Blueprint bp;
    private final JsonObject raw;
    TimingReview(Blueprint bp,Scenario spec,JsonObject raw,JsonArray requirements) {
        this.bp=bp;this.spec=spec;this.raw=raw;this.requirements=requirements;
        for(var member:requirements) {
            JsonObject check=member.getAsJsonObject();
            if (!LatencyAudit.applies(check) && !text(check,"operation").equals("timing") && !ConnectionAudit.applies(check))continue;
            checks.add(check);observations.put(check,new JsonArray());
        }
    }
    static boolean required(Scenario spec) {
        if(!rows(spec.conditions(),"coverage").isEmpty())return true;
        for(var item:rows(spec.dependencies(),"obligations")) {
            var check=item.getAsJsonObject();
            if (LatencyAudit.applies(check) || Set.of("timing","startup","transfer").contains(text(check,"operation")))return true;
        }
        return false;
    }

    void observe(Scenario.Trial trial,JsonObject actual) {
        if(checks.isEmpty())return;
        assessed.add(trial.id());
        var trace=new TimingTrace(bp,spec,raw,actual,trial);
        var audit=new LatencyAudit(trace,requirements,protocols);
        var clock=new ClockAudit(trace,requirements);
        var connections=new ConnectionAudit(trace,requirements);
        for(var check:checks) {
            JsonObject proof;
            try {
                proof=LatencyAudit.applies(check)?audit.evaluate(check):ConnectionAudit.applies(check)?
                        connections.evaluate(check):clock.evaluate(check);
            } catch(Gap missing) {
                proof=obj("trial",trial.id(),"status","INCONCLUSIVE","code","TIMING_GAP","message",missing.getMessage());
            } catch(IllegalArgumentException | ArithmeticException | Contradiction err) {
                proof=obj("trial",trial.id(),"status","ERROR","code","TIMING_CONTRACT","message",err.getMessage());
            }
            observations.get(check).add(proof);
        }
    }
    void finish() {
        for(var check:checks) {
            var results=observations.get(check);
            int triggers=0,missing=0;
            boolean connection=ConnectionAudit.applies(check);
            int minimum=number(check,"minimumTriggers",connection?0:1);
            var status=Judge.Status.PASS;
            for(var trial:spec.trials())if(!assessed.contains(trial.id())) {
                missing++;
                results.add(obj("trial",trial.id(),"status","UNEXECUTED","code","PREREQUISITE_NOT_VERIFIED"));
            }
            for(var item:results) {
                var proof=item.getAsJsonObject();
                String actual=text(proof,"status");
                triggers+=number(proof,"triggerCount",0);
                if(actual.equals("PASS"))continue;
                if(actual.equals("UNEXECUTED")) {
                    status=status.merge(Judge.Status.INCONCLUSIVE);
                    continue;
                }
                if(actual.equals("UNCOVERED"))continue;
                status=status.merge(Judge.Status.valueOf(actual));
                var identity=obj("trial",proof.get("trial"),"operation",check.get("operation"),
                        "code",proof.get("code"),"group",proof.get("group"),"clock",check.get("clock"),
                        "firstViolationGt",proof.get("firstViolationGt"),"limitGt",check.get("limitGt"),
                        "window",check.get("windowGt"),"reason",proof.get("message"),"port",proof.get("port"));
                if(!emitted.add(identity.toString()))continue;
                var diag=obj("trial",proof.get("trial"),"stage","timing","status",actual,"code",proof.get("code"),
                        "requirement",check.get("id"),"source",check.get("source"),"basis","observations.json#trials/samples, events",
                        "responsibility",proof.has("responsibility")?text(proof,"responsibility"):switch(actual) {
                            case "FAIL" -> "candidate"; case "ERROR" -> "test"; default -> "evidence";
                        });
                for(String field:List.of("group","protocolId","firstViolationGt","firstViolationPhase","triggerGt",
                        "deadlineGt","latencyGt","responseGt","observedLatencyGt","port","message","clock","edge",
                        "sourcePath","destinationPath","launchClock","receiverClock","keyEvidence","observedTriggers"))
                    if(proof.has(field))diag.add(field,proof.get(field));
                for(String field:List.of("limitGt","sourcePath","destinationPath","comparison"))
                    if(check.has(field))diag.add(field,check.get(field));
                diagnostics.add(diag);
            }
            boolean covered=triggers>=minimum;
            if(!covered && status==Judge.Status.PASS) {
                uncovered.add(obj("id",check.get("id"),"source",check.get("source"),"operation",check.get("operation"),
                        "triggerCount",triggers,"minimum",minimum,"code","NO_TRIGGER"));
                status=Judge.Status.INCONCLUSIVE;
            }
            if(connection) {
                check.add("layoutStatus",check.get("status"));
                check.addProperty("receiverStatus",status.name());
            }
            check.add("coverage",obj("triggerCount",triggers,"minimum",minimum,"covered",covered,"unexecuted",missing));
            check.add("trials",results);
            check.addProperty("status",status.name());
            check.addProperty("basis","observations.json#trials/samples, events");
        }
    }
}
