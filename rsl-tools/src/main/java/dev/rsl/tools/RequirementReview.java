package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Keep what was written separate from what the frozen judge can establish. */
final class RequirementReview {
    private RequirementReview() {}
    private static final String FIELD="unverifiedRequirements";
    private static final int PREVIEW=20;
    private record Entity(JsonElement part,JsonElement name) {}
    private record CheckKey(String trial,String mode,JsonElement source) {}
    record Replay(JsonArray pending,JsonElement assertionStatus,Map<Entity,JsonObject> entities,
                  JsonObject assertions) {}

    private static JsonObject pick(JsonObject from,String... names) {
        var row=new JsonObject();
        for(var key:names)if(from.has(key))row.add(key,from.get(key).deepCopy());
        return row;
    }
    private static JsonArray recorded(JsonObject report) {
        return report.has(FIELD)&&report.get(FIELD).isJsonArray()?report.getAsJsonArray(FIELD):null;
    }
    static int size(JsonObject report) {
        var rows=recorded(report);
        return rows==null?0:rows.size();
    }
    private static String state(JsonObject report) {
        return !report.has(FIELD)?"NOT_RECORDED":recorded(report)==null?"INVALID_FIELD":"REPORTED";
    }

    /** The short ledger view reads sealed report fields, without claiming an independent replay. */
    static void head(JsonObject head,JsonObject report) {
        var rows=recorded(report);
        head.add("assertionStatus",report.get("assertionStatus"));
        head.addProperty("requirementsStatus",state(report));
        head.add("unverifiedRequirementCount",rows==null?JsonNull.INSTANCE:new JsonPrimitive(rows.size()));
        if(rows!=null&&!rows.isEmpty()&&rows.get(0).isJsonObject()) {
            var first=pick(rows.get(0).getAsJsonObject(),"id","operation","instance","entityName","part","path","source");
            first.addProperty("reportRequirementIndex",0);
            head.add("firstRequirement",first);
        }
    }

    static Replay freeze(Blueprint bp,Scenario spec,JsonObject judged) {
        var pending=recorded(judged);
        // The judge omits an empty array on old runs. Only the replay side is normalized.
        var expected=pending==null?new JsonArray():JsonParser.parseString(Json.GSON.toJson(pending)).getAsJsonArray();
        var entities=new HashMap<Entity,JsonObject>();
        var wanted=new HashSet<Entity>();
        for(var entry:expected) {
            var r=entry.getAsJsonObject();
            if(r.has("entityName"))wanted.add(new Entity(r.get("part"),r.get("entityName")));
        }
        if(!wanted.isEmpty())for(var e:bp.entities()) {
            var key=new Entity(e.get("part"),e.get("name"));
            if(wanted.contains(key))entities.merge(key,pick(e,"part","name","id","pos","shape"),(a,b)->new JsonObject());
        }
        return new Replay(expected,judged.get("assertionStatus"),entities,assertions(judged,spec));
    }

    private static JsonObject assertions(JsonObject report,Scenario spec) {
        var items=new JsonArray();
        var result=obj("basis","report.json#/checks");
        result.add("items",items);
        if(!report.has("checks")||!report.get("checks").isJsonArray()) {
            result.add("count",JsonNull.INSTANCE);
            result.addProperty("status","NOT_RECORDED");
            return result;
        }
        // A protocol or initial-state review also increments the old assertions counter.
        // Only trial checks in a value mode are results of value assertions.
        int values=0,other=0;
        var checks=report.getAsJsonArray("checks");
        for(int i=0;i<checks.size();i++) {
            var check=checks.get(i).getAsJsonObject();
            if(!check.has("trial")||!check.has("mode")||"report".equals(str(check,"mode",""))) {
                other++;
                continue;
            }
            values++;
            if(items.size()>=PREVIEW)continue;
            var item=pick(check,"trial","mode","status","gt","phase","stage","evaluatedGt","window","group","source");
            item.addProperty("reportCheckIndex",i);
            items.add(item);
        }
        if(spec!=null&&!items.isEmpty())bindChecks(spec,items);
        result.addProperty("count",values);
        result.addProperty("returned",items.size());
        result.addProperty("otherCheckCount",other);
        result.addProperty("status",values>0?"RECORDED":yes(report,"measurementOnly",false)?"NOT_APPLICABLE":"NO_RECORDED_VALUE_CHECKS");
        return result;
    }

    /** A source can expand several times. Never guess a plan ordinal from the report index. */
    private static void bindChecks(Scenario spec,JsonArray items) {
        var wanted=new HashMap<CheckKey,List<JsonObject>>();
        for(var item:items) {
            var r=item.getAsJsonObject();
            if(r.has("source"))wanted.computeIfAbsent(new CheckKey(str(r,"trial",""),str(r,"mode",""),r.get("source")),
                    k->new ArrayList<>()).add(r);
        }
        var seen=new HashSet<CheckKey>();
        for(int t=0;t<spec.trials().size();t++) {
            var trial=spec.trials().get(t);
            for(int i=0;i<trial.checks().size();i++) {
                var c=trial.checks().get(i);
                var key=new CheckKey(trial.id(),c.mode(),Json.GSON.toJsonTree(c.source()));
                var matching=wanted.get(key);
                if(matching==null)continue;
                if(!seen.add(key)) {
                    for(var r:matching)r.remove("frozenCheck");
                    continue;
                }
                var frozen=obj("trialIndex",t,"planCheckIndex",i,
                        "basis","scenario.json#/trials/"+t+"/checks/"+i+"/expression");
                var expr=c.expression();
                if(expr.has("op"))frozen.add("op",expr.get("op"));
                for(var side:List.of("left","right"))if(expr.has(side)&&expr.get(side).isJsonObject()) {
                    var operand=expr.getAsJsonObject(side);
                    var details=pick(operand,"op","item","part","pos","port","entityName");
                    if("const".equals(str(operand,"op","")))details.add("value",operand.get("value"));
                    frozen.add(side,details);
                }
                for(var r:matching)r.add("frozenCheck",frozen);
            }
        }
    }

    /** Reserve exact positions first, then pair each remaining occurrence at most once. */
    private static Map<Integer,Integer> differences(JsonObject review,JsonArray saved,JsonArray expected) {
        var remaining=new HashMap<JsonElement,Deque<Integer>>();
        var unmatched=new BitSet();
        for(int i=0;i<expected.size();i++) {
            if(saved!=null&&i<saved.size()&&expected.get(i).equals(saved.get(i)))continue;
            remaining.computeIfAbsent(expected.get(i),k->new ArrayDeque<>()).add(i);
            unmatched.set(i);
        }
        var moved=new HashMap<Integer,Integer>();
        if(saved!=null)for(int i=0;i<saved.size();i++) {
            if(i<expected.size()&&expected.get(i).equals(saved.get(i)))continue;
            var candidates=remaining.get(saved.get(i));
            if(candidates==null||candidates.isEmpty())continue;
            int found=candidates.removeFirst();
            moved.put(i,found);
            unmatched.clear(found);
        }
        if(!unmatched.isEmpty()) {
            var missing=new JsonArray();
            for(int i=unmatched.nextSetBit(0);i>=0&&missing.size()<PREVIEW;i=unmatched.nextSetBit(i+1)) {
                var row=pick(expected.get(i).getAsJsonObject(),"id","operation","instance","source");
                row.addProperty("replayIndex",i);
                missing.add(row);
            }
            review.addProperty("unmatchedCount",unmatched.cardinality());
            review.add("unmatched",missing);
        }
        return moved;
    }

    /** Only materialize rows in this page. Consistency and counts concern the whole member. */
    static JsonArray explain(JsonObject result,JsonObject report,Replay replay,int offset,int end) {
        var saved=recorded(report);
        var expected=replay==null?null:replay.pending;
        var original=report.get("assertionStatus");
        boolean measurement=yes(report,"measurementOnly",false);
        boolean sameStatus=replay!=null&&Objects.equals(original,replay.assertionStatus);
        boolean sameList=saved!=null&&saved.equals(expected);
        boolean verified=sameStatus&&sameList;
        String status=saved==null?state(report):replay==null?"HISTORICAL_ONLY":sameList?"MATCH":"MISMATCH";
        String assertionReview=replay==null?"HISTORICAL_ONLY":!sameStatus?(original==null?"MISSING":"MISMATCH"):
                original!=null?"MATCH":measurement?"NOT_APPLICABLE":"NOT_RECORDED";
        result.addProperty("viewVersion",2);
        result.addProperty("verified",verified);
        result.add("assertionStatus",original);
        result.addProperty("assertionStatusReview",assertionReview);
        result.add("valueAssertions",replay==null?assertions(report,null):replay.assertions.deepCopy());
        result.addProperty("requirementsStatus",status);
        var counts=result.getAsJsonObject("counts");
        counts.add("requirements",saved==null?JsonNull.INSTANCE:new JsonPrimitive(saved.size()));
        if(saved==null)result.add("total",JsonNull.INSTANCE);
        Map<Integer,Integer> moved=Map.of();
        if(replay!=null) {
            var review=obj("count",expected.size(),"matchesOriginal",sameList);
            review.add("assertionStatus",replay.assertionStatus);
            result.add("replayedRequirements",review);
            if(!sameList)moved=differences(review,saved,expected);
        }
        var items=new JsonArray();
        if(saved==null||saved.isEmpty()) {
            result.addProperty("emptyReason",sameList?"NO_PENDING_REQUIREMENTS":status);
            return items;
        }
        // Judge merges the pending set only after the aggregate status of checks and coverage.
        boolean affects=verified&&!measurement&&new JsonPrimitive("PASS").equals(original)
                &&"INCONCLUSIVE".equals(str(report,"status",""));
        String impact=!verified?"UNVERIFIED":measurement?"NOT_APPLICABLE":!affects?"NO_PROVEN_VERDICT_CHANGE":
                saved.size()==1?"BLOCKS_PASS":"PENDING_SET_BLOCKS_PASS";
        result.addProperty("requirementsImpact",impact);
        boolean shape=false;
        for(int i=offset;i<end;i++) {
            var item=saved.get(i);
            var row=item.isJsonObject()?pick(item.getAsJsonObject(),"id","operation","scope","rule","status","instance",
                    "definition","part","path","source","indices","text","reason","message","basis","entityName","width",
                    "height","name","target","object","owner","pos","sourcePath","destinationPath","from","to",
                    "stage","gt","phase","samplingReason"):new JsonObject();
            row.addProperty("reportRequirementIndex",i);
            row.addProperty("reportPosition","report.json#/"+FIELD+"/"+i);
            for(String field:List.of("stage","gt","phase","samplingReason"))if(!row.has(field))row.add(field,JsonNull.INSTANCE);
            boolean same=expected!=null&&i<expected.size()&&item.equals(expected.get(i));
            if(same) {
                row.addProperty("review","MATCH");
                if(row.has("entityName")) {
                    var entity=replay.entities.get(new Entity(row.get("part"),row.get("entityName")));
                    if(entity!=null&&!entity.isEmpty())row.add("declaredEntity",entity.deepCopy());
                }
                shape|=new JsonPrimitive("entityShape").equals(row.get("operation"));
            } else if(moved.containsKey(i)) {
                row.addProperty("review","OUT_OF_ORDER");
                row.addProperty("replayIndex",moved.get(i));
            } else row.addProperty("review",expected==null?"HISTORICAL_ONLY":i>=expected.size()?"EXTRA":"CONTENT_MISMATCH");
            row.addProperty("impact",impact);
            items.add(row);
        }
        if(shape)result.add("suggestion",obj("operation","entityShape","captureAvailable",false,
                "action","按封存源位置核对实体声明。核实姿态占用需在原目标版本补采安装时的姿态、位置与碰撞，当前查询无法补采。"));
        return items;
    }
}
