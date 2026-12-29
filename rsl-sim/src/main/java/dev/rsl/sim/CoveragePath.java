package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Scenario;
import dev.rsl.core.Scenario.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** The compiler freezes each branch's guard in inputPolicy. Only an executed
 * assertion under the opposite guard can cover an uncovered(tag) statement. */
final class CoveragePath {
    private CoveragePath() {}
    private static JsonObject negation(JsonObject node) {
        return node!=null && ("!".equals(text(node,"op")) || "unary".equals(text(node,"op"))
                && "!".equals(text(node,"operator")))?node.getAsJsonObject("arg"):null;
    }
    private static boolean opposite(JsonObject a,JsonObject b) {
        if(a==null || b==null)return false;
        if(a.equals(negation(b))||b.equals(negation(a)))return true;
        if(!text(a,"op").equals("&&") || !text(b,"op").equals("&&"))return false;
        return a.get("left").equals(b.get("left")) && opposite(a.getAsJsonObject("right"),b.getAsJsonObject("right"));
    }
    /** The scope names the frozen installation and the actual instance poses.
     * Keep the failed check and missing evidence in the independent trial verdicts. */
    static JsonObject scope(Scenario spec,Blueprint bp) {
        var poses=new JsonArray();
        for(var item:rows(bp.metadata().getAsJsonObject("traceData"),"transforms")) {
            var pose=item.getAsJsonObject();
            poses.add(obj("instance",pose.get("instance"),"part",pose.get("part"),"transform",pose.get("worldTransform")));
        }
        return obj("specId",spec.specId(),"candidateId",bp.candidateId(),"environment",spec.environment(),
                "mounts",spec.mounts(),"poses",poses);
    }
    private record Key(String tag,JsonElement source,JsonElement checks,JsonElement scope,int minimum) {}
    static JsonArray totals(Map<String,JsonArray> history) {
        var groups=new LinkedHashMap<Key,JsonArray>();
        history.forEach((tag,observations)->{
            for(var item:observations) {
                var row=item.getAsJsonObject();
                var key=new Key(tag,row.get("source"),row.get("checks"),row.get("scope"),number(row,"minimum",1));
                groups.computeIfAbsent(key,k->new JsonArray()).add(row);
            }
        });
        var totals=new JsonArray();
        groups.forEach((key,observations)->{
            int count=0;
            for(var item:observations)if(text(item.getAsJsonObject(),"status").equals("TRIGGERED"))count++;
            var row=obj("tag",key.tag(),"source",key.source(),"scope",key.scope(),"checks",key.checks(),
                    "minimum",key.minimum(),"triggered",count,"met",count>=key.minimum(),"observations",observations);
            if(count<key.minimum())row.addProperty("code",count==0?"NO_TRIGGER":"INSUFFICIENT_TRIGGERS");
            totals.add(row);
        });
        return totals;
    }
    static JsonArray read(Scenario spec,Blueprint bp,Trial frozen,Trial executed,JsonObject actual) {
        var result=new JsonArray();
        JsonObject policy=spec.dependencies().getAsJsonObject("inputPolicy");
        if(policy==null || !policy.has("trials"))return result;
        var task=policy.getAsJsonObject("trials").getAsJsonObject(frozen.id());
        var script=task==null?null:task.getAsJsonObject("script");
        for(String phase:List.of("setup","timeline")) {
            var list=rows(script,phase);
            for(var e:list) {
                var step=e.getAsJsonObject();
                if(!step.has("action"))continue;
                var action=frozen.actions().get(number(step,"action"));
                if(!action.kind().equals("uncovered"))continue;
                var trigger=step.getAsJsonObject("when");
                var indices=new ArrayList<Integer>();
                for(var sibling:list) {
                    var clause=sibling.getAsJsonObject();
                    if(!opposite(trigger,clause.getAsJsonObject("when")))continue;
                    for(var index:rows(clause,"checks"))if(!frozen.checks().get(index.getAsInt()).mode().equals("report"))
                        indices.add(index.getAsInt());
                }
                var label=action.port();
                var binding=obj("tag",label,"trial",frozen.id(),"source",action.source(),"phase",phase,
                        "environment",spec.environment(),"scope",scope(spec,bp),"minimum",number(action.data(),"minimum",1),
                        "checks",indices,"inactiveWhen",trigger);
                var negative=executed.actions().stream().filter(a->a.kind().equals("uncovered") && a.port().equals(label)
                        && a.source().equals(action.source())).findFirst();
                if(negative.isPresent()) {
                    int gt=negative.get().gt();
                    binding.addProperty("gt",gt);
                    boolean observed=rows(actual,"uncovered").asList().stream().map(JsonElement::getAsJsonObject)
                            .anyMatch(row->label.equals(text(row,"tag")) && number(row,"gt",Integer.MIN_VALUE)==gt
                                    && Objects.equals(row.get("source"),binding.get("source")));
                    binding.addProperty("status",observed?"UNCOVERED":"INCONCLUSIVE");
                } else {
                    boolean evaluated=!indices.isEmpty() && indices.stream().allMatch(i->
                            executed.checks().stream().anyMatch(c->c.source().equals(frozen.checks().get(i).source())) &&
                            rows(actual,"skipped").asList().stream().map(JsonElement::getAsJsonObject)
                                    .noneMatch(skip->number(skip,"check",-1)==i));
                    binding.addProperty("status",evaluated?"TRIGGERED":"UNEXECUTED");
                }
                result.add(binding);
            }
        }
        return result;
    }
}
