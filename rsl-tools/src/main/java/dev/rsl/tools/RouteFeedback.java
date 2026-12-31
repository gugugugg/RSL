package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.Layout;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static dev.rsl.tools.Arguments.*;

/** Locate a failing receiver by its bound terminal and the first observed transition of a real driver. */
final class RouteFeedback {
    private RouteFeedback() {}
    record Finding(Layout.Feedback feedback,JsonObject diagnostic) {}
    private static String owner(String terminal) {
        int dot=terminal.lastIndexOf('.');
        return dot<0?"":terminal.substring(0,dot);
    }
    private static String value(JsonObject object,String field) { return str(object,field,""); }
    private static int power(JsonObject values,String key) {
        return values!=null && values.has(key)?values.get(key).getAsInt():-1;
    }
    private static JsonObject fields(JsonObject from,String... names) {
        var row=new JsonObject();
        for(var name:names)if(from.has(name))row.add(name,from.get(name));
        return row;
    }
    static List<JsonElement> members(JsonObject report) {
        return report.has("members")?report.getAsJsonArray("members").asList():List.of(report);
    }
    static boolean candidateFault(JsonObject report,String candidate) {
        return candidateFault(report,candidate,null);
    }
    static boolean candidateFault(JsonObject report,String candidate,String role) {
        boolean failed=false;
        for(var entry:members(report)) {
            var member=entry.getAsJsonObject();
            String status=value(member,"status");
            if(status.equals("PASS"))continue;
            if(role!=null&&!role.equals(member.has("role")?value(member,"role"):"dut"))return false;
            if(!status.equals("FAIL") || !candidate.equals(value(member,"candidateId")))return false;
            var diagnostics=member.getAsJsonArray("diagnostics");
            if(diagnostics==null || diagnostics.isEmpty())return false;
            for(var item:diagnostics) {
                var problem=item.getAsJsonObject();
                if(!"FAIL".equals(value(problem,"status")))continue;
                if(!"candidate".equals(value(problem,"responsibility")))return false;
                failed=true;
            }
        }
        return failed;
    }
    /** Compare trial-relative evidence. Run IDs and the world's absolute clock must differ. */
    static JsonArray signature(JsonObject report) throws IOException {
        var signature=new JsonArray();
        for(var entry:members(report)) {
            var member=entry.getAsJsonObject();
            var row=fields(member,"test","role","member","specId","candidateId","profileId","status","inputs");
            signature.add(row);
            if(!"FAIL".equals(value(member,"status")))continue;
            var evidence=ObservationArchive.readOriginal(Path.of(require(member,"report")).toAbsolutePath().getParent());
            row.add("conditions",fields(evidence,"planId","dimension","dimensions","seed","mounts","chunkMode"));
            var failures=new JsonArray();
            row.add("failures",failures);
            for(var problem:member.getAsJsonArray("diagnostics")) {
                var d=problem.getAsJsonObject();
                if(!"FAIL".equals(value(d,"status")))continue;
                var fault=fields(d,"trial","code","ports","port","source","destinationPath","firstViolationGt",
                        "expectedGt","observedGt","limitGt","observedLatencyGt","latencyGt","responsibility");
                failures.add(fault);
                for(var item:evidence.getAsJsonArray("trials")) {
                    var trial=item.getAsJsonObject();
                    if(!value(trial,"id").equals(value(d,"trial")))continue;
                    var drives=new JsonArray();
                    for(var e:trial.getAsJsonArray("events")) {
                        var event=e.getAsJsonObject();
                        if("drive".equals(value(event,"kind")))
                            drives.add(fields(event,"stage","gt","phase","port","before","after","block","world"));
                    }
                    fault.add("drives",drives);
                    var readings=new JsonArray();
                    for(var s:trial.getAsJsonArray("samples")) {
                        var sample=s.getAsJsonObject();
                        if(Objects.equals(sample.get("gt"),d.get("firstViolationGt")))
                            readings.add(fields(sample,"gt","phase","values","drivers","contacts"));
                    }
                    fault.add("readings",readings);
                }
            }
        }
        return signature;
    }
    static Finding find(Blueprint parent,JsonObject run,String specId,Set<String> permitted) throws IOException {
        if(!parent.candidateId().equals(value(run,"candidateId")) || !specId.equals(value(run,"specId"))
                || !"FAIL".equals(value(run,"status")))return null;
        var info=parent.metadata().getAsJsonObject("layout");
        var diagnostics=run.getAsJsonArray("diagnostics");
        if(info==null || diagnostics==null || diagnostics.isEmpty())return null;
        JsonObject diagnostic=null;
        for(var entry:diagnostics) {
            var problem=entry.getAsJsonObject();
            if(!"FAIL".equals(value(problem,"status")))continue;
            if(!"candidate".equals(str(problem,"responsibility","candidate")))return null;
            diagnostic=problem.deepCopy();
            break;
        }
        if(diagnostic==null || !diagnostic.has("firstViolationGt"))return null;
        String code=value(diagnostic,"code");
        if(!Set.of("ASSERTION_FAILED","TIMING_LATE","LATENCY_EXCEEDED","RECEIVER_EXTRA","RECEIVER_VALUE").contains(code))return null;
        int gt=diagnostic.get("firstViolationGt").getAsInt();
        var outputs=new LinkedHashSet<>(strings(diagnostic,"ports"));
        if(diagnostic.has("port"))outputs.add(value(diagnostic,"port"));
        if(diagnostic.has("destinationPath"))outputs.add(value(diagnostic,"destinationPath"));
        var exposed=info.getAsJsonObject("exposed");
        var candidates=new LinkedHashMap<String,String>();
        for(var external:outputs) {
            String local=exposed.has(external)?exposed.get(external).getAsString():external;
            if(!info.getAsJsonObject("ports").has(local))continue;
            for(var e:info.getAsJsonArray("links")) {
                var link=e.getAsJsonObject();
                String network=require(link,"from"),sink=require(link,"to");
                if(local.equals(sink) || exposed.has(external) && owner(local).equals(owner(sink)))candidates.put(network,sink);
            }
        }
        var data=ObservationArchive.readOriginal(Path.of(require(run,"report")).toAbsolutePath().getParent());
        String runId=require(run,"runId");
        if(!runId.equals(value(data,"runId")) || !parent.candidateId().equals(value(data,"candidateId")) ||
                !parent.profileId().equals(value(data,"profileId")) || !specId.equals(value(data,"specId")))return null;
        for(var item:data.getAsJsonArray("trials")) {
            JsonObject trial=item.getAsJsonObject();
            if(!value(trial,"id").equals(value(diagnostic,"trial")) || !yes(trial,"complete",false))continue;
            if(code.equals("TIMING_LATE") || code.equals("LATENCY_EXCEEDED")) {
                if(candidates.size()!=1)return null;
                var net=candidates.keySet().iterator().next();
                if(!permitted.contains(net))throw new IllegalArgumentException("NOT_AUTHORIZED "+net);
                String measured=code.equals("TIMING_LATE")?"observedGt":diagnostic.has("observedLatencyGt")?"observedLatencyGt":"latencyGt";
                String expected=code.equals("TIMING_LATE")?"expectedGt":"limitGt";
                if(!diagnostic.has(measured)||!diagnostic.has(expected))return null;
                int late=diagnostic.get(measured).getAsInt()-diagnostic.get(expected).getAsInt();
                if(late<=0)return null;
                if(!info.getAsJsonObject("timing").getAsJsonObject(candidates.get(net)).has("gt"))return null;
                var observed=Json.GSON.fromJson(info.getAsJsonObject("ports").getAsJsonObject(candidates.get(net)).get("pos"),Pos.class);
                diagnostic.addProperty("net",net);
                diagnostic.addProperty("receiver",candidates.get(net));
                return new Finding(new Layout.Feedback(parent.candidateId(),specId,runId,net,gt,Layout.Failure.LATE,
                        observed,null,late,true,true),diagnostic);
            }
            for(var entry:trial.getAsJsonArray("events")) {
                var event=entry.getAsJsonObject();
                if(!"drive".equals(value(event,"kind")) || event.get("gt").getAsInt()>gt
                        || !"minecraft:redstone_block".equals(value(event,"block")))continue;
                String driver=value(event,"port");
                if(!exposed.has(driver))continue;
                var input=parent.port(driver);
                var source=input.outside();
                int boundary=event.get("gt").getAsInt();
                var world=Json.GSON.fromJson(event.get("world"),Pos.class);
                if(world==null || power(event,"after")!=15 || power(event,"before")!=0)continue;
                JsonObject before=null,after=null;
                for(var sample:trial.getAsJsonArray("samples")) {
                    var row=sample.getAsJsonObject();
                    int sampleGt=row.get("gt").getAsInt();
                    if(sampleGt<boundary || sampleGt>gt)continue;
                    if(sampleGt==boundary && "pre".equals(value(row,"phase")))before=row.getAsJsonObject("contacts");
                    if(sampleGt==gt && "post".equals(value(row,"phase")) && power(row.getAsJsonObject("drivers"),driver)==15)
                        after=row.getAsJsonObject("contacts");
                }
                for(var route:candidates.entrySet()) {
                    String net=route.getKey(),sink=route.getValue();
                    if(owner(exposed.get(driver).getAsString()).equals(owner(net)))continue;
                    if(power(before,sink)!=0 || power(after,sink)<=0)continue;
                    for(var cell:parent.cells()) {
                        if(!("connect["+net+"]").equals(cell.owner()) || !"minecraft:redstone_wire".equals(cell.block())
                                || !cell.part().equals(input.part()))continue;
                        var delta=source.sub(cell.pos());
                        if(delta.y()!=0 || Math.abs(delta.x())+Math.abs(delta.z())!=1)continue;
                        JsonObject measured=null;
                        for(var crossing:trial.getAsJsonArray("events")) {
                            var point=crossing.getAsJsonObject();
                            if(!"power".equals(value(point,"kind")) || point.get("gt").getAsInt()!=boundary
                                    || power(point,"before")!=0 || power(point,"after")<1)continue;
                            if(world.sub(delta).equals(Json.GSON.fromJson(point.get("world"),Pos.class))) {
                                measured=point;
                                break;
                            }
                        }
                        if(measured==null)continue;
                        if(!permitted.contains(net))throw new IllegalArgumentException("NOT_AUTHORIZED "+net);
                        diagnostic.addProperty("net",net);
                        diagnostic.addProperty("receiver",sink);
                        diagnostic.addProperty("driver",driver);
                        diagnostic.add("driveEvent",event);
                        diagnostic.add("firstPoweredWire",measured);
                        diagnostic.add("contact",Json.GSON.toJsonTree(cell.pos()));
                        return new Finding(new Layout.Feedback(parent.candidateId(),specId,runId,net,gt,
                                Layout.Failure.CROSSTALK,cell.pos(),source,0,true,true),diagnostic);
                    }
                }
            }
        }
        return null;
    }
}
