package dev.rsl.core;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Join receipts from separate server processes without changing the original frozen plan. */
public final class TrialArchive {
    private TrialArchive() {}
    private static final List<String> LISTS=List.of("trials","initialContentsByTrial","spatialSamples","injections",
            "teardown","players","playerParticipation","chunkCommands","chunkActivity","transfers","portalLinks","keepExisting","initialStateChanges","tickUsage");
    private static final List<String> IDENTITY=List.of("candidateId","designId","runId","profileId","specId","planId",
            "receipt","dimension","dimensions","mounts","ports","chunkMode","minecraft");
    public static void main(String[] args) throws IOException {
        Path root=Path.of(args[0]);
        JsonObject report=null;
        var runs=new JsonArray();
        var usage=new JsonArray();
        var sites=new JsonObject();
        var worlds=new JsonObject();
        var power=new LinkedHashSet<String>();
        var ids=new HashSet<String>();
        long elapsed=0,end=0,gameTicks=0,peak=0;
        double ms=0;
        JsonObject first=null;
        for(int i=1;i<args.length;i++) {
            var dir=Path.of(args[i]);
            var data=Json.read(dir.resolve("observations.json"));
            var execution=Json.read(dir.resolve("execution.json"));
            if(data.getAsJsonArray("trials").size()!=1 || data.getAsJsonArray("tickUsage").size()!=1)
                throw new IOException("Expected one isolated trial at "+dir);
            var trial=data.getAsJsonArray("trials").get(0).getAsJsonObject();
            String id=trial.get("id").getAsString();
            if(!ids.add(id))throw new IOException("Duplicate trial "+id);
            if(!data.get("runId").equals(execution.get("runId")))throw new IOException("Wrong receipt at "+dir);
            if(first==null)first=execution.deepCopy();
            var proof=obj("trial",id,"index",i-1,"path",root.toAbsolutePath().normalize().relativize(dir.toAbsolutePath().normalize())
                    .toString().replace('\\','/'),"execution",execution,"eventCount",trial.getAsJsonArray("events").size(),
                    "seed",data.get("seed"),"nativeT0",trial.get("nativeT0"));
            if(data.has("world"))worlds.add(id,data.get("world"));
            sites.add(id,data.get("site"));
            runs.add(proof);
            if(data.has("powerDrivers"))for(var item:data.getAsJsonObject("powerDrivers").getAsJsonArray("ports"))
                power.add(item.getAsString());
            if(report==null)report=data;
            else {
                for(String key:IDENTITY)if(!Objects.equals(report.get(key),data.get(key)))
                    throw new IOException("Different "+key+" in "+dir);
                for(String field:LISTS)if(data.has(field)) {
                    if(!report.has(field))report.add(field,new JsonArray());
                    report.getAsJsonArray(field).addAll(data.getAsJsonArray(field));
                }
                report.getAsJsonObject("eventCounts").add(id,data.getAsJsonObject("eventCounts").get(id));
                if(!Objects.equals(report.get("cells"),data.get("cells")))proof.add("cells",data.get("cells"));
                String status=data.getAsJsonObject("site").get("status").getAsString();
                if(status.equals("FAIL") || report.getAsJsonObject("site").get("status").getAsString().equals("PASS"))
                    report.add("site",data.get("site"));
            }
            elapsed=Math.addExact(elapsed,data.get("advancedGt").getAsLong());
            end+=execution.get("serverEndTicks").getAsLong();
            gameTicks+=execution.get("levelTicks").getAsLong();
            peak=Math.max(peak,execution.get("peakSampledHeapBytes").getAsLong());
            ms+=execution.get("elapsedMs").getAsDouble();
            usage.add(data.getAsJsonArray("tickUsage").get(0));
            Json.write(root.resolve("tick-usage.json"),obj("advancedGt",elapsed,"maxGt",data.get("maxGt"),"tickUsage",usage));
        }
        if(first==null)throw new IOException("No trial receipts");
        report.addProperty("advancedGt",elapsed);
        report.add("sitesByTrial",sites);
        report.add("worldsByTrial",worlds);
        report.add("isolation",obj("mode","independentServer","receipts",runs));
        if(!power.isEmpty())report.add("powerDrivers",obj("block","minecraft:target","ports",power));
        first.add("trials",runs);
        first.addProperty("elapsedMs",ms);
        first.addProperty("serverEndTicks",end);
        first.addProperty("levelTicks",gameTicks);
        first.addProperty("peakSampledHeapBytes",peak);
        if(ms>0)first.addProperty("observedTicksPerSecond",1000*end/ms);
        Json.write(root.resolve("observations.json"),report);
        Json.write(root.resolve("execution.json"),first);
    }
}
