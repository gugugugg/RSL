package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.project.Project;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Resolve a recorded failure to one editable control. A failed precondition is not a machine fault. */
final class Diagnosis {
    private Diagnosis() {}
    private record Level(String port,boolean expected) {}
    private static Level level(JsonObject e) {
        String op=str(e,"op","");
        if (op.equals("value") && e.has("port")) return new Level(require(e,"port"),true);
        if (op.equals("unary") && "!".equals(str(e,"operator",""))) {
            var inner=level(e.getAsJsonObject("arg"));
            if (inner!=null) return new Level(inner.port,!inner.expected);
        }
        if (Set.of("==","!=").contains(str(e,"operator","")) && e.has("left") && e.has("right")) {
            var left=e.getAsJsonObject("left");
            var right=e.getAsJsonObject("right");
            if (left.has("value") && !right.has("value")) {var tmp=left;left=right;right=tmp;}
            var inner=level(left);
            if (inner!=null && right.has("value") && right.get("value").isJsonPrimitive()
                    && right.getAsJsonPrimitive("value").isBoolean()) {
                boolean expected=right.get("value").getAsBoolean()==inner.expected;
                return new Level(inner.port,"==".equals(str(e,"operator",""))==expected);
            }
        }
        return null;
    }
    static void enrich(JsonObject verified,Blueprint bp,Path run) throws IOException {
        if (!verified.has("diagnostics")) return;
        for (var item:verified.getAsJsonArray("diagnostics")) {
            var d=item.getAsJsonObject();
            if (!"ASSERTION_FAILED".equals(str(d,"code","")) || !d.has("source")
                    || !"candidate".equals(str(d,"responsibility","candidate")) || !d.has("evaluatedGt")) continue;
            Path dir=d.has("memberRunId")?run.resolveSibling(require(d,"memberRunId")):run;
            var scenario=Json.read(dir.resolve("scenario.json"),Scenario.class);
            String trial=str(d,"trial","");
            var check=scenario.trials().stream().filter(t->t.id().equals(trial)).flatMap(t->t.checks().stream())
                    .filter(c->Json.GSON.toJsonTree(c.source()).equals(d.get("source"))).findFirst();
            if (check.isEmpty() || !"instant".equals(check.get().mode())) continue;
            Level goal=level(check.get().expression());
            if (goal==null) continue;
            var port=bp.port(goal.port);
            if (!port.direction().equals("output") || !"Signal<Bool>".equals(port.type())) continue;
            var cell=bp.cell(port.part(),port.pos()).orElse(null);
            if (cell==null) continue;
            var props=List.of("powered","lit").stream().filter(s->cell.sources().containsKey(s)
                    && Set.of("true","false").contains(cell.state().getOrDefault(s,""))).toList();
            if (props.size()!=1) continue;
            String key=props.getFirst();
            int gt=d.get("evaluatedGt").getAsInt();
            var raw=ObservationJson.read(dir.resolve("observations.json"));
            Integer measured=null;
            for (var trialNode:raw.getAsJsonArray("trials")) {
                var record=trialNode.getAsJsonObject();
                if (!trial.equals(str(record,"id",""))) continue;
                for (var tick:record.getAsJsonArray("samples")) {
                    var sample=tick.getAsJsonObject();
                    if (sample.get("gt").getAsInt()!=gt || !"post".equals(str(sample,"phase",""))) continue;
                    JsonObject signals=sample.getAsJsonObject("values");
                    if (signals!=null && signals.has(goal.port) && !signals.get(goal.port).isJsonNull())
                        measured=signals.get(goal.port).getAsInt();
                }
            }
            if (measured==null || (measured>0)==goal.expected || (measured>0)!=Boolean.parseBoolean(cell.state().get(key))) continue;
            var source=cell.sources().get(key);
            d.add("assertionSource",d.remove("source"));
            d.add("source",Json.GSON.toJsonTree(source));
            d.addProperty("sourceStatus","KNOWN");
            d.addProperty("property",key);
            d.addProperty("port",goal.port);
            d.addProperty("observedLevel",measured);
            d.addProperty("expectedLevel",goal.expected?15:0);
            d.addProperty("repairKind","BOOLEAN_PROPERTY");
            if (!d.has("firstViolationGt")) d.addProperty("firstViolationGt",gt);
            d.add("probeWorld",Json.GSON.toJsonTree(Installation.of(bp,scenario).world(port.part(),port.pos())));
        }
    }

    static boolean diverged(JsonObject verified) {
        var branch=verified.getAsJsonObject("branch");
        return branch!=null&&("DIVERGED".equals(str(branch,"comparison",""))||
                "FAIL".equals(str(branch,"recoveryStatus","")));
    }

    static String blocking(JsonObject verified) {
        if(diverged(verified))return "EXECUTOR_FAILURE";
        var status=str(verified,"status","MEASURE");
        for (var node:verified.getAsJsonArray("diagnostics")) {
            var d=node.getAsJsonObject();
            switch (str(d,"responsibility","")) {
                case "runner","engine" -> {return "EXECUTOR_FAILURE";}
                case "environment" -> {return "UNMET_ENVIRONMENT";}
                case "input","test" -> {return "INVALID_STIMULUS";}
                case "evidence" -> {return "INSUFFICIENT_EVIDENCE";}
            }
        }
        return switch(status) {
            case "FAIL" -> null;
            case "INCONCLUSIVE","NOT_VERIFIED","HISTORICAL" -> "INSUFFICIENT_EVIDENCE";
            case "ERROR" -> "EXECUTOR_FAILURE";
            default -> "NO_MACHINE_FAILURE";
        };
    }
    record Proposal(JsonObject change,JsonObject cause,String stop) {}
    private static Proposal no(String reason) { return new Proposal(null,null,reason); }
    static Proposal choose(JsonObject report,Blueprint bp,Project project,JsonObject args) {
        String blocked=blocking(report);
        if (blocked!=null) return no(blocked);
        var authorized=new LinkedHashSet<>(project.editableParameters());
        if (args.has("authorization") && args.getAsJsonObject("authorization").has("paths"))
            authorized.retainAll(strings(args.getAsJsonObject("authorization"),"paths"));
        String reason="NO_AUTHORIZED_IMPLEMENTATION";
        for (var item:report.getAsJsonArray("diagnostics")) {
            var d=item.getAsJsonObject();
            boolean timing=Set.of("TIMING_LATE","TIMING_EARLY").contains(str(d,"code",""))
                    && d.has("upstreamWorld") && d.has("observedGt") && d.has("expectedGt");
            boolean flag="BOOLEAN_PROPERTY".equals(str(d,"repairKind",""));
            if ((!flag && !timing) || !d.has("source")) continue;
            String path=str(d.getAsJsonObject("source"),"path","");
            if (!authorized.contains(path)) {reason="NOT_AUTHORIZED";continue;}
            String key=flag?require(d,"property"):"delay";
            var matched=bp.cells().stream().filter(c->c.sources().containsKey(key) && c.sources().get(key).path().equals(path)).toList();
            if (matched.size()!=1) {reason="SHARED_PARAMETER";continue;}
            var cell=matched.getFirst();
            String old=cell.state().get(key);
            String value;
            if (flag) {
                boolean expected=d.get("expectedLevel").getAsInt()>0;
                if (Boolean.parseBoolean(old)==expected) return no("NO_FEASIBLE_CHANGE");
                value=Boolean.toString(expected);
            } else {
                int current=Integer.parseInt(old),actual=d.get("observedGt").getAsInt(),expected=d.get("expectedGt").getAsInt();
                if (actual<0 || expected<0) return no("MISSING_EDGE");
                int delta=expected-actual;
                if (delta%2!=0) return no("NO_FEASIBLE_CHANGE");
                int next=current+delta/2;
                if (next<1 || next>4 || next==current) return no("NO_FEASIBLE_CHANGE");
                value=next+"rt";
            }
            return new Proposal(obj("path",path,"value",value),d,null);
        }
        return no(reason);
    }
}
