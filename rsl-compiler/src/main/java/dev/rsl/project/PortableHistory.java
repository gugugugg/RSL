package dev.rsl.project;

import com.google.gson.*;
import dev.rsl.core.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Only public, named execution records may accompany a selected blueprint. */
final class PortableHistory {
    private static final Set<String> RUN_FILES=Set.of("acceptance.json","scenario.json","report.json","observations.json",
            "profile-check.json","tick-usage.json","reservation.json","execution.json","site.json","history.rsev",
            "installation.json","native-started.json");
    private static final Set<String> OBSERVED=words("runId designId candidateId profileId profileCheck specId planId receipt "+
            "minecraft dimension seed mounts ports powerDrivers cells initialContentsByTrial spatialSamples injections teardown "+
            "players chunkMode chunkActivity site trials advancedGt maxGt tickUsage eventCounts dimensions "+
            "playerParticipation chunkCommands transfers overlays portalLinks");
    private static final Set<String> REPORT=words("schema measurementOnly specId profileId candidateId fixtureId designId "+
            "runId test runs environment assertions ports observedEdges inputs checks diagnostics trace status semanticRevision "+
            "obligations profileCheck planId rootJobId member role advancedGt reservedGt mapping candidateRevision specRevision "+
            "worldRevision groupRunId members rule revision bindings report unfinished kind metrics unappliedActions "+
            "warnings assertionStatus unverifiedRequirements timingSemantics sampleCoverage unexecuted uncovered complete history branch teardown");
    private static final Set<String> SCENARIO=words("specId name target environment mounts conditions trials dependencies");
    private static final Set<String> GROUP=words("specId revision rule members");
    private static final Set<String> ALLOCATION=words("allocation reservedGt rootJobId runId candidateId specId member role specRevision planId");
    private static final Map<String,Set<String>> FIELDS=Map.ofEntries(
            Map.entry("report.json",REPORT),Map.entry("observations.json",OBSERVED),
            Map.entry("reservation.json",ALLOCATION),Map.entry("native-started.json",ALLOCATION),
            Map.entry("tick-usage.json",words("advancedGt maxGt tickUsage")),
            Map.entry("installation.json",words("candidateId profileId specId planId parts ports fixtures environment inputPolicy trials")),
            Map.entry("execution.json",words("mode serverEndTicks levelTicks observedTicksPerSecond seed elapsedMs minecraft peakSampledHeapBytes runId")),
            Map.entry("site.json",words("status seed minY maxY rules chunks conflicts unknown assumptions dimensions")),
            Map.entry("profile-check.json",words("compiled running identical status references referencesByRegistry changedMods changedSettings "+
                    "packsChanged compiledPacks runningPacks conflicts usedChanges unusedChanges semanticGaps")));
    private static final Pattern PRIVATE=Pattern.compile("(?i)(password|passwd|pwd|credential|authorization|bearer|accesskey|"+
            "apikey|privatekey|secret|sessionid|cookie|token|webhook|connectionstring|providerkey|clientkey|oauth)");
    private static final Pattern LOCAL=Pattern.compile("(?i)(?:^|[\\s\"'=])(?:[a-z]:[\\\\/]|\\\\\\\\|/(?:home|tmp|mnt|users|"+
            "var|opt|root|private|srv|media|volumes)/|file:/+)|(?:bearer\\s+|sk-[a-z0-9_-]{8,}|https?://[^\\s/]+:[^\\s@]+@)");
    private static Set<String> words(String names) { return Set.of(names.split(" ")); }
    private final JsonObject bundle;
    private final List<String> included,omitted;
    private final JsonArray redactions=new JsonArray(), external=new JsonArray();
    private final LinkedHashSet<String> runs=new LinkedHashSet<>();

    PortableHistory(JsonObject bundle,List<String> included,List<String> omitted) {
        this.bundle=bundle;this.included=included;this.omitted=omitted;
        bundle.add("redactions",redactions);
        bundle.add("externalBaselines",external);
    }

    private static boolean privateField(String key) {
        return PRIVATE.matcher(key.replaceAll("[^a-zA-Z]","")).find();
    }
    static boolean local(JsonElement node) {
        return node!=null && node.isJsonPrimitive() && node.getAsJsonPrimitive().isString()
                && LOCAL.matcher(node.getAsString()).find();
    }
    private void select(JsonObject record,Set<String> fields,String label) {
        for (String field:List.copyOf(record.keySet())) if (!fields.contains(field)) {
            record.remove(field);
            redactions.add(label+"#"+(LOCAL.matcher(field).find()?"local-path":field));
        }
    }
    private void scrub(JsonElement node,String label) {
        if (node.isJsonObject()) {
            for (var it=node.getAsJsonObject().entrySet().iterator();it.hasNext();) {
                var pair=it.next();
                String key=pair.getKey();
                if (privateField(key) || LOCAL.matcher(key).find() || local(pair.getValue())) {
                    it.remove();
                    redactions.add(label+"#"+(LOCAL.matcher(key).find()?"local-path":key));
                } else scrub(pair.getValue(),label);
            }
        } else if (node.isJsonArray()) {
            for (var it=node.getAsJsonArray().iterator();it.hasNext();) {
                var value=it.next();
                if (local(value)) { it.remove();redactions.add(label+"#local-path"); }
                else scrub(value,label);
            }
        }
    }

    private static List<JsonObject> scenarios(JsonObject document) {
        if (!document.has("members")) return List.of(document);
        var list=new ArrayList<JsonObject>();
        for (var row:document.getAsJsonArray("members")) list.add(row.getAsJsonObject().getAsJsonObject("scenario"));
        return list;
    }
    /** Locators are replaced by bundle-relative attachment points, never by a copy of the world. */
    JsonObject portableSpec(JsonObject original,boolean describe) throws IOException {
        var document=original.deepCopy();
        if (document.has("members")) {
            select(document,GROUP,"acceptance");
            for (var item:document.getAsJsonArray("members")) select(item.getAsJsonObject(),Set.of("role","scenario"),"member");
        }
        for (var scenario:scenarios(document)) {
            select(scenario,SCENARIO,"scenario");
            var deps=scenario.getAsJsonObject("dependencies");
            if (deps==null) continue;
            if (deps.has("environmentLayers")) scrub(deps.get("environmentLayers"),"environmentLayers");
            if (!deps.has("worldBaseline")) continue;
            var baseline=deps.getAsJsonObject("worldBaseline");
            if (!baseline.has("locationFormat") || baseline.get("locationFormat").getAsInt()!=1)
                throw new IOException("LEGACY_WORLD_LOCATION 原规格绑定本机路径，请先另存可迁移的场地规格");
            String revision=baseline.get("revision").getAsString();
            String folder="external/"+revision+"/";
            var world=scenario.getAsJsonObject("conditions").getAsJsonObject("world");
            var needed=new ArrayList<String>();
            if (world.has("source")) {
                world.addProperty("source",folder+"base");
                needed.add(folder+"base");
            }
            if (world.has("overlays")) {
                int index=0;
                for (var item:world.getAsJsonArray("overlays")) {
                    String name=folder+"overlay-"+index++;
                    item.getAsJsonObject().addProperty("source",name);
                    needed.add(name);
                }
            }
            if (baseline.has("missing")) {
                var missing=baseline.getAsJsonArray("missing");
                for (int i=0;i<missing.size();i++) missing.set(i,new JsonPrimitive("missing-source-"+i));
            }
            if (describe) external.add(Json.obj("test",scenario.get("name"),"revision",revision,
                    "attachments",needed,"included",false));
        }
        return document;
    }

    private boolean compressed(ZipOutputStream zip,Path file,String path,String label,String id) throws IOException {
        try (var source=new BufferedInputStream(Files.newInputStream(file))) {
            source.mark(2);
            if (source.read()!=0x1f || source.read()!=0x8b) return false;
            source.reset();
            JsonObject record;
            try (var input=new InputStreamReader(new GZIPInputStream(source),StandardCharsets.UTF_8)) {
                record=JsonParser.parseReader(input).getAsJsonObject();
            } catch (JsonParseException|IllegalStateException|IOException corrupt) {
                omitted.add(label);return true;
            }
            var header=record.get("index");
            var payload=record.get("observations");
            if (header==null || !header.isJsonObject() || payload==null || !payload.isJsonObject() ||
                    !"rsl.events/2".equals(string(header.getAsJsonObject(),"format")) ||
                    !id.equals(string(header.getAsJsonObject(),"runId")) || !id.equals(string(payload.getAsJsonObject(),"runId"))) {
                omitted.add(label);return true;
            }
            checkCandidate(payload.getAsJsonObject(),id);
            select(record,Set.of("index","observations"),label);
            select(header.getAsJsonObject(),Set.of("format","runId","file","trials"),label);
            select(payload.getAsJsonObject(),OBSERVED,label);
            scrub(record,label);
            var bytes=new ByteArrayOutputStream();
            try (var output=new OutputStreamWriter(new GZIPOutputStream(bytes),StandardCharsets.UTF_8)) {
                Json.GSON.toJson(record,output);
            }
            zip.putNextEntry(new ZipEntry(path));
            bytes.writeTo(zip);
            zip.closeEntry();
            included.add(path);
            return true;
        }
    }

    static void bind(Path root,Path file) throws IOException {
        if (!Files.isRegularFile(file)) return;
        var document=Json.read(file);
        var changed=false;
        for (var scenario:scenarios(document)) {
            var deps=scenario.getAsJsonObject("dependencies");
            if (deps==null || !deps.has("worldBaseline")) continue;
            var baseline=deps.getAsJsonObject("worldBaseline");
            if (!baseline.has("locationFormat")) continue;
            var world=scenario.getAsJsonObject("conditions").getAsJsonObject("world");
            String id=baseline.get("revision").getAsString();
            if (!id.matches("[A-Za-z0-9_-]+")) throw new IOException("INVALID_WORLD_REVISION "+id);
            var folder=root.resolve("external").resolve(id);
            if (world.has("source")) world.addProperty("source",folder.resolve("base").toString());
            if (world.has("overlays")) {
                int index=0;
                for (var row:world.getAsJsonArray("overlays"))
                    row.getAsJsonObject().addProperty("source",folder.resolve("overlay-"+index++).toString());
            }
            changed=true;
        }
        if (changed) Json.write(file,document);
    }

    private void include(ZipOutputStream zip,Path input,String id) throws IOException {
        String name=input.getFileName().toString();
        String label=id+"/"+name;
        if (!RUN_FILES.contains(name) || !Files.isRegularFile(input,LinkOption.NOFOLLOW_LINKS)) {
            omitted.add(label);return;
        }
        String path="out/runs/"+label;
        if (included.contains(path)) return;
        String content;
        if (name.equals("history.rsev")) {
            if (compressed(zip,input,path,label,id)) return;
            var lines=new StringBuilder();
            try (var reader=Files.newBufferedReader(input)) {
                String line;
                while ((line=reader.readLine())!=null) {
                    var row=JsonParser.parseString(line).getAsJsonObject();
                    if (lines.isEmpty()?!"rsl.observed-world/1".equals(string(row,"format")):
                            !row.has("gt") || !row.has("phase") || !row.has("delta") && !row.has("event")) {
                        omitted.add(label);return;
                    }
                    int count=redactions.size();
                    scrub(row,label);
                    if (count!=redactions.size()) {omitted.add(label);return;}
                    lines.append(Json.GSON.toJson(row)).append('\n');
                }
            } catch (JsonParseException|IllegalStateException|java.nio.charset.CharacterCodingException failure) {omitted.add(label);return;}
            content=lines.toString();
        } else {
            var record=Json.read(input);
            if (name.equals("scenario.json") || name.equals("acceptance.json")) {
                if (!Objects.equals(record.get("specId"),bundle.get("specId"))) throw new IOException("SPEC_ID_MISMATCH "+label);
                record=portableSpec(record,false);
            } else {
                select(record,FIELDS.get(name),label);
                if (name.equals("report.json") && record.has("members")) {
                    record.addProperty("report","report.json");
                    for (var member:record.getAsJsonArray("members")) {
                        var child=member.getAsJsonObject();
                        select(child,REPORT,label);
                        child.addProperty("report","../"+string(child,"runId")+"/report.json");
                    }
                }
                scrub(record,label);
            }
            content=Json.PRETTY.toJson(record);
        }
        ProjectArchive.add(zip,path,content);
        included.add(path);
    }
    private static String string(JsonObject object,String key) {
        return object.has(key)?object.get(key).getAsString():"";
    }
    private void snapshot(ZipOutputStream zip,Path dir,Path file) throws IOException {
        var location=dir.relativize(file).toString().replace('\\','/');
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file.getParent())
                || Files.isSymbolicLink(dir.resolve("history")) || Files.isSymbolicLink(dir))
            throw new IOException("MISSING_SNAPSHOT "+location);
        var report=Json.read(dir.resolve("report.json"));
        String id=string(report,"runId");
        if (!id.matches("[a-zA-Z0-9_-]+") || !dir.endsWith(id)) throw new IOException("SNAPSHOT_RUN_MISMATCH "+location);
        checkCandidate(report,id);
        var observed=Json.read(dir.resolve("observations.json"));
        var image=Json.read(file);
        if (!"rsl.pre/2".equals(string(image,"format")) || !"pre".equals(string(image,"phase"))
                || !id.equals(string(image,"parent")) || !id.equals(string(observed,"runId")))
            throw new IOException("SNAPSHOT_RUN_MISMATCH "+id);
        for (String key:List.of("candidateId","profileId","specId"))
            if (!Objects.equals(report.get(key),image.get(key)) || !Objects.equals(report.get(key),observed.get(key)))
                throw new IOException("SNAPSHOT_RUN_MISMATCH "+id+" "+key);
        boolean matched=false;
        for (var row:observed.getAsJsonArray("trials")) {
            var trial=row.getAsJsonObject();
            if (!Objects.equals(trial.get("id"),image.get("trial")) || !trial.has("history")) continue;
            var history=trial.getAsJsonObject("history");
            if (!history.has("snapshots")) continue;
            for (var item:history.getAsJsonArray("snapshots")) {
                var saved=item.getAsJsonObject();
                if (location.equals(string(saved,"path")) && saved.has("saved") && saved.get("saved").getAsBoolean()
                        && List.of("gt","phase","trial","cursors").stream().allMatch(k->Objects.equals(saved.get(k),image.get(k))))
                    matched=true;
            }
        }
        if (!matched) throw new IOException("SNAPSHOT_NOT_RECORDED "+id+"/"+location);
        String path="out/runs/"+id+"/"+location;
        if (included.contains(path)) return;
        int count=redactions.size();
        select(image,words("format gt phase trial parent candidateId specId profileId game cursors worlds"),id);
        scrub(image,id);
        // Partial checkpoints cannot be restored faithfully. Never remove fields and label them intact.
        if (count!=redactions.size()) throw new IOException("SNAPSHOT_PRIVATE_FIELDS "+id+"/"+location);
        if (!runs.contains(id)) add(zip,dir);
        ProjectArchive.add(zip,path,Json.PRETTY.toJson(image)+"\n");
        included.add(path);
        var selected=bundle.has("snapshots")?bundle.getAsJsonArray("snapshots"):new JsonArray();
        selected.add(Json.obj("runId",id,"trial",image.get("trial"),"gt",image.get("gt"),"file",path));
        bundle.add("snapshots",selected);
    }
    void add(ZipOutputStream zip,Path item) throws IOException {
        item=item.toAbsolutePath().normalize();
        var owner=ProjectArchive.snapshotOwner(item);
        if (owner.isPresent()) {snapshot(zip,owner.get(),item);return;}
        boolean directory=Files.isDirectory(item,LinkOption.NOFOLLOW_LINKS);
        Path dir=directory?item:item.getParent();
        var reportFile=dir.resolve("report.json");
        if (!Files.isRegularFile(reportFile,LinkOption.NOFOLLOW_LINKS)) {omitted.add(item.getFileName().toString());return;}
        var report=Json.read(reportFile);
        String id=string(report,"runId");
        if (!id.matches("[a-zA-Z0-9_-]+") || !Objects.equals(report.get("specId"),bundle.get("specId")))
            throw new IOException("RUN_SCOPE_MISMATCH "+id);
        if (report.has("members")) {
            for (var member:report.getAsJsonArray("members")) checkCandidate(member.getAsJsonObject(),id);
        } else checkCandidate(report,id);
        if (directory) {
            if (!runs.add(id)) return;
            try (var files=Files.list(dir)) {
                for (var file:files.sorted().toList()) include(zip,file,id);
            }
        } else include(zip,item,id);
        bundle.add("runs",Json.GSON.toJsonTree(runs));
    }
    private void checkCandidate(JsonObject record,String run) throws IOException {
        for (String key:List.of("candidateId","profileId","designId","specId"))
            if (!Objects.equals(record.get(key),bundle.get(key))) throw new IOException("RUN_SCOPE_MISMATCH "+run+" "+key);
    }
}
