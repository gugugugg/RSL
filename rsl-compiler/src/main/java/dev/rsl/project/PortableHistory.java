package dev.rsl.project;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Installation;
import dev.rsl.core.Json;
import dev.rsl.core.ObservationArchive;
import dev.rsl.core.ObservationJson;
import dev.rsl.core.Semantics;
import dev.rsl.core.Scenario;
import dev.rsl.core.TrialArchive;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Only public, named execution records may accompany a selected blueprint. */
final class PortableHistory {
    static final Set<String> RUN_FILES=Set.of("acceptance.json","scenario.json","report.json","observations.json",
            "profile-check.json","tick-usage.json","reservation.json","execution.json","site.json","history.rsev",
            "installation.json","native-started.json","branch.json");
    private static final Set<String> OBSERVED=words("runId designId candidateId fixtureId profileId profileCheck specId planId receipt "+
            "minecraft dimension seed mounts ports powerDrivers cells initialContentsByTrial spatialSamples injections teardown "+
            "players chunkMode chunkActivity site trials advancedGt maxGt tickUsage eventCounts dimensions "+
            "playerParticipation chunkCommands transfers overlays portalLinks semanticRevision trialIndex "+
            "keepExisting initialStateChanges capabilities requiredCapabilities world sitesByTrial worldsByTrial isolation");
    private static final Set<String> HISTORY_INDEX=words("format runId file trials semanticRevision capabilities requiredCapabilities");
    private static final Set<String> TRACE_INDEX=words("format runId file trials semanticRevision capabilities requiredCapabilities "+
            "eventScope internalEvents internalEventsEmbedded");
    private static final Set<String> TRACE_FIELDS=words("format eventScope storage internal");
    private static final Set<String> STORAGE_FIELDS=words("phase part local world source installedLit block observedLit");
    private static final Set<String> SOURCE_FIELDS=words("file line column start end path reason chain");
    private static final Set<String> INTERNAL_FIELDS=words("file count sequence setupGtOffset encoding payload snapshots");
    private static final Set<String> EVENT_FIELDS=words("gt phase stage kind dimension nativeTime actionSeq world block publicSeq");
    private static final Set<String> PHASES=Set.of("tick","action");
    private static final Set<String> STAGES=Set.of("setup","timeline","teardown");
    private static final Set<String> KINDS=Set.of("dispatch","power","repeater","state");
    private static final Set<String> XYZ=Set.of("x","y","z");
    private static final Pattern RESOURCE=Pattern.compile("[a-z0-9_.-]+:[a-z0-9_.-]+(?:/[a-z0-9_.-]+)*");
    private static final Set<String> REPORT=words("schema measurementOnly specId profileId candidateId fixtureId designId "+
            "runId test runs environment assertions ports observedEdges inputs checks diagnostics trace status semanticRevision "+
            "obligations profileCheck planId rootJobId member role advancedGt reservedGt mapping candidateRevision specRevision "+
            "worldRevision groupRunId members rule revision bindings report unfinished kind metrics unappliedActions "+
            "warnings assertionStatus unverifiedRequirements timingSemantics sampleCoverage unexecuted uncovered complete history branch teardown "+
            "attempt caseIndex baseSpecId level snapshotAttempt transport initialStateChanges protocols truthCoverage coverage coverageTotals");
    private static final Set<String> SCENARIO=words("specId name target environment mounts conditions trials dependencies");
    private static final Set<String> GROUP=words("specId revision rule members semanticRevision");
    private static final Set<String> ALLOCATION=words("allocation allocations reservedGt rootJobId groupRunId parentRunId runId candidateId specId "+
            "member role specRevision planId attempt semanticRevision trialIndex caseIndex baseSpecId");
    private static final Set<String> BRANCH=words("parentRunId baseSpecId at phase trial exploratory mode comparison baseSpecRevision "+
            "baseGroupRunId baseMember baseRole identities observeHistory inputs snapshot attemptedLevel recoveryStatus evidence "+
            "checkpoint reason firstDifference inheritVerdict prefixVerified caseIndex case");
    private static final Map<String,Set<String>> FIELDS=Map.ofEntries(
            Map.entry("report.json",REPORT),Map.entry("observations.json",OBSERVED),
            Map.entry("reservation.json",ALLOCATION),Map.entry("native-started.json",ALLOCATION),Map.entry("branch.json",BRANCH),
            Map.entry("tick-usage.json",words("advancedGt maxGt tickUsage receipt trialIndex")),
            Map.entry("installation.json",words("candidateId profileId specId planId parts ports fixtures environment inputPolicy trials semanticRevision")),
            Map.entry("execution.json",words("mode serverEndTicks levelTicks observedTicksPerSecond seed elapsedMs minecraft peakSampledHeapBytes runId trials")),
            Map.entry("site.json",words("status seed minY maxY rules chunks conflicts unknown assumptions dimensions")),
            Map.entry("profile-check.json",words("compiled running identical status references referencesByRegistry changedMods changedSettings "+
                    "packsChanged compiledPacks runningPacks conflicts usedChanges unusedChanges semanticGaps")));
    private static final Pattern PRIVATE=Pattern.compile("(?i)(password|passwd|pwd|credential|authorization|bearer|accesskey|"+
            "apikey|privatekey|secret|sessionid|cookie|token|webhook|connectionstring|providerkey|clientkey|oauth)");
    private static final Pattern LOCAL=Pattern.compile("(?i)(?:^|[\\s\"'=])(?:[a-z]:[\\\\/]|\\\\\\\\|/(?:home|tmp|mnt|users|"+
            "var|opt|root|private|srv|media|volumes)/|file:/+)|(?:bearer\\s+|sk-[a-z0-9_-]{8,}|https?://[^\\s/]+:[^\\s@]+@)");
    private static Set<String> words(String names) { return Set.of(names.split(" ")); }

    static boolean attachment(String name) {
        String[] path=name.split("/");
        if (path.length<4 || !path[2].matches("[a-zA-Z0-9_-]+")) return false;
        if (path.length==4) return RUN_FILES.contains(path[3]);
        return path.length==6 && path[3].equals("history") && path[4].matches("[0-9]+")
                && path[5].matches("pre--?[0-9]+[.]rssp");
    }
    private final JsonObject bundle;
    private final boolean compact;
    private final List<String> included,omitted;
    private final JsonArray redactions=new JsonArray(), external=new JsonArray();
    private final LinkedHashSet<String> runs=new LinkedHashSet<>();
    private final Set<String> pins=new HashSet<>(),contacts=new HashSet<>(),trials=new HashSet<>();
    private final List<JsonObject> mappings=new ArrayList<>(),installed=new ArrayList<>();
    private String checkedPayload;
    private Set<String> checkedParts;
    private long checkedCount;

    PortableHistory(JsonObject bundle,List<String> included,List<String> omitted,boolean compact,
                    Blueprint bp,List<JsonObject> plans) {
        this.bundle=bundle;this.included=included;this.omitted=omitted;
        this.compact=compact;
        bundle.add("redactions",redactions);
        bundle.add("externalBaselines",external);
        // Scope exceptional names to the selected physical blueprint, not a key supplied by the report.
        for(var port:bp.ports())if(privateField(port.name()))pins.add(port.name());
        var trace=bp.metadata().getAsJsonObject("traceData");
        if(trace!=null && trace.has("ports"))for(var item:trace.getAsJsonArray("ports")) {
            var row=item.getAsJsonObject();
            String name=string(row,"name");
            if(row.has("pos") && row.has("part") && privateField(name))contacts.add(name);
        }
        if(!pins.isEmpty())for(var plan:plans) {
            var spec=Json.GSON.fromJson(plan,Scenario.class);
            for(var trial:spec.trials())trials.add(trial.id());
            mappings.add(spec.mapping(bp));
            var installation=Installation.of(bp,spec);
            var expected=new JsonObject();
            for(var p:bp.ports())if(pins.contains(p.name())) {
                var port=Json.obj("part",p.part(),"direction",p.direction(),"type",p.type(),"face",p.face(),
                        "local",p.pos(),"world",installation.world(p.part(),p.pos()));
                if(Installation.electricalInput(p))port.add("drive",Json.GSON.toJsonTree(installation.world(p.part(),p.outside())));
                expected.add(p.name(),port);
            }
            installed.add(expected);
        }
    }

    private static boolean privateField(String key) {
        return PRIVATE.matcher(key.replaceAll("[^a-zA-Z]","")).find();
    }
    static boolean local(JsonElement node) {
        return node!=null && node.isJsonPrimitive() && node.getAsJsonPrimitive().isString()
                && LOCAL.matcher(node.getAsString()).find();
    }
    // WorldCopy puts absolute plan, directory and source names into each world's receipt.
    // Keep bundle-relative references such as trials/0/run-... and history/0/pre-0.rssp.
    private static boolean localLocator(String key,JsonElement value) {
        if (!key.equals("plan") && !key.equals("directory") && !key.equals("source")
                && !key.equals("path") && !key.equals("snapshot")) return false;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return false;
        String path=value.getAsString().replace('\\','/');
        return path.startsWith("/") || path.startsWith("../") || path.contains("/../");
    }
    private void select(JsonObject record,Set<String> fields,String label) {
        for (String field:List.copyOf(record.keySet())) if (!fields.contains(field)) {
            record.remove(field);
            redactions.add(label+"#"+(LOCAL.matcher(field).find()?"local-path":field));
        }
        if (record.has("branch") && record.get("branch").isJsonObject())
            select(record.getAsJsonObject("branch"),BRANCH,label);
    }
    private void scrub(JsonElement node,String label) throws IOException {
        new Scrubber(label).visit(node,null);
    }

    /** The observation decoder shares only equal pin maps. Inspect each one
     * once, accounting for its redactions at every occurrence in the archive. */
    private final class Scrubber {
        private final String label;
        private final Map<String,Boolean> privateNames=new HashMap<>();
        private final Map<JsonObject,List<JsonElement>> checkedPins=new IdentityHashMap<>();

        Scrubber(String label) { this.label=label; }

        private void pins(JsonObject values,String path) throws IOException {
            var prior=checkedPins.get(values);
            if(prior!=null) {
                prior.forEach(redactions::add);
                return;
            }
            int before=redactions.size();
            visit(values,path);
            checkedPins.put(values,before==redactions.size()?List.of():
                    List.copyOf(redactions.asList().subList(before,redactions.size())));
        }

        private String child(String path,String key) {
            if(path==null || pins.isEmpty() && contacts.isEmpty())return null;
            if(path.equals("report.inputs"))return trials.contains(key)?"report.inputs.*":null;
            if(key.contains("."))return null;
            if(path.equals("report") && key.equals("members"))return "report";
            return path.isEmpty()?key:path+"."+key;
        }

        private boolean port(String path,String key,JsonElement value) throws IOException {
            if(path==null || LOCAL.matcher(key).find())return false;
            if(path.equals("report.observedEdges")) {
                for(String separator:List.of("/", ".")) {
                    int first=key.indexOf(separator),last=key.lastIndexOf(separator);
                    if(first>0 && last>first && trials.contains(key.substring(0,first)) &&
                            pins.contains(key.substring(first+1,last)) &&
                            Set.of("firstRise","firstFall").contains(key.substring(last+1))) {
                        if(value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() &&
                                value.getAsString().matches("-?[0-9]+"))return true;
                        throw new IOException("NONPORTABLE_PORT_EVIDENCE "+label+" "+path+" "+key);
                    }
                }
                return false;
            }
            boolean contact=path.endsWith(".contacts") || path.endsWith(".beforeValues") || path.endsWith(".afterValues");
            if(!pins.contains(key) && !(contact && contacts.contains(key)))return false;
            var scalar=value.isJsonPrimitive()?value.getAsJsonPrimitive():null;
            boolean valid;
            switch(path) {
                case "observations.ports" -> valid=installed.stream().anyMatch(row->value.equals(row.get(key)));
                case "report.mapping" -> valid=mappings.stream().anyMatch(row->value.equals(row.get(key)));
                case "report.ports" -> valid=scalar!=null && scalar.isString() &&
                        Set.of("PASS","FAIL","INCONCLUSIVE","ERROR").contains(scalar.getAsString());
                case "observations.trials.samples.values","observations.trials.samples.contacts","observations.trials.samples.drivers",
                     "observations.trials.setupSamples.values","observations.trials.setupSamples.contacts","observations.trials.setupSamples.drivers",
                     "observations.trials.events.beforeValues","observations.trials.events.afterValues",
                     "report.diagnostics.upstreamPath.beforeValues","report.diagnostics.upstreamPath.afterValues",
                     "report.inputs.*","report.checks.trials.observations.initial","report.checks.trials.observations.observed",
                     "report.obligations.trials.cycles.inputs","report.obligations.trials.cycles.expected",
                     "report.obligations.trials.cycles.observed","report.obligations.initialState.trials.observations.initial",
                     "report.obligations.initialState.trials.observations.observed" ->
                        valid=scalar!=null && (scalar.isBoolean() || scalar.isNumber() && scalar.getAsString().matches("[0-9]|1[0-5]"));
                case "report.obligations.model.outputBits" ->
                        valid=scalar!=null && scalar.isNumber() && scalar.getAsString().matches("[0-9]+");
                default -> {return false;}
            }
            if(!valid)throw new IOException("NONPORTABLE_PORT_EVIDENCE "+label+" "+path+" "+key);
            return true;
        }

        void visit(JsonElement node,String path) throws IOException {
            if(node.isJsonObject()) {
                for(var it=node.getAsJsonObject().entrySet().iterator();it.hasNext();) {
                    var pair=it.next();
                    String key=pair.getKey();
                    var value=pair.getValue();
                    if(privateNames.computeIfAbsent(key,k->privateField(k) || LOCAL.matcher(k).find()) && !port(path,key,value) ||
                            local(value) || localLocator(key,value)) {
                        it.remove();
                        redactions.add(label+"#"+(LOCAL.matcher(key).find()?"local-path":key));
                    } else if(value.isJsonObject() && switch(key) {
                        case "values","contacts","drivers","beforeValues","afterValues" -> true;
                        default -> false;
                    })pins(value.getAsJsonObject(),child(path,key));
                    else if(!value.isJsonPrimitive())visit(value,child(path,key));
                }
            } else if(node.isJsonArray()) {
                for(var it=node.getAsJsonArray().iterator();it.hasNext();) {
                    var value=it.next();
                    if(local(value)) { it.remove();redactions.add(label+"#local-path"); }
                    else visit(value,path);
                }
            }
        }
    }

    // An embedded payload is an archive of its own. Check every field before
    // copying it verbatim. The optional spool file is never an attachment.
    private static boolean traceEvent(String line,Set<String> parts) throws IOException {
        var in=new JsonReader(new StringReader(line));
        in.setStrictness(Strictness.STRICT);
        var fields=new HashSet<String>();
        in.beginObject();
        while(in.hasNext()) {
            var key=in.nextName();
            if(!fields.add(key))return false;
            switch(key) {
                case "gt","actionSeq","publicSeq","before","after","nativeTime" -> {
                    if(in.peek()!=JsonToken.NUMBER)return false;
                    in.nextLong();
                }
                case "world" -> {
                    var coordinates=new HashSet<String>();
                    in.beginObject();
                    while(in.hasNext()) {
                        if(!coordinates.add(in.nextName()) || in.peek()!=JsonToken.NUMBER)return false;
                        in.nextInt();
                    }
                    in.endObject();
                    if(!coordinates.equals(XYZ))return false;
                }
                case "phase" -> { if(!PHASES.contains(in.nextString()))return false; }
                case "stage" -> { if(!STAGES.contains(in.nextString()))return false; }
                case "kind" -> { if(!KINDS.contains(in.nextString()))return false; }
                case "dimension","block" -> {
                    var id=in.nextString();
                    if(!RESOURCE.matcher(id).matches() || LOCAL.matcher(id).find() || id.contains("/../"))return false;
                }
                case "part" -> {
                    var part=in.nextString();
                    if(!parts.contains(part) || part.contains("/") || part.contains("\\") || LOCAL.matcher(part).find())return false;
                }
                default -> { return false; }
            }
        }
        in.endObject();
        return fields.containsAll(EVENT_FIELDS) && in.peek()==JsonToken.END_DOCUMENT;
    }

    private boolean checkedEvents(String encoded,long count,Set<String> parts) throws IOException {
        if(encoded.equals(checkedPayload) && parts.equals(checkedParts))return count==checkedCount;
        var bytes=Base64.getDecoder().decode(encoded);
        // LogicTrace emits one plain gzip member, without a filename or comment.
        if(bytes.length<18 || bytes[3]!=0)return false;
        var gzip=new GZIPInputStream(new ByteArrayInputStream(bytes),65536) {
            boolean complete() { return inf.getBytesRead()+18==bytes.length; }
        };
        try(var reader=new BufferedReader(new InputStreamReader(gzip,StandardCharsets.UTF_8.newDecoder()),65536)) {
            long rows=0;
            for(String line;(line=reader.readLine())!=null;rows++)if(!traceEvent(line,parts))return false;
            if(rows!=count || !gzip.complete())return false;
        }
        checkedPayload=encoded;
        checkedParts=Set.copyOf(parts);
        checkedCount=count;
        return true;
    }

    private void observations(JsonObject raw,JsonObject index,String label) throws IOException {
        if(!Semantics.isV4(Semantics.revision(raw)) || !raw.has("logicTrace")) {
            select(raw,OBSERVED,label);
            if(index!=null)select(index,HISTORY_INDEX,label);
            return;
        }
        var trace=raw.remove("logicTrace");
        select(raw,OBSERVED,label);
        try {
            var scope=trace.getAsJsonObject();
            select(scope,TRACE_FIELDS,label);
            var inner=scope.getAsJsonObject("internal");
            select(inner,INTERNAL_FIELDS,label);
            for(var value:scope.getAsJsonArray("storage")) {
                var row=value.getAsJsonObject();
                select(row,STORAGE_FIELDS,label);
                select(row.getAsJsonObject("local"),XYZ,label);
                select(row.getAsJsonObject("world"),XYZ,label);
                if(row.has("source") && row.get("source").isJsonObject()) {
                    var source=row.getAsJsonObject("source");
                    select(source,SOURCE_FIELDS,label);
                    if(source.has("file") && localLocator("path",source.get("file"))) {
                        source.remove("file");
                        redactions.add(label+"#file");
                    }
                }
            }
            if(!"rsl.logicTrace/1".equals(string(scope,"format")) || !"ports+storage".equals(string(scope,"eventScope"))
                    || !"internal-events.jsonl.gz".equals(string(inner,"file")) || !"gzip+base64".equals(string(inner,"encoding"))
                    || !"after publicSeq in file order".equals(string(inner,"sequence"))
                    || !"port events and sampling boundaries only".equals(string(inner,"snapshots"))
                    || !inner.getAsJsonPrimitive("count").isNumber() || !inner.getAsJsonPrimitive("setupGtOffset").isNumber()
                    || !inner.getAsJsonPrimitive("payload").isString()
                    || !checkedEvents(string(inner,"payload"),inner.get("count").getAsBigDecimal().longValueExact(),
                            raw.getAsJsonObject("dimensions").keySet()))
                throw new IOException();
            if(index!=null) {
                select(index,TRACE_INDEX,label);
                if(!scope.get("eventScope").equals(index.get("eventScope")) || !inner.get("count").equals(index.get("internalEvents"))
                        || !new JsonPrimitive(true).equals(index.get("internalEventsEmbedded")))throw new IOException();
            }
        } catch(IOException | RuntimeException invalid) {
            throw new IOException("INVALID_LOGIC_TRACE "+label);
        }
        raw.add("logicTrace",trace);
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

    private void portableSummary(JsonObject summary) throws IOException {
        if(compact || summary==null || !ObservationArchive.declared(summary))return;
        for(String name:List.of("capabilities","requiredCapabilities")) {
            var values=summary.getAsJsonArray(name);
            values.asList().removeIf(new JsonPrimitive(ObservationArchive.EMBEDDED)::equals);
            if(values.isEmpty())summary.remove(name);
        }
    }

    private void portableReport(JsonObject report,String label) throws IOException {
        var summary=report.getAsJsonObject("history");
        if(summary!=null && ObservationArchive.declared(summary)) {
            select(summary,summary.has("eventScope")?TRACE_INDEX:HISTORY_INDEX,label);
            portableSummary(summary);
            report.addProperty("trace",compact?"history.rsev":"observations.json");
        }
    }

    private void plain(ZipOutputStream zip,String path,JsonObject record) throws IOException {
        if(included.contains(path))return;
        zip.putNextEntry(new ZipEntry(path));
        var writer=new BufferedWriter(new OutputStreamWriter(zip,StandardCharsets.UTF_8),65536);
        (record.has("logicTrace")?Json.GSON:Json.PRETTY).toJson(record,writer);
        writer.flush();
        zip.closeEntry();
        included.add(path);
    }

    private boolean compressed(ZipOutputStream zip,Path file,String path,String label,String id) throws IOException {
        if(ObservationArchive.embedded(file.getParent())) {
            var record=ObservationArchive.readEmbedded(file.getParent());
            writeArchive(zip,path,label,id,record,true);
            return true;
        }
        try (var source=new BufferedInputStream(Files.newInputStream(file))) {
            source.mark(2);
            if (source.read()!=0x1f || source.read()!=0x8b) return false;
            source.reset();
            JsonObject record;
            try (var input=new InputStreamReader(new GZIPInputStream(source,65536),StandardCharsets.UTF_8)) {
                record=ObservationJson.read(input);
                if(record==null) { omitted.add(label);return true; }
            } catch (JsonParseException|IllegalStateException|IOException corrupt) {
                omitted.add(label);return true;
            }
            var header=record.get("index");
            var payload=record.get("observations");
            if (header==null || !header.isJsonObject() || payload==null || !payload.isJsonObject() ||
                    !id.equals(string(header.getAsJsonObject(),"runId")) || !id.equals(string(payload.getAsJsonObject(),"runId"))) {
                omitted.add(label);return true;
            }
            writeArchive(zip,path,label,id,record,false);
            return true;
        }
    }

    private void writeArchive(ZipOutputStream zip,String path,String label,String id,JsonObject record,
                              boolean embedded) throws IOException {
        var index=record.getAsJsonObject("index");
        var payload=record.getAsJsonObject("observations");
        String format=string(index,"format");
        if ("rsl.events/3".equals(format)) {
            if (!Semantics.isV3(Semantics.revision(index)) || !Objects.equals(index.get("semanticRevision"),bundle.get("semanticRevision")))
                throw new IOException("SEMANTIC_REVISION "+label+" "+format);
        } else if (!"rsl.events/2".equals(format) || Semantics.isV3(Semantics.revision(bundle))) {
            throw new IOException("HISTORY_FORMAT "+label+" "+format);
        }
        checkCandidate(payload,id);
        select(record,Set.of("index","observations","branch"),label);
        observations(payload,index,label);
        portableSummary(index);
        new Scrubber(label).visit(record,"");
        if(embedded && payload.getAsJsonArray("trials").size()>1 && !TrialArchive.canReconstruct(payload))
            throw new IOException("MISSING_ISOLATED_OBSERVATIONS "+id);
        if(embedded && !compact && runs.contains(id))
            plain(zip,"out/runs/"+id+"/observations.json",payload);
        zip.putNextEntry(new ZipEntry(path));
        // Close the gzip member without closing its containing project ZIP.
        var member=new FilterOutputStream(zip) {
            @Override public void write(byte[] b,int start,int length) throws IOException { out.write(b,start,length); }
            @Override public void close() throws IOException { flush(); }
        };
        try(var output=new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(member,65536),StandardCharsets.UTF_8),65536)) {
            Json.GSON.toJson(record,output);
        }
        zip.closeEntry();
        included.add(path);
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
            var record=name.equals("observations.json")?ObservationJson.read(input):Json.read(input);
            if (name.equals("scenario.json") || name.equals("acceptance.json")) {
                if (!Objects.equals(record.get("specId"),bundle.get("specId"))) throw new IOException("SPEC_ID_MISMATCH "+label);
                record=portableSpec(record,false);
            } else {
                if (name.equals("observations.json")) {
                    checkCandidate(record,id);
                    if (!id.equals(string(record,"runId"))) throw new IOException("RUN_SCOPE_MISMATCH "+label+" runId");
                    observations(record,null,label);
                } else select(record,FIELDS.get(name),label);
                if(name.equals("report.json"))portableReport(record,label);
                if (name.equals("report.json") && record.has("snapshotAttempt")) {
                    var retry=record.getAsJsonObject("snapshotAttempt");
                    select(retry,Set.of("runId","report","branch"),label);
                    String attempt=string(retry,"runId");
                    if (attempt.matches("[a-zA-Z0-9_-]+")) retry.addProperty("report","../"+attempt+"/report.json");
                    else retry.remove("report");
                }
                if (name.equals("report.json") && record.has("members")) {
                    record.addProperty("report","report.json");
                    for (var member:record.getAsJsonArray("members")) {
                        var child=member.getAsJsonObject();
                        select(child,REPORT,label);
                        portableReport(child,label);
                        child.addProperty("report","../"+string(child,"runId")+"/report.json");
                    }
                }
                new Scrubber(label).visit(record,switch(name) {
                    case "observations.json" -> "observations";
                    case "report.json" -> "report";
                    default -> null;
                });
            }
            if(name.equals("observations.json")) {
                plain(zip,path,record);
                return;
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
        var observed=ObservationArchive.readOriginal(dir);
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
        if (!Files.isRegularFile(reportFile,LinkOption.NOFOLLOW_LINKS)) {
            if(compact && (item.endsWith("history.rsev") || item.endsWith("observations.json")))
                throw new IOException("COMPACT_RUN_REQUIRED "+dir.getFileName()+" 请选取完整运行或改用兼容导出");
            omitted.add(item.getFileName().toString());
            return;
        }
        var report=Json.read(reportFile);
        String id=string(report,"runId");
        if (!id.matches("[a-zA-Z0-9_-]+") || !Objects.equals(report.get("specId"),bundle.get("specId")))
            throw new IOException("RUN_SCOPE_MISMATCH "+id);
        if (report.has("members")) {
            checkRevision(report,id);
            for (var member:report.getAsJsonArray("members")) checkCandidate(member.getAsJsonObject(),id);
        } else checkCandidate(report,id);
        if (directory) {
            if (!runs.add(id)) return;
            boolean embedded=!report.has("members") && ObservationArchive.embedded(dir);
            if(compact && !embedded && !report.has("members"))
                throw new IOException("COMPACT_RUN_REQUIRED "+id+" 请改用兼容导出或重新选择运行");
            try (var files=Files.list(dir)) {
                for (var file:files.sorted().toList()) {
                    if(embedded && file.endsWith("observations.json"))continue;
                    include(zip,file,id);
                }
            }
            if(embedded && !included.contains("out/runs/"+id+"/history.rsev"))
                throw new IOException("MISSING_EMBEDDED_OBSERVATIONS "+id);
            // Preserve the legacy marker when only history.rsev carries the independent branch record.
            if (report.has("branch") && !Files.exists(dir.resolve("branch.json"))) omitted.add(id+"/branch.json");
            if (report.has("snapshotAttempt") && !Files.exists(dir.resolve("snapshot-attempt.json"))) omitted.add(id+"/snapshot-attempt.json");
        } else {
            if(compact && !runs.contains(id))
                throw new IOException("COMPACT_RUN_REQUIRED "+id+" 请选取完整运行或改用兼容导出");
            if(!compact || !item.endsWith("observations.json"))include(zip,item,id);
        }
        bundle.add("runs",Json.GSON.toJsonTree(runs));
    }
    private void checkRevision(JsonObject record,String run) throws IOException {
        if (record.has("semanticRevision") && !Objects.equals(record.get("semanticRevision"),bundle.get("semanticRevision"))
                || Semantics.isV3(Semantics.revision(bundle)) && !record.has("semanticRevision"))
            throw new IOException("SEMANTIC_REVISION "+run+" 与工程修订不一致");
    }
    private void checkCandidate(JsonObject record,String run) throws IOException {
        checkRevision(record,run);
        for (String key:List.of("profileId","designId","specId"))
            if (!Objects.equals(record.get(key),bundle.get(key))) throw new IOException("RUN_SCOPE_MISMATCH "+run+" "+key);
        var candidate=record.has("fixtureId")?record.get("fixtureId"):record.get("candidateId");
        if (!Objects.equals(candidate,bundle.get("candidateId"))) throw new IOException("RUN_SCOPE_MISMATCH "+run+" candidateId");
    }
}
