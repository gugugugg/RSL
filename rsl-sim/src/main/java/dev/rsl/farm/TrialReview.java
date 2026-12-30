package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Reinterpret the frozen assertion over evidence. Online feedback supplies boundaries, never truth. */
public final class TrialReview {
    private TrialReview() {}
    private static final List<String> SEVERITY=List.of("PASS","INCONCLUSIVE","FAIL","ERROR");

    public static boolean handles(Scenario.Check check) { return contains(check.expression()); }
    private static boolean contains(JsonElement node) {
        if(node==null) return false;
        if(node.isJsonObject()) {
            var o=node.getAsJsonObject();
            if(o.has("op") && o.get("op").isJsonPrimitive() && o.get("op").getAsString().equals("logistics")) return true;
            for(var e:o.entrySet()) if(contains(e.getValue()))return true;
        } else if(node.isJsonArray()) for(var e:node.getAsJsonArray())if(contains(e))return true;
        return false;
    }
    private static int integer(JsonObject o,String key,int fallback) {
        return o!=null && o.has(key)?o.get(key).getAsInt():fallback;
    }
    private static int naturalStart(JsonElement node,JsonObject history) {
        if(node==null || !node.isJsonObject())return Integer.MAX_VALUE;
        var expr=node.getAsJsonObject();
        if(expr.has("name") && expr.get("name").isJsonPrimitive() && expr.get("name").getAsString().equals("naturalSpawns")) {
            var subscriptions=history.getAsJsonObject("subscriptions");
            if(subscriptions!=null && expr.has("subscription")) {
                var subscription=subscriptions.getAsJsonObject(expr.get("subscription").getAsString());
                return integer(subscription,"fromGt",0);
            }
            return integer(expr,"fromGt",0);
        }
        int earliest=Integer.MAX_VALUE;
        for(String key:List.of("source","left","right","arg","expression"))
            earliest=Math.min(earliest,naturalStart(expr.get(key),history));
        return earliest;
    }
    /** A declared observer must have evidence for the entire measured interval.
     * An explicit departure is known and retains the full denominator. */
    private static JsonArray missingParticipation(JsonObject raw,Scenario scenario,String trial,
                                                   JsonArray clauses,JsonObject history) {
        var missing=new JsonArray();
        if(history==null || !scenario.conditions().has("naturalSpawning") ||
                !scenario.conditions().get("naturalSpawning").getAsBoolean())return missing;
        int from=Integer.MAX_VALUE,through=0;
        for(var e:clauses) {
            var clause=e.getAsJsonObject();
            int start=naturalStart(clause.get("expression"),history);
            if(start==Integer.MAX_VALUE)continue;
            from=Math.min(from,start+1);
            through=Math.max(through,integer(clause,"deadlineGt",0));
        }
        through=Math.min(through,integer(history,"completedGt",through));
        if(from>through)return missing;
        for(String field:scenario.conditions().keySet())if(field.startsWith("player.")) {
            String player=field.substring("player.".length());
            int cursor=from;
            if(raw!=null && raw.has("playerParticipation"))for(var e:raw.getAsJsonArray("playerParticipation")) {
                var row=e.getAsJsonObject();
                if(!row.has("name") || !player.equals(row.get("name").getAsString()) ||
                        row.has("trial") && !trial.equals(row.get("trial").getAsString()))continue;
                if(!row.has("status") || !Set.of("PARTICIPATED","NOT_SELECTED","INELIGIBLE")
                        .contains(row.get("status").getAsString()))continue;
                int begin=integer(row,"fromGt",0),end=integer(row,"toGt",0);
                if(end<cursor || begin>through)continue;
                if(cursor<begin)missing.add(obj("player",player,"fromGt",cursor,"toGt",begin-1));
                cursor=end+1;
            }
            if(cursor<=through)missing.add(obj("player",player,"fromGt",cursor,"toGt",through));
        }
        return missing;
    }

    private static void participation(Blueprint bp,Scenario scenario,JsonObject actual,JsonObject raw,
                                      JsonArray clauses,JsonObject history,JsonObject result) {
        if(history==null)return;
        int start=Integer.MAX_VALUE,through=0;
        var subjects=new JsonArray();
        if(result.has("readSet") && history.has("subscriptions")) {
            var subscriptions=history.getAsJsonObject("subscriptions");
            for(var value:result.getAsJsonArray("readSet")) {
                var read=value.getAsJsonObject();
                if(!read.has("subscription"))continue;
                var sub=subscriptions.getAsJsonObject(read.get("subscription").getAsString());
                if(sub==null || !sub.has("expression"))continue;
                var source=sub.getAsJsonObject("expression");
                if(!new JsonPrimitive("naturalSpawns").equals(source.get("name")))continue;
                subjects.add(source);
                start=Math.min(start,integer(sub,"fromGt",0));
                through=Math.max(through,integer(read,"toGt",0));
            }
        } else for(var e:clauses) {
            var clause=e.getAsJsonObject();
            int from=naturalStart(clause.get("expression"),history);
            if(from==Integer.MAX_VALUE)continue;
            subjects.add(clause);
            start=Math.min(start,from);
            through=Math.max(through,integer(result,"matchedGt",integer(clause,"deadlineGt",0)));
        }
        if(start==Integer.MAX_VALUE)return;
        if(result.has("window") && result.get("window").isJsonObject()) {
            var window=result.getAsJsonObject("window");
            start=integer(window,"fromGt",start);
            through=integer(window,"toGt",through);
        }
        var targets=SpawnTarget.requested(Installation.of(bp,scenario),subjects);
        var plan=FarmObservation.plan(scenario,result.get("trial").getAsString());
        boolean assigned=plan!=null && (!plan.has("group") || plan.get("group").equals(result.get("group")))
                && integer(plan,"fromGt",start)==start && integer(plan,"windowGt",through-start)==through-start
                && subjects.asList().stream().allMatch(s->FarmSample.matchingSpawn(s.getAsJsonObject(),plan));
        var evidence=Participation.summarize(raw,scenario,actual,targets,start,through,
                assigned?plan:new JsonObject(),true,subjects);
        result.addProperty("conditionScope",assigned?"FROZEN_SAMPLE":"OBSERVATION");
        // The trace remains in the original record. Keep the exact ranges and counts once per check.
        evidence.remove("participationPeriods");
        result.add("participation",evidence);
        result.add("condition",evidence.get("status"));
        if(!"PASS".equals(evidence.get("status").getAsString()) && !"ERROR".equals(result.get("status").getAsString())) {
            result.add("observedStatus",result.get("status"));
            String status=evidence.get("status").getAsString();
            result.addProperty("status",status.equals("UNKNOWN")?"INCONCLUSIVE":status);
            if(evidence.has("responsibility"))result.add("responsibility",evidence.get("responsibility"));
            result.add("reason",evidence.get("reason"));
            if(evidence.has("missingParticipation"))result.add("missingParticipation",evidence.get("missingParticipation"));
        }
    }

    private static boolean emptyDropPath(JsonElement node,JsonObject history) {
        if(node==null || history==null || !history.has("facts"))return false;
        if(node.isJsonArray())for(var child:node.getAsJsonArray())if(emptyDropPath(child,history))return true;
        if(!node.isJsonObject())return false;
        var expr=node.getAsJsonObject();
        if(new JsonPrimitive("deliveredOnce").equals(expr.get("name")) && expr.has("source")) {
            var source=expr.getAsJsonObject("source");
            if(new JsonPrimitive("deathDrops").equals(source.get("name")) && source.has("source") && source.has("item"))
                for(var value:history.getAsJsonArray("facts")) {
                    var fact=value.getAsJsonObject();
                    if(new JsonPrimitive("settled").equals(fact.get("kind")) && fact.has("drops")
                            && Objects.equals(fact.get("alias"),source.getAsJsonObject("source").get("name"))
                            && integer(fact.getAsJsonObject("drops"),source.get("item").getAsString(),0)==0)return true;
                }
        }
        for(var child:expr.entrySet())if(emptyDropPath(child.getValue(),history))return true;
        return false;
    }

    public static JsonObject evaluate(Blueprint bp,Scenario scenario,Scenario.Trial trial,JsonObject actual) {
        return evaluate(bp,scenario,trial,actual,actual);
    }
    public static JsonObject evaluate(Blueprint bp,Scenario scenario,Scenario.Trial trial,JsonObject actual,JsonObject raw) {
        return evaluate(bp,scenario,trial,actual,raw,null);
    }
    public static JsonObject evaluate(Blueprint bp,Scenario scenario,Scenario.Trial trial,JsonObject actual,JsonObject raw,
                                      AssertionRead observations) {
        var groups=new LinkedHashMap<Integer,JsonArray>();
        var feedback=new HashMap<Integer,JsonObject>();
        var unexecuted=new JsonArray();
        var uncovered=new JsonArray();
        var checks=new JsonArray();
        var diagnostics=new JsonArray();
        var metrics=new JsonArray();
        var history=actual.getAsJsonObject("history");
        boolean v3=Semantics.isV3(Semantics.revision(scenario.dependencies()));
        if(actual.has("skipped"))for(var e:actual.getAsJsonArray("skipped")) {
            var row=e.getAsJsonObject();
            if(!row.has("reason") || !Set.of("DEATH_NOT_MATCHED","DEATH_NOT_SETTLED")
                    .contains(row.get("reason").getAsString()))continue;
            var gap=row.deepCopy();
            gap.addProperty("trial",trial.id());
            for(var frozen:scenario.trials())if(frozen.id().equals(trial.id())) {
                if(row.has("check"))gap.add("source",Json.GSON.toJsonTree(frozen.checks().get(integer(row,"check",-1)).source()));
                if(row.has("action"))gap.add("source",Json.GSON.toJsonTree(frozen.actions().get(integer(row,"action",-1)).source()));
            }
            unexecuted.add(gap);
        }
        if(actual.has("feedback")) for(var e:actual.getAsJsonArray("feedback")) {
            var row=e.getAsJsonObject();
            if(row.has("check"))feedback.put(row.get("check").getAsInt(),row);
        }
        for(int i=0;i<trial.checks().size();i++) {
            var c=trial.checks().get(i);
            if(!handles(c))continue;
            int index=integer(c.expression(),"checkIndex",i);
            var f=feedback.get(index);
            if(f!=null && f.has("outcome") && Set.of("SKIPPED","UNEXECUTED").contains(f.get("outcome").getAsString())) {
                unexecuted.add(f);
                continue;
            }
            int start=integer(c.expression(),"eventStartGt",integer(f,"fromGt",c.gt()));
            var spec=obj("check",index,"mode",c.mode(),"expression",c.expression(),
                    "fromGt",start,"deadlineGt",integer(f,"deadlineGt",start+c.window()),
                    "cursorSeq",integer(f,"cursorSeq",-1),"source",c.source());
            if(v3)spec.addProperty("resolvedCheckIndex",i);
            groups.computeIfAbsent(integer(c.expression(),"groupIndex",integer(f,"group",index)),k->new JsonArray()).add(spec);
        }
        if(groups.isEmpty() && unexecuted.isEmpty()) return new JsonObject();
        int severity=unexecuted.isEmpty()?0:1;
        for(var entry:groups.entrySet()) {
            var clauses=entry.getValue();
            var result=history==null?obj("status","INCONCLUSIVE","reason","MISSING_LOGISTICS_HISTORY"):
                    LogisticsWait.review(clauses,history,observations);
            var first=clauses.get(0).getAsJsonObject();
            result.addProperty("trial",trial.id());
            result.addProperty("group",entry.getKey());
            result.addProperty("gt",first.get("fromGt").getAsInt());
            result.add("source",first.get("source"));
            result.add("clauses",clauses);
            result.addProperty("mode",clauses.size()==1?first.get("mode").getAsString():"all");
            if(v3) {
                result.add("resolvedCheckIndex",first.get("resolvedCheckIndex"));
                participation(bp,scenario,actual,raw,clauses,history,result);
            }
            if(result.get("mode").getAsString().equals("report")) {
                metrics.add(result);
                continue;
            }
            if(v3 && emptyDropPath(clauses,history)) {
                uncovered.add(obj("trial",trial.id(),"group",entry.getKey(),"reason","NO_DROPS",
                        "resolvedCheckIndex",first.get("resolvedCheckIndex"),"source",first.get("source")));
                if("PASS".equals(result.get("status").getAsString())) {
                    result.addProperty("status","INCONCLUSIVE");
                    result.addProperty("reason","NO_DROPS");
                }
            }
            var missing=v3?new JsonArray():missingParticipation(raw,scenario,trial.id(),clauses,history);
            if(!missing.isEmpty() && !result.get("status").getAsString().equals("ERROR")) {
                result.add("observedStatus",result.get("status"));
                result.addProperty("status","INCONCLUSIVE");
                result.addProperty("reason","MISSING_PARTICIPATION_EVIDENCE");
                result.addProperty("condition","UNKNOWN");
                result.add("missingParticipation",missing);
            }
            checks.add(result);
            String status=result.get("status").getAsString();
            if(!status.equals("PASS")) {
                var diagnostic=obj("code",result.has("reason")?result.get("reason").getAsString():"LOGISTICS_"+status,
                        "status",status,"stage","observation","trial",trial.id(),"group",entry.getKey(),
                        "source",first.get("source"),"gt",result.has("firstViolationGt")?result.get("firstViolationGt"):first.get("fromGt"),
                        "message",result.has("message")?result.get("message").getAsString():"物流联合历史判定 "+status);
                if(v3) {
                    diagnostic.add("resolvedCheckIndex",first.get("resolvedCheckIndex"));
                    if(result.has("responsibility"))diagnostic.add("responsibility",result.get("responsibility"));
                    else if("INCONCLUSIVE".equals(status))diagnostic.addProperty("responsibility","evidence");
                    if(result.has("participation"))diagnostic.addProperty("basis","observations.json#playerParticipation");
                }
                diagnostics.add(diagnostic);
                severity=Math.max(severity,SEVERITY.indexOf(status));
            }
            if(result.has("uncovered"))uncovered.addAll(result.getAsJsonArray("uncovered"));
        }
        return obj("status",SEVERITY.get(severity),"checks",checks,"metrics",metrics,
                "diagnostics",diagnostics,"unexecuted",unexecuted,"uncovered",uncovered);
    }
}
