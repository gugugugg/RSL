package dev.rsl.core;

import com.google.gson.*;
import java.math.BigInteger;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Coverage for a table of independent, stationary digital stimuli. A row is credited only after its checks. */
public final class TruthCoverage {
    private TruthCoverage() {}

    private static String text(JsonObject obj,String key) {
        return obj.has(key) && !obj.get(key).isJsonNull()?obj.get(key).getAsString():"";
    }
    private static List<JsonObject> records(JsonObject parent,String key) {
        if(parent==null || !parent.has(key) || !parent.get(key).isJsonArray())return List.of();
        return parent.getAsJsonArray(key).asList().stream().filter(JsonElement::isJsonObject)
                .map(JsonElement::getAsJsonObject).toList();
    }

    private static String vector(JsonObject levels,List<String> pins) {
        var result=new StringBuilder();
        for(String pin:pins) {
            if(levels==null || !levels.has(pin) || !levels.get(pin).isJsonPrimitive() ||
                    !levels.getAsJsonPrimitive(pin).isNumber())return null;
            result.append(levels.get(pin).getAsInt()>0?'1':'0');
        }
        return result.toString();
    }

    public static JsonObject read(Blueprint bp,Scenario spec,JsonObject raw,JsonObject report) {
        if(spec.trials().size()<2)return null;
        var inputs=new ArrayList<String>();
        var outputs=new ArrayList<String>();
        for(var p:bp.ports()) {
            if(!Set.of("Signal<Bool>","Signal<Bit>").contains(p.type()))return null;
            if("input".equals(p.direction()))inputs.add(p.name());
            else if("output".equals(p.direction()))outputs.add(p.name());
            else return null;
        }
        if(inputs.isEmpty() || outputs.isEmpty())return null;
        // Clocked and multi-step scenarios express traces, not independent rows of a truth table.
        for(var trial:spec.trials()) {
            var driven=new HashSet<String>();
            for(var action:trial.actions())if(action.gt()>=0 && action.kind().equals("drive")) {
                if(!driven.add(action.port()))return null;
            }
            for(String name:inputs)if(!driven.contains(name) && !driven.contains(name.split("\\[",2)[0]))return null;
        }
        var named=new HashMap<String,JsonObject>();
        for(var trial:records(raw,"trials"))named.put(text(trial,"id"),trial);
        var checks=new HashMap<String,List<JsonObject>>();
        for(var check:records(report,"checks"))
            checks.computeIfAbsent(text(check,"trial"),k->new ArrayList<>()).add(check);
        var seen=new TreeMap<String,List<String>>();
        var passed=new TreeSet<String>();
        var rejected=new TreeSet<String>();
        var rows=new JsonArray();
        for(var trial:spec.trials()) {
            String id=trial.id();
            var record=named.get(id);
            int request=trial.actions().stream().filter(a->a.gt()>=0 && a.kind().equals("drive"))
                    .mapToInt(Scenario.Action::gt).max().orElse(0);
            var row=obj("trial",id,"readyGt",request,"throughGt",trial.duration());
            rows.add(row);
            var observed=checks.getOrDefault(id,List.of());
            var status=new LinkedHashSet<String>();
            var verified=new HashSet<String>();
            var windows=new JsonArray();
            for(var check:observed) {
                if(!"PASS".equals(text(check,"status")))status.add(text(check,"status"));
                if(!check.has("ports") || !check.get("ports").isJsonArray())continue;
                var pins=check.getAsJsonArray("ports").asList().stream().map(JsonElement::getAsString)
                        .filter(outputs::contains).toList();
                if(pins.isEmpty())continue;
                verified.addAll(pins);
                windows.add(obj("ports",pins,"gt",check.get("gt"),"mode",check.get("mode"),
                        "window",check.get("window"),"status",check.get("status")));
            }
            row.add("windows",windows);
            if(record==null || !verified.containsAll(outputs) || observed.size()<trial.checks().size())status.add("UNOBSERVED");
            if(record!=null && record.has("complete") && !record.get("complete").getAsBoolean())status.add("INCOMPLETE");
            String input=null,output=null;
            int next=request;
            for(var sample:records(record,"samples")) {
                if(!"post".equals(text(sample,"phase")) || !sample.has("gt"))continue;
                int gt=sample.get("gt").getAsInt();
                if(gt<request || gt>trial.duration())continue;
                if(gt!=next)status.add("MISSING");
                next=gt+1;
                var levels=sample.getAsJsonObject("values");
                String value=vector(levels,inputs);
                output=vector(levels,outputs);
                if(value==null || output==null)status.add("MISSING");
                else if(gt==request)input=value;
                else if(!value.equals(input))status.add("UNSTABLE_INPUT");
            }
            if(input==null || next!=trial.duration()+1)status.add("MISSING");
            if(input!=null) {
                row.addProperty("input",input);
                var ids=seen.computeIfAbsent(input,k->new ArrayList<>());
                ids.add(id);
                if(ids.size()>1)row.addProperty("duplicateOf",ids.getFirst());
                if(status.isEmpty())passed.add(input);
                else if(status.contains("FAIL") && !status.contains("ERROR") && !status.contains("UNSTABLE_INPUT"))
                    rejected.add(input);
            }
            if(output!=null)row.addProperty("output",output);
            row.addProperty("status",status.isEmpty()?"PASS":"NOT_CREDITED");
            if(!status.isEmpty())row.add("reasons",Json.GSON.toJsonTree(status));
        }
        passed.removeAll(rejected);
        var total=BigInteger.ONE.shiftLeft(inputs.size());
        // For partial sweeps report exact missing ranges without expanding 2^width combinations.
        var missing=new JsonArray();
        var ranges=new JsonArray();
        var start=BigInteger.ZERO;
        for(String value:passed) {
            var word=new BigInteger(value,2);
            gap(missing,ranges,inputs.size(),start,word,total.compareTo(BigInteger.valueOf(rows.size()))<=0);
            start=word.add(BigInteger.ONE);
        }
        gap(missing,ranges,inputs.size(),start,total,total.compareTo(BigInteger.valueOf(rows.size()))<=0);
        var result=obj("inputs",inputs,"outputs",outputs,"rows",rows,"total",total,
                "passed",passed.size(),"passedInputs",passed,"distinctInputs",seen.size(),
                "missingCount",total.subtract(BigInteger.valueOf(passed.size())),"complete",ranges.isEmpty(),
                "missingRanges",ranges);
        if(total.compareTo(BigInteger.valueOf(rows.size()))<=0)result.add("missing",missing);
        return result;
    }
    private static void gap(JsonArray missing,JsonArray ranges,int width,BigInteger start,BigInteger after,boolean list) {
        if(start.compareTo(after)>=0)return;
        ranges.add(obj("from",bits(start,width),"through",bits(after.subtract(BigInteger.ONE),width)));
        if(list)for(var i=start;i.compareTo(after)<0;i=i.add(BigInteger.ONE))missing.add(bits(i,width));
    }
    private static String bits(BigInteger value,int width) {
        String s=value.toString(2);
        return "0".repeat(width-s.length())+s;
    }
}
