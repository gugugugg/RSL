package dev.rsl.core;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;
import java.util.zip.CheckedOutputStream;

import static dev.rsl.core.Json.obj;

/** Join receipts from separate server processes without changing the original frozen plan. */
public final class TrialArchive {
    private TrialArchive() {}
    private static final List<String> LISTS=List.of("trials","initialContentsByTrial","spatialSamples","injections",
            "teardown","players","playerParticipation","chunkCommands","chunkActivity","transfers","portalLinks","keepExisting","initialStateChanges","tickUsage");
    private static final List<String> IDENTITY=List.of("candidateId","designId","runId","profileId","specId","planId",
            "receipt","dimension","dimensions","mounts","ports","chunkMode","minecraft","semanticRevision");
    private static final String RECONSTRUCTION="rsl.isolated/1";
    private static final Set<String> VARIABLE=Set.of("profileCheck","fixtureSwap","powerDrivers","overlays");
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
        return merge(root,isolated,new CRC32C());
    }
    public static JsonObject merge(Path root,List<Isolated> isolated,CRC32C checksum) throws IOException {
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
        preserveTrials(report,isolated);
        first.add("trials",runs);
        first.addProperty("elapsedMs",ms);
        first.addProperty("serverEndTicks",end);
        first.addProperty("levelTicks",gameTicks);
        first.addProperty("peakSampledHeapBytes",peak);
        if(ms>0)first.addProperty("observedTicksPerSecond",1000*end/ms);
        Json.write(root.resolve("tick-usage.json"),obj("advancedGt",elapsed,"maxGt",report.get("maxGt"),
                "tickUsage",report.get("tickUsage"),"receipt",report.get("receipt")));
        checksum.reset();
        try(var stream=new CheckedOutputStream(Files.newOutputStream(root.resolve("observations.json")),checksum);
            var writer=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8))) {
            Json.GSON.toJson(report,writer);
            writer.newLine();
        }
        Json.write(root.resolve("execution.json"),first);
        return report;
    }

    /** Keep the original array boundaries and field presence, including empty lists.
     * The union of driven ports is a summary, never a per-trial installation. */
    private static void preserveTrials(JsonObject merged,List<Isolated> sources) throws IOException {
        var isolation=merged.getAsJsonObject("isolation");
        var common=List.copyOf(sources.getFirst().observations().keySet());
        var layout=obj("format",RECONSTRUCTION,"fields",common);
        var rows=new JsonArray();
        var offsets=new HashMap<String,Integer>();
        for(var source:sources) {
            var data=source.observations();
            var fields=List.copyOf(data.keySet());
            var trial=data.getAsJsonArray("trials").get(0).getAsJsonObject();
            var row=obj("index",rows.size(),"trial",trial.get("id"));
            if(!fields.equals(common))row.add("fields",Json.GSON.toJsonTree(fields));
            var ranges=new JsonObject();
            var overrides=new JsonObject();
            for(String field:fields) {
                if(LISTS.contains(field)) {
                    int from=offsets.getOrDefault(field,0),size=data.getAsJsonArray(field).size();
                    if(size>0)ranges.add(field,Json.GSON.toJsonTree(List.of(from,from+size)));
                    offsets.put(field,from+size);
                } else if(VARIABLE.contains(field)) {
                    if("powerDrivers".equals(field) || !data.get(field).equals(merged.get(field)))
                        overrides.add(field,data.get(field));
                } else if(!knownField(field))return; // Future native fields require their own portable encoding.
            }
            row.add("ranges",ranges);
            if(!overrides.isEmpty())row.add("overrides",overrides);
            rows.add(row);
        }
        layout.add("trials",rows);
        isolation.add("reconstruction",layout);
        for(int i=0;i<sources.size();i++) {
            if(!sources.get(i).observations().equals(isolated(merged,i))) {
                isolation.remove("reconstruction");
                return;
            }
        }
    }

    private static boolean knownField(String key) {
        return LISTS.contains(key) || IDENTITY.contains(key) || VARIABLE.contains(key) || switch(key) {
            case "cells","site","world","trialIndex","seed","advancedGt","maxGt","eventCounts" -> true;
            default -> false;
        };
    }
    private static IOException invalid(int index) {
        return new IOException("ISOLATED_TRIAL_MISMATCH "+index);
    }
    public record View(JsonObject data,boolean driversKnown) {}

    /** Project a run onto the receipts for the chosen trial. Legacy aggregates retained
     * changed cells and seeds, but only the union of all driven ports. */
    public static View view(JsonObject raw,int ordinal) throws IOException {
        if(!raw.has("isolation"))return new View(raw,true);
        var single=isolated(raw,ordinal);
        if(single!=null)return new View(single,true);
        var id=raw.getAsJsonArray("trials").get(ordinal).getAsJsonObject().get("id");
        var data=new JsonObject();
        raw.entrySet().forEach(e->data.add(e.getKey(),e.getValue()));
        boolean known=data.remove("powerDrivers")==null;
        var receipts=raw.getAsJsonObject("isolation").getAsJsonArray("receipts");
        if(receipts!=null)for(var item:receipts) {
            var receipt=item.getAsJsonObject();
            if(!Objects.equals(id,receipt.get("trial")))continue;
            if(receipt.has("index") && receipt.get("index").getAsInt()!=ordinal)throw invalid(ordinal);
            for(String k:List.of("seed","cells","powerDrivers","profileCheck"))
                if(receipt.has(k))data.add(k,receipt.get(k));
            known|=receipt.has("powerDrivers");
            break;
        }
        for(String k:List.of("site","world")) {
            var byTrial=raw.getAsJsonObject(k+"sByTrial");
            if(byTrial!=null && byTrial.has(id.getAsString()))data.add(k,byTrial.get(id.getAsString()));
        }
        return new View(data,known);
    }
    public static JsonObject observationsFor(JsonObject raw,String trial) {
        if(!raw.has("isolation"))return raw;
        var trials=raw.getAsJsonArray("trials");
        for(int i=0;i<trials.size();i++)if(trial.equals(trials.get(i).getAsJsonObject().get("id").getAsString())) {
            try {return view(raw,i).data();}
            catch(IOException ex) {throw new UncheckedIOException(ex);}
        }
        throw new IllegalArgumentException("ISOLATED_TRIAL_MISMATCH "+trial);
    }
    /** Read-only view. An older aggregate cannot establish the per-world field boundaries. */
    public static JsonObject isolated(JsonObject merged,int trialIndex) throws IOException {
        if(!merged.has("isolation"))return null;
        try {
            var isolation=merged.getAsJsonObject("isolation");
            if(!isolation.has("reconstruction"))return null;
            var layout=isolation.getAsJsonObject("reconstruction");
            var rows=layout.getAsJsonArray("trials");
            var receipts=isolation.getAsJsonArray("receipts");
            var trials=merged.getAsJsonArray("trials");
            if(!RECONSTRUCTION.equals(layout.get("format").getAsString()) || rows.size()!=trials.size()
                    || receipts.size()!=trials.size())throw invalid(trialIndex);
            var row=rows.get(trialIndex).getAsJsonObject();
            var receipt=receipts.get(trialIndex).getAsJsonObject();
            var trial=trials.get(trialIndex).getAsJsonObject();
            String id=trial.get("id").getAsString();
            var usage=merged.getAsJsonArray("tickUsage").get(trialIndex).getAsJsonObject();
            var count=merged.getAsJsonObject("eventCounts").get(id);
            if(row.get("index").getAsBigDecimal().intValueExact()!=trialIndex
                    || receipt.get("index").getAsBigDecimal().intValueExact()!=trialIndex
                    || !id.equals(row.get("trial").getAsString()) || !id.equals(receipt.get("trial").getAsString())
                    || !id.equals(usage.get("trial").getAsString()) || count.getAsInt()!=trial.getAsJsonArray("events").size()
                    || !count.equals(receipt.get("eventCount"))
                    || !Objects.equals(trial.get("nativeT0"),receipt.get("nativeT0"))
                    || !merged.get("runId").equals(receipt.getAsJsonObject("execution").get("runId")))
                throw invalid(trialIndex);
            var fields=(row.has("fields")?row:layout).getAsJsonArray("fields");
            var ranges=row.getAsJsonObject("ranges");
            var overrides=row.has("overrides")?row.getAsJsonObject("overrides"):new JsonObject();
            if(!VARIABLE.containsAll(overrides.keySet()) || !LISTS.containsAll(ranges.keySet()))throw invalid(trialIndex);
            var data=new JsonObject();
            for(var name:fields) {
                String field=name.getAsString();
                if(!knownField(field) || data.has(field))throw invalid(trialIndex);
                JsonElement value;
                if(LISTS.contains(field)) {
                    var list=new JsonArray();
                    if(ranges.has(field)) {
                        var range=ranges.getAsJsonArray(field);
                        int from=range.get(0).getAsBigDecimal().intValueExact(),until=range.get(1).getAsBigDecimal().intValueExact();
                        if(until<=from || range.size()!=2)throw invalid(trialIndex);
                        var all=merged.getAsJsonArray(field);
                        for(int i=from;i<until;i++)list.add(all.get(i));
                    }
                    value=list;
                } else value=switch(field) {
                    case "cells" -> receipt.has(field)?receipt.get(field):merged.get(field);
                    case "site" -> merged.getAsJsonObject("sitesByTrial").get(id);
                    case "world" -> merged.getAsJsonObject("worldsByTrial").get(id);
                    case "trialIndex" -> row.get("index");
                    case "seed" -> receipt.get("seed");
                    case "advancedGt" -> usage.get("advancedGt");
                    case "eventCounts" -> obj(id,count);
                    case "powerDrivers" -> overrides.get(field);
                    default -> overrides.has(field)?overrides.get(field):merged.get(field);
                };
                if(value==null)throw invalid(trialIndex);
                data.add(field,value);
            }
            if(data.getAsJsonArray("trials").size()!=1 || data.getAsJsonArray("trials").get(0)!=trial
                    || data.getAsJsonArray("tickUsage").size()!=1 || data.getAsJsonArray("tickUsage").get(0)!=usage
                    || !data.has("advancedGt") || !data.has("eventCounts")
                    || data.has("cells")!=(receipt.has("cells") || merged.has("cells"))
                    || data.has("world")!=merged.getAsJsonObject("worldsByTrial").has(id)
                    || data.has("site")!=merged.getAsJsonObject("sitesByTrial").has(id)
                    || !data.keySet().containsAll(overrides.keySet()) || !data.keySet().containsAll(ranges.keySet()))
                throw invalid(trialIndex);
            for(String field:IDENTITY)if(data.has(field)!=merged.has(field))throw invalid(trialIndex);
            return data;
        } catch(RuntimeException e) {
            throw new IOException("ISOLATED_TRIAL_MISMATCH "+trialIndex,e);
        }
    }

    /** Every merged list must be exhausted exactly once, in trial order. */
    public static boolean canReconstruct(JsonObject merged) throws IOException {
        if(!merged.has("isolation"))return false;
        try {
            var isolation=merged.getAsJsonObject("isolation");
            if(!isolation.has("reconstruction"))return false;
            checkLayout(merged,isolation.getAsJsonObject("reconstruction").getAsJsonArray("trials"));
            return true;
        } catch(RuntimeException e) {
            throw new IOException("ISOLATED_TRIAL_MISMATCH layout",e);
        }
    }
    private static void checkLayout(JsonObject merged,JsonArray rows) throws IOException {
        var offsets=new HashMap<String,Integer>();
        var ids=new HashSet<String>();
        var power=new LinkedHashSet<String>();
        long advanced=0;
        for(int i=0;i<rows.size();i++) {
            var data=isolated(merged,i);
            if(!ids.add(data.getAsJsonArray("trials").get(0).getAsJsonObject().get("id").getAsString()))throw invalid(i);
            advanced=Math.addExact(advanced,data.get("advancedGt").getAsBigDecimal().longValueExact());
            if(data.has("powerDrivers"))for(var port:data.getAsJsonObject("powerDrivers").getAsJsonArray("ports"))
                power.add(port.getAsString());
            var ranges=rows.get(i).getAsJsonObject().getAsJsonObject("ranges");
            for(String field:ranges.keySet()) {
                int from=offsets.getOrDefault(field,0);
                if(from!=ranges.getAsJsonArray(field).get(0).getAsInt())throw invalid(i);
                offsets.put(field,from+data.getAsJsonArray(field).size());
            }
        }
        if(rows.isEmpty() || advanced!=merged.get("advancedGt").getAsBigDecimal().longValueExact()
                || !ids.equals(merged.getAsJsonObject("eventCounts").keySet()))throw invalid(rows.size());
        if(merged.has("powerDrivers") || !power.isEmpty())
            if(!Json.GSON.toJsonTree(power).equals(merged.getAsJsonObject("powerDrivers").get("ports")))
                throw invalid(rows.size());
        for(String field:LISTS)if(merged.has(field) && merged.getAsJsonArray(field).size()!=offsets.getOrDefault(field,0))
            throw invalid(rows.size());
    }
}
