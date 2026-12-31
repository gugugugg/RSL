package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.Check;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Observe the frozen assertions with the ordinary assertion reader. Only the
 * external contact stream is available, never a complete native event stream. */
final class CircuitChecks {
    private final Scenario.Trial trial;
    private final Blueprint bp;
    private final ActionValues values;
    private final TrialChecks body;
    private final Map<Integer,List<Integer>> setupDue=new HashMap<>(), bodyDue=new HashMap<>();
    private final JsonArray setupSamples=new JsonArray();
    private final JsonObject[] results;
    private final int assertions;
    private int matches,mismatches,unresolved,reports,missingReports;
    private JsonObject firstMismatch,firstUncovered,inputProblem;
    private final JsonArray nativeOnly=new JsonArray();
    private static final Set<String> WORLD=Set.of("singleRise","rise","fall","ordered","atEvent",
            "quantity","entityCount","stateAt","blockAt","loaded","blockTicking","entityTicking","logistics");

    CircuitChecks(Blueprint bp,Scenario spec,ActionValues values) {
        this.bp=bp;
        this.values=values;
        trial=spec.trials().getFirst();
        body=new TrialChecks(bp,trial,new JsonObject(),new JsonObject(),values,false);
        results=new JsonObject[trial.checks().size()];
        int count=0;
        for(int i=0;i<results.length;i++) {
            var check=trial.checks().get(i);
            if(!"report".equals(check.mode()))count++;
            var due=setup(check)?setupDue:bodyDue;
            due.computeIfAbsent(Math.addExact(check.gt(),check.window()),k->new ArrayList<>()).add(i);
        }
        assertions=count;
        for(var item:spec.obligations(bp)) {
            var check=item.getAsJsonObject();
            if("PASS".equals(text(check,"status")) && !"WORLD".equals(text(check,"rule")))continue;
            var row=obj("reason","NATIVE_OBLIGATION");
            copy(check,row,"id","scope","operation","rule","part","path","position","clock","source");
            nativeOnly.add(row);
        }
        if(bp.metadata().has("logic"))nativeOnly.add(obj("reason","NATIVE_INITIAL_STATE","operation","initialPower"));
    }

    int assertionCount() { return assertions; }

    private static String text(JsonObject row,String key) {
        return row.has(key) && row.get(key).isJsonPrimitive()?row.get(key).getAsString():"";
    }
    private static void copy(JsonObject src,JsonObject dest,String... fields) {
        for(String field:fields)if(src.has(field))dest.add(field,src.get(field));
    }
    private static boolean setup(Check check) { return "setup".equals(check.source().reason()); }
    private static String unsupported(JsonElement item) {
        if(item.isJsonObject()) {
            var node=item.getAsJsonObject();
            if(WORLD.contains(text(node,"op")))return text(node,"op");
            for(var entry:node.entrySet()) {
                var reason=unsupported(entry.getValue());
                if(reason!=null)return reason;
            }
        } else if(item.isJsonArray())for(var child:item.getAsJsonArray()) {
            var reason=unsupported(child);
            if(reason!=null)return reason;
        }
        return null;
    }

    void sample(boolean preparing,int gt,String phase,Map<String,Integer> levels) {
        if(preparing) {
            if(!setupDue.isEmpty())setupSamples.add(obj("gt",gt,"phase",phase,"values",levels));
        } else body.timeline().sample(gt,phase,levels);
    }

    List<Integer> due(boolean preparing,int gt) {
        return (preparing?setupDue:bodyDue).getOrDefault(gt,List.of());
    }

    TrialChecks reader(boolean preparing) {
        if(!preparing)return body;
        var samples=new JsonObject();
        samples.add("setupSamples",setupSamples);
        return new TrialChecks(bp,trial,new JsonObject(),samples,values,false);
    }

    private JsonObject header(int index) {
        var check=trial.checks().get(index);
        return obj("checkIndex",index,"trial",trial.id(),"stage",setup(check)?"setup":"timeline",
                "gt",check.gt(),"phase","post","mode",check.mode(),"source",check.source());
    }

    /** Windows can close out of order. Keep the first decisive post sample. */
    private static JsonObject earliest(JsonObject prior,JsonObject row) {
        if(prior==null)return row;
        int comparison=Integer.compare(prior.get("boundary").getAsInt(),row.get("boundary").getAsInt());
        if(comparison==0)comparison=Integer.compare(prior.get("checkIndex").getAsInt(),row.get("checkIndex").getAsInt());
        return comparison<=0?prior:row;
    }

    /** A request-only mismatch can invalidate a later output assertion. No
     * inferred circuit failure is allowed once the stimulus is questionable. */
    void evaluate(int index,TrialChecks judge,int boundary) {
        var check=trial.checks().get(index);
        var row=header(index);
        row.addProperty("boundary",boundary);
        var report=check.mode().equals("report");
        var exclusive=unsupported(check.expression());
        String classification;
        if(exclusive!=null) {
            row.addProperty("reason","NATIVE_OBSERVATION");
            row.addProperty("operation",exclusive);
            row.addProperty("evaluatedGt",check.gt()+check.window());
            classification="unresolved";
        } else {
            var trace=new ReadTrace();
            var result=judge.evaluate(check,trace);
            var detail=result.detail();
            for(var e:detail.entrySet())if(!e.getKey().equals("status"))row.add(e.getKey(),e.getValue());
            int earlier=check.gt()+check.window()-detail.get("evaluatedGt").getAsInt();
            if(earlier>0)row.addProperty("boundary",boundary-2*earlier);
            var diag=result.diagnostic();
            if(diag!=null)copy(diag,row,"code","message","firstViolationGt","expectedGt","observedGt",
                    "port","observedPhase","requestedPhase","edgeKind","firstViolationIntervalGt");
            if(!row.has("port") && result.ports().size()==1)row.addProperty("port",result.ports().iterator().next());
            if(result.edge()!=null) {
                var edge=result.edge();
                copy(edge,row,"port","requestedPhase");
                if(edge.has("expected"))row.add("expectedGt",edge.get("expected"));
                if(edge.has("gt"))row.add("observedGt",edge.get("gt"));
                if(edge.has("phase"))row.add("observedPhase",edge.get("phase"));
            }
            var comparisons=new JsonArray();
            for(var c:trace.comparisons)comparisons.add(ComparisonFacts.describe(c));
            if(!comparisons.isEmpty())row.add("comparisons",comparisons);
            if(comparisons.size()==1 && trace.comparisons.getFirst().expression().equals(check.expression()))
                copy(comparisons.get(0).getAsJsonObject(),row,"actual","expected");
            if(!row.has("expected")) {
                if(!report)row.addProperty("expected",true);
                if(trace.value!=null)row.add("actual",ComparisonFacts.value(trace.value));
            } else if(!row.has("actual"))row.add("actual",JsonNull.INSTANCE);
            boolean input=diag!=null && "TEST_INPUT".equals(text(diag,"code"));
            classification=switch(result.status()) {
                case PASS -> "match";
                case FAIL -> "mismatch";
                default -> input?"mismatch":"unresolved";
            };
            if(input) {
                row.addProperty("inputMismatch",true);
                inputProblem=earliest(inputProblem,row);
            } else if(inputProblem!=null && !report && !result.ports().isEmpty() &&
                    result.ports().stream().anyMatch(this::output)) {
                classification="unresolved";
                row.addProperty("reason","INPUT_DEPENDENCY");
                row.add("inputCheck",inputProblem.get("checkIndex"));
                row.remove("code");
            }
        }
        if(report) {
            row.addProperty("preview",classification.equals("unresolved")?"unresolved":"read");
            if(classification.equals("unresolved")) {
                missingReports++;
                firstUncovered=earliest(firstUncovered,row);
            } else reports++;
        } else {
            row.addProperty("preview",classification);
            switch(classification) {
                case "match" -> matches++;
                case "mismatch" -> {
                    mismatches++;
                    firstMismatch=earliest(firstMismatch,row);
                }
                default -> {
                    unresolved++;
                    firstUncovered=earliest(firstUncovered,row);
                }
            }
        }
        results[index]=row;
    }

    private boolean output(String port) {
        return Signals.channels(bp,port).stream().anyMatch(p->!"input".equals(p.direction()));
    }

    void publish(JsonObject out,JsonObject coverage,boolean last) {
        int pending=assertions-matches-mismatches-unresolved;
        out.addProperty("match",matches);
        out.addProperty("mismatch",mismatches);
        out.addProperty("unresolved",unresolved);
        out.addProperty("unreached",pending);
        if(firstMismatch!=null)out.add("firstMismatch",firstMismatch);
        if(inputProblem!=null)out.add("firstInputMismatch",inputProblem);
        if(firstUncovered!=null)out.add("firstUncovered",firstUncovered);
        var counters=obj("total",assertions,"compared",matches+mismatches,
                "match",matches,"mismatch",mismatches,"unresolved",unresolved,"unreached",pending);
        if(assertions==0)counters.addProperty("reason","NO_ASSERTIONS");
        else if(matches+mismatches==0)counters.addProperty("reason","NO_COMPARABLE_ASSERTIONS");
        coverage.add("assertions",counters);
        int reportCount=results.length-assertions;
        coverage.add("reports",obj("total",reportCount,"read",reports,"unresolved",missingReports,
                "unreached",reportCount-reports-missingReports));
        coverage.add("nativeOnly",nativeOnly);
        var checks=new JsonArray();
        var readings=new JsonArray();
        for(int i=0;i<results.length;i++) {
            var row=results[i];
            if(row==null) {
                if(!last)continue;
                row=header(i);
                row.addProperty("preview","unreached");
                if(!out.has("firstUncovered"))out.add("firstUncovered",row);
            }
            ("report".equals(trial.checks().get(i).mode())?readings:checks).add(row);
        }
        if(!out.has("firstUncovered") && !nativeOnly.isEmpty())out.add("firstUncovered",nativeOnly.get(0));
        out.add("checks",checks);
        out.add("reports",readings);
    }
}
