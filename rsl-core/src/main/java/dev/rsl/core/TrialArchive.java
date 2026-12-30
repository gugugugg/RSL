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
            "receipt","dimension","dimensions","mounts","ports","chunkMode","minecraft","semanticRevision");
    public record Isolated(Path directory,JsonObject observations,JsonObject execution) {}
    public static void main(String[] args) throws IOException {
        Path root=Path.of(args[0]);
        var isolated=new ArrayList<Isolated>();
        for(int i=1;i<args.length;i++) {
            var dir=Path.of(args[i]);
            isolated.add(new Isolated(dir,ObservationJson.read(dir.resolve("observations.json")),Json.read(dir.resolve("execution.json"))));
        }
        merge(root,isolated);
    }
    /** Join the already decoded receipts. The per-world data remains usable on its own. */
    public static JsonObject merge(Path root,List<Isolated> isolated) throws IOException {
        JsonObject report=null;
        var runs=new JsonArray();
        var sites=new JsonObject();
        var worlds=new JsonObject();
        var power=new LinkedHashSet<String>();
        var ids=new HashSet<String>();
        long elapsed=0,end=0,gameTicks=0,peak=0;
        double ms=0;
        JsonObject first=null;
        for(var source:isolated) {
            int index=runs.size();
            var dir=source.directory();
            var data=source.observations();
            var execution=source.execution();
            if(data.getAsJsonArray("trials").size()!=1 || data.getAsJsonArray("tickUsage").size()!=1)
                throw new IOException("Expected one isolated trial at "+dir);
            var trial=data.getAsJsonArray("trials").get(0).getAsJsonObject();
            String id=trial.get("id").getAsString();
            if(!ids.add(id))throw new IOException("Duplicate trial "+id);
            if(data.has("trialIndex") && data.get("trialIndex").getAsInt()!=index)
                throw new IOException("Wrong trial index at "+dir);
            if(!data.get("runId").equals(execution.get("runId")))throw new IOException("Wrong receipt at "+dir);
            if(first==null)first=execution.deepCopy();
            var proof=obj("trial",id,"index",index,"path",root.toAbsolutePath().normalize().relativize(dir.toAbsolutePath().normalize())
                    .toString().replace('\\','/'),"execution",execution,"eventCount",trial.getAsJsonArray("events").size(),
                    "seed",data.get("seed"),"nativeT0",trial.get("nativeT0"));
            var history=trial.getAsJsonObject("history");
            if(history!=null && history.has("snapshots"))for(var saved:history.getAsJsonArray("snapshots")) {
                var cut=saved.getAsJsonObject();
                if(!cut.has("path"))continue;
                String relative="history/"+index+"/pre-"+cut.get("gt").getAsInt()+".rssp";
                if(!relative.equals(cut.get("path").getAsString()))throw new IOException("Invalid checkpoint at "+dir);
                Files.createDirectories(root.resolve(relative).getParent());
                Files.copy(dir.resolve(relative),root.resolve(relative));
            }
            if(data.has("world"))worlds.add(id,data.get("world"));
            sites.add(id,data.get("site"));
            runs.add(proof);
            if(data.has("powerDrivers"))for(var item:data.getAsJsonObject("powerDrivers").getAsJsonArray("ports"))
                power.add(item.getAsString());
            if(report==null) {
                report=new JsonObject();
                for(var field:data.entrySet()) {
                    String key=field.getKey();
                    if(!LISTS.contains(key) && !key.equals("trialIndex") && !key.equals("eventCounts"))
                        report.add(key,field.getValue());
                }
                report.add("eventCounts",new JsonObject());
            } else {
                for(String key:IDENTITY)if(!Objects.equals(report.get(key),data.get(key)))
                    throw new IOException("Different "+key+" in "+dir);
                if(!Objects.equals(report.get("cells"),data.get("cells")))proof.add("cells",data.get("cells"));
                String status=data.getAsJsonObject("site").get("status").getAsString();
                if(status.equals("FAIL") || report.getAsJsonObject("site").get("status").getAsString().equals("PASS"))
                    report.add("site",data.get("site"));
            }
            for(String field:LISTS)if(data.has(field)) {
                if(!report.has(field))report.add(field,new JsonArray());
                report.getAsJsonArray(field).addAll(data.getAsJsonArray(field));
            }
            report.getAsJsonObject("eventCounts").add(id,data.getAsJsonObject("eventCounts").get(id));
            elapsed=Math.addExact(elapsed,data.get("advancedGt").getAsLong());
            end+=execution.get("serverEndTicks").getAsLong();
            gameTicks+=execution.get("levelTicks").getAsLong();
            peak=Math.max(peak,execution.get("peakSampledHeapBytes").getAsLong());
            ms+=execution.get("elapsedMs").getAsDouble();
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
        Json.write(root.resolve("tick-usage.json"),obj("advancedGt",elapsed,"maxGt",report.get("maxGt"),
                "tickUsage",report.get("tickUsage"),"receipt",report.get("receipt")));
        try(var writer=Files.newBufferedWriter(root.resolve("observations.json"))) {
            Json.GSON.toJson(report,writer);
            writer.newLine();
        }
        Json.write(root.resolve("execution.json"),first);
        return report;
    }
}
