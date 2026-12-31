package dev.rsl.core;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Resolve a physical observation without changing the logical observations.json pointers. */
public final class ObservationArchive {
    public static final String EMBEDDED="observations.embedded/1";
    public static final String HISTORY="history.rsev";
    public static final String PLAIN="observations.json";
    public static final List<String> EVENTS=List.of("inventory.operations/1","inventory.flows/1");
    private ObservationArchive() {}

    private static JsonArray array(JsonObject o,String k) {
        return o!=null && o.has(k) && o.get(k).isJsonArray()?o.getAsJsonArray(k):new JsonArray();
    }
    private static String text(JsonObject o,String k,String fallback) {
        return o!=null && o.has(k) && o.get(k).isJsonPrimitive()?o.get(k).getAsString():fallback;
    }
    private static JsonObject report(Path dir) throws IOException {
        var file=dir.resolve("report.json");
        return Files.isRegularFile(file)?Json.read(file):null;
    }
    /** Single-member project exports also have a convenience report at the root. */
    public static Path resolveMember(Path dir) throws IOException {
        if(!Files.isDirectory(dir.resolve("runs")))return dir;
        var root=report(dir);
        String trace=text(root,"trace","");
        if(!trace.startsWith("runs/") || !trace.endsWith("/"+HISTORY))return dir;
        String id=text(root,"runId","");
        if(!id.matches("[a-zA-Z0-9_-]+") || !trace.equals("runs/"+id+"/"+HISTORY))
            throw new IOException("HISTORY_RUN_MISMATCH "+trace);
        Path member=dir.resolve("runs").resolve(id);
        if(!Files.isDirectory(member) || !member.toRealPath().equals(dir.toRealPath().resolve("runs").resolve(id)))
            throw new IOException("MISSING_EMBEDDED_HISTORY "+trace);
        var copy=report(member);
        root.addProperty("trace",HISTORY);
        if(!root.equals(copy))throw new IOException("HISTORY_SUMMARY_MISMATCH "+trace);
        return member;
    }
    private static Path folder(Path run) throws IOException {
        return resolveMember(Files.isRegularFile(run)?run.toAbsolutePath().getParent():run);
    }
    private static boolean detached(Path run) {
        return Files.isRegularFile(run) && run.toString().endsWith(".rsev") && !HISTORY.equals(run.getFileName().toString());
    }
    public static boolean declared(JsonObject summary) throws IOException {
        var tag=new JsonPrimitive(EMBEDDED);
        boolean known=array(summary,"capabilities").contains(tag);
        boolean needed=array(summary,"requiredCapabilities").contains(tag);
        if(known!=needed)throw new IOException("EMBEDDED_DECLARATION_MISMATCH");
        return needed;
    }
    private static void required(JsonObject record,boolean index) throws IOException {
        if(record==null || !record.has("requiredCapabilities"))return;
        if(!record.get("requiredCapabilities").isJsonArray())throw new IOException("HISTORY_CAPABILITIES");
        for(var capability:record.getAsJsonArray("requiredCapabilities")) {
            if(!capability.isJsonPrimitive())throw new IOException("HISTORY_CAPABILITIES");
            String name=capability.getAsString();
            if(!EVENTS.contains(name) && !(index && EMBEDDED.equals(name)))
                throw new IOException("UNSUPPORTED_REQUIRED_EVENT "+capability);
        }
    }
    private static boolean supports(JsonObject record,String key) {
        var caps=array(record,key);
        return EVENTS.stream().allMatch(name->caps.contains(new JsonPrimitive(name)));
    }
    /** Required storage capabilities belong to the envelope, never to native events. */
    public static void validate(JsonObject raw,JsonObject index) throws IOException {
        if(raw==null)throw new IOException("HISTORY_FORMAT");
        required(raw,false);
        required(index,true);
        String revision=text(raw,"semanticRevision",Semantics.V2);
        if(!Semantics.supported(revision))throw new IOException("SEMANTIC_REVISION "+revision);
        boolean modern=Semantics.isV3(revision);
        if(index!=null) {
            if(!(modern?"rsl.events/3":"rsl.events/2").equals(text(index,"format","")))throw new IOException("HISTORY_FORMAT");
            if(!Objects.equals(index.get("runId"),raw.get("runId")))throw new IOException("HISTORY_RUN_MISMATCH");
            if(!revision.equals(text(index,"semanticRevision",Semantics.V2)))throw new IOException("SEMANTIC_REVISION history index");
            if(modern && (!supports(index,"capabilities") || !supports(index,"requiredCapabilities")))
                throw new IOException("HISTORY_CAPABILITIES");
            if(declared(index))validateSummary(raw,index);
        }
        for(var item:array(raw,"trials")) {
            var history=item.getAsJsonObject().getAsJsonObject("history");
            required(history,false);
            if(!revision.equals(text(history,"semanticRevision",Semantics.V2)))
                throw new IOException("SEMANTIC_REVISION trial history");
            if(modern && (history==null || !supports(history,"capabilities") ||
                    !history.has("operations") || !history.get("operations").isJsonArray()))
                throw new IOException("MISSING_REQUIRED_EVENT inventory.operations/1");
        }
    }
    private static void validateSummary(JsonObject raw,JsonObject index) throws IOException {
        var trials=array(raw,"trials");
        var rows=array(index,"trials");
        if(trials.isEmpty() || rows.size()!=trials.size())throw new IOException("TRIAL_SUMMARY_MISMATCH");
        for(int i=0;i<rows.size();i++) {
            var trial=trials.get(i).getAsJsonObject();
            var row=rows.get(i).getAsJsonObject();
            if(!Objects.equals(trial.get("id"),row.get("trial")) ||
                    !Objects.equals(trial.get("duration"),row.get("duration")) ||
                    !new JsonPrimitive(array(trial,"samples").size()).equals(row.get("samples")) ||
                    !new JsonPrimitive(array(trial,"events").size()).equals(row.get("events")) ||
                    !array(trial.getAsJsonObject("history"),"snapshots").equals(row.get("snapshots")))
                throw new IOException("TRIAL_SUMMARY_MISMATCH "+i);
        }
        if(raw.has("logicTrace")) {
            var trace=raw.getAsJsonObject("logicTrace");
            var internal=trace.getAsJsonObject("internal");
            if(!Objects.equals(trace.get("eventScope"),index.get("eventScope")) || internal==null ||
                    !Objects.equals(internal.get("count"),index.get("internalEvents")) ||
                    !new JsonPrimitive(internal.has("payload")).equals(index.get("internalEventsEmbedded")))
                throw new IOException("HISTORY_SUMMARY_MISMATCH logicTrace");
        }
    }
    private static Reader input(Path file) throws IOException {
        var bytes=Files.newInputStream(file);
        try { return new InputStreamReader(new GZIPInputStream(bytes,65536),UTF_8); }
        catch(IOException ex) { bytes.close();throw ex; }
    }
    // Reading the first field is enough to determine which carrier may be used.
    // An unmarked old plain original remains usable if its optional old history is damaged.
    private static JsonObject header(Path file,boolean optional) throws IOException {
        try(var reader=new JsonReader(input(file))) {
            reader.beginObject();
            while(reader.hasNext()) {
                if("index".equals(reader.nextName()))return Json.GSON.fromJson(reader,JsonObject.class);
                reader.skipValue();
            }
        } catch(IOException|JsonParseException|IllegalStateException failure) {
            if(!optional)throw new IOException("HISTORY_FORMAT "+file,failure);
        }
        return null;
    }
    private record Location(Path dir,JsonObject report,boolean embedded) {
        Path file() { return dir.resolve(embedded?HISTORY:PLAIN); }
    }
    private static Location locate(Path run) throws IOException {
        if(detached(run))throw new IOException("HISTORICAL_OBSERVATIONS_ONLY "+run);
        var dir=folder(run);
        var manifest=report(dir);
        if(manifest!=null && manifest.has("history") && !manifest.get("history").isJsonObject())
            throw new IOException("HISTORY_FORMAT report.json");
        var summary=manifest==null?null:manifest.getAsJsonObject("history");
        boolean expected=declared(summary);
        Path packed=dir.resolve(HISTORY);
        if(expected && !Files.isRegularFile(packed))throw new IOException("MISSING_EMBEDDED_HISTORY "+packed);
        if(!expected && HISTORY.equals(text(manifest,"trace","")))throw new IOException("EMBEDDED_DECLARATION_MISMATCH");
        boolean plain=Files.isRegularFile(dir.resolve(PLAIN));
        if(manifest!=null && Files.isRegularFile(packed)) {
            var index=header(packed,!expected);
            if(expected!=declared(index))throw new IOException("EMBEDDED_DECLARATION_MISMATCH");
            if(expected) {
                required(index,true);
                if(!HISTORY.equals(text(manifest,"trace","")) || !summary.equals(index) || !HISTORY.equals(text(index,"file","")))
                    throw new IOException("HISTORY_SUMMARY_MISMATCH");
            }
        }
        if(manifest==null && plain && Files.isRegularFile(packed) && declared(header(packed,true)))
            throw new IOException("MISSING_REPORT "+dir);
        return new Location(dir,manifest,expected);
    }
    public static boolean embedded(Path run) throws IOException { return !detached(run) && locate(run).embedded(); }
    public static boolean hasOriginal(Path run) throws IOException {
        return !detached(run) && Files.isRegularFile(locate(run).file());
    }
    public static Path originalFile(Path run) throws IOException {
        return locate(run).file();
    }
    public static JsonObject readOriginal(Path run) throws IOException {
        var location=locate(run);
        if(location.embedded())return read(location.file(),location.report()).getAsJsonObject("observations");
        if(!Files.isRegularFile(location.file()))throw new IOException("MISSING_OBSERVATIONS "+location.dir());
        var raw=ObservationJson.read(location.file());
        validate(raw,null);
        return raw;
    }
    /** Require a matching run report. Standalone .rsev files can only be inspected via readHistory. */
    public static JsonObject readEmbedded(Path run) throws IOException {
        var location=locate(run);
        if(!location.embedded())throw new IOException("MISSING_EMBEDDED_HISTORY "+run);
        return read(location.file(),location.report());
    }
    public static JsonObject readHistory(Path run) throws IOException {
        var file=Files.isRegularFile(run)?run:resolveMember(run).resolve(HISTORY);
        return read(file,HISTORY.equals(file.getFileName().toString())?report(file.toAbsolutePath().getParent()):null);
    }
    private static JsonObject read(Path file,JsonObject manifest) throws IOException {
        try(var input=input(file)) {
            var data=ObservationJson.read(input);
            if(data==null || !data.has("index") || !data.has("observations"))throw new IOException("HISTORY_FORMAT");
            var index=data.getAsJsonObject("index");
            var raw=data.getAsJsonObject("observations");
            validate(raw,index);
            if(manifest!=null) {
                if(declared(index)!=declared(manifest.getAsJsonObject("history")))throw new IOException("EMBEDDED_DECLARATION_MISMATCH");
                if(declared(index)) {
                    verifyBinding(manifest,index,raw,data.get("branch"));
                    Path plain=file.resolveSibling(PLAIN);
                    if(Files.isRegularFile(plain) && !raw.equals(ObservationJson.read(plain)))
                        throw new IOException("ORIGINALS_CONFLICT "+plain);
                }
            }
            return data;
        } catch(EOFException|ZipException invalid) {
            throw new IOException("HISTORY_CORRUPT "+file,invalid);
        } catch(JsonParseException|ClassCastException|IllegalStateException invalid) {
            throw new IOException("HISTORY_FORMAT "+file,invalid);
        }
    }
    public static void verifyBinding(JsonObject manifest,JsonObject index,JsonObject raw,JsonElement branch) throws IOException {
        if(!declared(index) || !index.equals(manifest.get("history")) || !HISTORY.equals(text(index,"file","")) ||
                !HISTORY.equals(text(manifest,"trace","")))throw new IOException("HISTORY_SUMMARY_MISMATCH");
        String subject=manifest.has("fixtureId")?"fixtureId":"candidateId";
        for(String k:List.of("runId",subject,"profileId","specId","planId","designId","advancedGt"))
            if(!manifest.has(k) || !manifest.get(k).equals(raw.get(k.equals(subject)?"candidateId":k)))
                throw new IOException("HISTORY_RUN_MISMATCH "+k);
        if(!text(manifest,"semanticRevision",Semantics.V2).equals(text(raw,"semanticRevision",Semantics.V2)))
            throw new IOException("SEMANTIC_REVISION report.json");
        if(!Objects.equals(manifest.get("branch"),branch))throw new IOException("BRANCH_MISMATCH history.rsev");
        if(array(raw,"trials").size()>1 && !TrialArchive.canReconstruct(raw))
            throw new IOException("ISOLATED_TRIAL_MISMATCH missing reconstruction");
    }
}
