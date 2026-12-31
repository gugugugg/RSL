package dev.rsl.project;

import com.google.gson.*;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.ObservationArchive;
import dev.rsl.core.Semantics;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** The archive contains an explicit selection, never a recursive copy of the user's workspace. */
public final class ProjectArchive {
    private ProjectArchive() {}
    private static final String BLUEPRINT = "out/candidates/selected.rsbp";
    private static final String SPEC = "out/specs/selected.json";
    private static final String PROFILE = "profiles/lab-fabric.json";

    /** Checkpoint files are opt-in attachments, never discovered by walking a world or a history tree. */
    public static Optional<Path> snapshotOwner(Path file) {
        var path=file.toAbsolutePath().normalize();
        int n=path.getNameCount();
        if (n<4 || !path.getName(n-3).toString().equals("history")
                || !path.getName(n-2).toString().matches("[0-9]+")
                || !path.getFileName().toString().matches("pre--?[0-9]+[.]rssp")) return Optional.empty();
        return Optional.of(path.getParent().getParent().getParent());
    }

    public static JsonObject export(Project project, Path output, Path blueprint, Path spec, List<Path> extras)
            throws IOException {
        return export(project,output,blueprint,spec,extras,Map.of());
    }

    public static JsonObject export(Project project, Path output, Path blueprint, Path spec, List<Path> extras,
                                    Map<String,String> revised) throws IOException {
        return export(project,output,blueprint,spec,extras,revised,false);
    }

    public static JsonObject export(Project project, Path output, Path blueprint, Path spec, List<Path> extras,
                                    Map<String,String> revised,boolean compact) throws IOException {
        try (var scope=Semantics.bind(project.semanticRevision())) {
            return write(project,output,blueprint,spec,extras,revised,compact);
        }
    }

    private static JsonObject write(Project project, Path output, Path blueprint, Path spec, List<Path> extras,
                                    Map<String,String> revised,boolean compact) throws IOException {
        var bp = BlueprintIO.read(blueprint);
        JsonObject scenario = Json.read(spec);
        var plans=members(scenario);
        var sources=Project.localSources(project.root());
        if (!sources.keySet().containsAll(revised.keySet())) throw new IOException("补丁文件不属于当前工程");
        sources.putAll(revised);
        for (var plan:plans) {
            if (bp.metadata().has("entry") && !bp.metadata().get("entry").equals(plan.get("target")))
                throw new IOException("测试与选定蓝图入口不同 "+plan.get("name"));
            var frozen=Json.GSON.fromJson(plan,dev.rsl.core.Scenario.class);
            frozen.validateContract();
            if (plan.getAsJsonObject("dependencies").has("contractFormat")) frozen.requireCompatible(bp);
        }
        if (!dev.rsl.profile.TargetProfile.read(project.profilePath()).id().equals(bp.profileId()))
            throw new IOException("选定蓝图与导出档案不一致");
        String entry = bp.metadata().has("entry") ? bp.metadata().get("entry").getAsString() : project.entry();
        var summary = Json.obj("format",1,"project",project.name(),"entry",entry,
                "candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId(),
                "specId",scenario.get("specId"),"blueprint",BLUEPRINT,"spec",SPEC,"profile",PROFILE);
        String lock = project.lock();
        if (!bp.metadata().has("semanticRevision") && !project.originalLock().isEmpty()) lock = project.originalLock();
        var locked = JsonParser.parseString(lock).getAsJsonObject();
        summary.addProperty("memberCount",plans.size());
        revisionReport(summary,locked,bp.metadata(),scenario);
        if (summary.has("revisionConflict") || Semantics.isV3() && !summary.get("currentSemantics").getAsBoolean())
            throw new IOException("SEMANTIC_REVISION 工程锁、蓝图与规格的语义修订不一致：" + summary.get("revisionConflict"));
        if (summary.has("lockConflict")) throw new IOException("所选产物与工程依赖锁不一致：" + summary.get("lockConflict"));
        var selected = new ArrayList<String>();
        var omitted = new ArrayList<String>();
        var history=new PortableHistory(summary,selected,omitted,compact,bp,plans);
        if (bp.metadata().has("revision")) summary.add("revision",bp.metadata().get("revision"));
        summary.add("sourceFiles",Json.GSON.toJsonTree(sources.keySet()));
        summary.add("runs",new JsonArray());
        Path parent = Files.createDirectories(output.toAbsolutePath().getParent());
        Path tmp = Files.createTempFile(parent,".rsproj-",".tmp");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(tmp))) {
                add(zip, "rsl.toml", portableManifest(project.manifest, "project",entry));
                add(zip, "rsl.lock", lock);
                for (var source : sources.entrySet()) add(zip, source.getKey(), source.getValue());
                var included = new HashSet<String>();
                for (var pkg : project.packages.values()) if (included.add(pkg.prefix())) {
                    String dir = pkg.prefix() + "/";
                    add(zip, dir + "rsl.toml", portableManifest(pkg.manifest(), "package",null));
                    for (var source : pkg.files().entrySet())
                        add(zip, dir + source.getKey(), source.getValue());
                    Path cards = pkg.directory().resolve("cards.json");
                    if (Files.isRegularFile(cards)) {
                        if (sensitive(JsonParser.parseString(Files.readString(cards)))) omitted.add(dir + "cards.json");
                        else add(zip, dir + "cards.json", cards);
                    }
                }
                add(zip, PROFILE, project.profilePath());
                add(zip, BLUEPRINT, blueprint);
                add(zip,SPEC,Json.PRETTY.toJson(history.portableSpec(scenario,true)));
                for (Path item:extras) history.add(zip,item);
                if(compact && !summary.getAsJsonArray("runs").isEmpty())
                    summary.add("requiredCapabilities",Json.GSON.toJsonTree(List.of(ObservationArchive.EMBEDDED)));
                summary.add("included", Json.GSON.toJsonTree(selected));
                summary.add("omitted", Json.GSON.toJsonTree(omitted));
                add(zip,"bundle.json",Json.PRETTY.toJson(summary));
            }
            Files.move(tmp, output, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return summary;
    }

    /** Reproduce the recorded export of parameter source locations. A rebuilt timing check
     * can still carry the original local file name through its immutable scenario.
     * No test value, timing, proof, identifier or relative source location is ignored. */
    public static boolean matchesPortableOrigins(Path member,JsonObject archived,JsonObject replay) throws IOException {
        Path runs=member.getParent();
        if(runs==null || !runs.endsWith("out/runs"))return false;
        Path file=runs.getParent().getParent().resolve("bundle.json");
        if(!Files.isRegularFile(file) || !archived.has("obligations") || !replay.has("obligations"))return false;
        var bundle=Json.read(file);
        var id=archived.get("runId");
        if(!bundle.has("runs") || !bundle.getAsJsonArray("runs").contains(id) ||
                !bundle.has("redactions") || !member.endsWith(id.getAsString()))return false;
        String label=id.getAsString()+"/report.json#";
        var allowed=new HashMap<String,Integer>();
        for(var entry:bundle.getAsJsonArray("redactions"))
            allowed.merge(entry.getAsString(),1,Integer::sum);
        var saved=archived.getAsJsonArray("obligations");
        // Match the same JSON representation used to seal the report. The live judge can
        // produce absent optional fields as JsonNull, which Gson omits when writing objects.
        var restored=JsonParser.parseString(Json.GSON.toJson(replay.get("obligations"))).getAsJsonArray();
        if(saved.size()!=restored.size())return false;
        for(int i=0;i<saved.size();i++) {
            if(saved.get(i).equals(restored.get(i)))continue;
            var row=restored.get(i).getAsJsonObject();
            if(!row.has("captureOrigins"))return false;
            var portable=row.deepCopy();
            for(var entry:portable.getAsJsonObject("captureOrigins").entrySet()) {
                if(!entry.getValue().isJsonObject())continue;
                var origin=entry.getValue().getAsJsonObject();
                if(PortableHistory.local(origin.get("file"))) {
                    if(allowed.merge(label+"file",-1,Integer::sum)<0)return false;
                    origin.remove("file");
                }
                if(origin.has("chain"))for(var it=origin.getAsJsonArray("chain").iterator();it.hasNext();) {
                    if(PortableHistory.local(it.next())) {
                        if(allowed.merge(label+"local-path",-1,Integer::sum)<0)return false;
                        it.remove();
                    }
                }
            }
            if(!portable.equals(saved.get(i)))return false;
        }
        return true;
    }

    private static boolean sensitive(JsonElement node) {
        if (node.isJsonObject()) {
            for (var e : node.getAsJsonObject().entrySet()) {
                String key = e.getKey().replace("_","").replace("-","").toLowerCase(Locale.ROOT);
                if (Set.of("apikey","accesskey","password","token","accesstoken","refreshtoken","secret",
                        "authorization","credentials","sessionid","privatekey").contains(key) || sensitive(e.getValue()))
                    return true;
            }
        } else if (node.isJsonArray()) for (var value : node.getAsJsonArray()) if (sensitive(value)) return true;
        return PortableHistory.local(node);
    }

    // Rebuild portable tables so machine-local paths, provider settings and credentials stay local.
    static String portableManifest(Manifest m, String kind, String entry) {
        return manifest(m,kind,entry,null);
    }
    // Only an explicit local migration keeps the owner's existing edit scope.
    static String migrationManifest(Manifest m, String entry,String revision) {
        var text=new StringBuilder(manifest(m,"project",entry,revision));
        var edit=new StringBuilder();
        for(String key:List.of("parameters","networks","implementations")) {
            var value=m.get("edit."+key,null);
            if(value!=null)edit.append(key).append(" = ").append(Json.GSON.toJson(value)).append('\n');
        }
        if(!edit.isEmpty())text.append("\n[edit]\n").append(edit);
        return text.toString();
    }
    private static String manifest(Manifest m, String kind, String entry,String revision) {
        StringBuilder text = new StringBuilder();
        for (String section : List.of(kind, "target")) {
            text.append("[").append(section).append("]\n");
            var keys = section.equals("target") ? List.of("minecraft", "loader") : List.of("name", "version", "language", "semanticRevision", "entry", "policy", "writePolicy");
            for (String key : keys) {
                String value = key.equals("entry") && entry != null ? entry : m.get(section + "." + key, null);
                if (key.equals("semanticRevision") && revision != null) value=revision;
                if (value != null) text.append(key).append(" = ").append(Json.GSON.toJson(value)).append('\n');
            }
            if (section.equals("target") && kind.equals("project")) text.append("profile = \"").append(PROFILE).append("\"\n");
            text.append('\n');
        }
        text.append("[dependencies]\n");
        for (var e : m.dependencies.entrySet()) {
            var dep = e.getValue();
            text.append(Json.GSON.toJson(e.getKey())).append(" = { package = ").append(Json.GSON.toJson(dep.id()))
                    .append(", version = ").append(Json.GSON.toJson(dep.version()));
            if (!dep.source().isEmpty()) text.append(", source = ").append(Json.GSON.toJson(dep.source()));
            if (!dep.alias().isEmpty() || !e.getKey().equals(dep.id()))
                text.append(", alias = ").append(Json.GSON.toJson(dep.alias()));
            text.append(" }\n");
        }
        m.writeConnectors(text);
        return text.toString();
    }

    static void add(ZipOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
    private static void add(ZipOutputStream zip, String name, Path file) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        Files.copy(file, zip);
        zip.closeEntry();
    }

    private static List<JsonObject> members(JsonObject spec) throws IOException {
        if (!spec.has("members")) {
            if (spec.has("dependencies") && spec.getAsJsonObject("dependencies").has("memberSpecId"))
                throw new IOException("MISSING_GROUP "+spec.get("specId"));
            return List.of(spec);
        }
        var plans=new ArrayList<JsonObject>();
        for (var item:spec.getAsJsonArray("members")) {
            var plan=item.getAsJsonObject().getAsJsonObject("scenario");
            if (plan==null) throw new IOException("MISSING_DEPENDENCY acceptance.member");
            plans.add(plan);
        }
        if (plans.isEmpty()) throw new IOException("MISSING_DEPENDENCY acceptance.members");
        return plans;
    }

    public static JsonObject extract(Path archive, Path destination) throws IOException {
        Path root = destination.toAbsolutePath().normalize();
        if (Files.exists(root)) {
            try (var paths = Files.list(root)) {
                if (paths.findAny().isPresent()) throw new IOException("Import into a new project directory: " + root);
            }
        }
        try (var zip = new ZipFile(archive.toFile())) {
            if (zip.getEntry("bundle.json") == null || zip.getEntry("rsl.toml") == null || zip.getEntry("rsl.lock") == null)
                throw new IOException("Missing RSL project manifest or dependency lock");
            var included=new HashSet<String>();
            try (var input=new java.io.InputStreamReader(zip.getInputStream(zip.getEntry("bundle.json")),StandardCharsets.UTF_8)) {
                var bundle=JsonParser.parseReader(input).getAsJsonObject();
                if(bundle.has("requiredCapabilities")) for(var capability:bundle.getAsJsonArray("requiredCapabilities"))
                    if(!ObservationArchive.EMBEDDED.equals(capability.getAsString()))
                        throw new IOException("UNSUPPORTED_BUNDLE_CAPABILITY "+capability);
                if (bundle.has("included")) for (var item:bundle.getAsJsonArray("included")) included.add(item.getAsString());
            }
            Files.createDirectories(root);
            // Older bundles may carry [edit]. Never install those grants, even transiently.
            try (var files=FileSystems.newFileSystem(archive)) {
                var manifest=new Manifest(files.getPath("/"));
                Files.writeString(root.resolve("rsl.toml"),portableManifest(manifest,"project",null),StandardOpenOption.CREATE_NEW);
            }
            for (var it = zip.entries(); it.hasMoreElements();) {
                ZipEntry entry = it.nextElement();
                if (entry.isDirectory()) continue;
                Path dest = root.resolve(entry.getName()).normalize();
                if (!dest.startsWith(root) || !Project.relative(root,dest).equals(entry.getName()))
                    throw new IOException("Invalid project entry " + entry.getName());
                String name=entry.getName();
                if (!Set.of("bundle.json","rsl.lock",BLUEPRINT,SPEC,PROFILE).contains(name)
                        && !(name.matches("(src|tests|lib)/.+[.]rsl") || name.startsWith(".rsl/packages/"))
                        && !(name.startsWith("out/runs/") && included.contains(name) && PortableHistory.attachment(name))) continue;
                Files.createDirectories(dest.getParent());
                try (var stream = zip.getInputStream(entry)) { Files.copy(stream, dest); }
            }
        }
        JsonObject report = Json.read(root.resolve("bundle.json"));
        boolean compact=report.has("requiredCapabilities") &&
                report.getAsJsonArray("requiredCapabilities").contains(new JsonPrimitive(ObservationArchive.EMBEDDED));
        var lock = Json.read(root.resolve("rsl.lock"));
        var declared=new Manifest(root).get("project.semanticRevision",null);
        String pinned=Semantics.revision(lock);
        if (Semantics.isV3(pinned) || Semantics.isV3(declared) || declared!=null && Semantics.supported(pinned))
            Project.revisionAt(root);
        String original=Semantics.revision(report);
        PortableHistory.bind(root,root.resolve(SPEC));
        if (report.has("runs")) for (var value:report.getAsJsonArray("runs")) {
            String id=value.getAsString();
            if (!id.matches("[a-zA-Z0-9_-]+")) throw new IOException("INVALID_RUN_ID "+id);
            var run=root.resolve("out/runs").resolve(id);
            for (String field:List.of("scenario.json","acceptance.json")) PortableHistory.bind(root,run.resolve(field));
            var file=run.resolve("report.json");
            if (!Files.isRegularFile(file)) {
                if(compact)throw new IOException("MISSING_REPORT "+id);
                continue;
            }
            var saved=Json.read(file);
            if (!id.equals(saved.get("runId").getAsString()) || !Objects.equals(saved.get("specId"),report.get("specId")))
                throw new IOException("BUNDLE_RUN_MISMATCH "+id);
            checkRevision(saved,pinned,"report "+id);
            if (saved.has("members")) {
                for (var item:saved.getAsJsonArray("members")) {
                    var member=item.getAsJsonObject();
                    checkRevision(member,pinned,"member "+id);
                    if(compact && !report.getAsJsonArray("runs").contains(member.get("runId")))
                        throw new IOException("MISSING_GROUP_MEMBER "+id+" "+member.get("runId"));
                }
                continue;
            }
            if(compact!=ObservationArchive.declared(saved.getAsJsonObject("history")))
                throw new IOException("BUNDLE_OBSERVATION_MISMATCH "+id);
            if(compact) {
                if(!ObservationArchive.embedded(run))throw new IOException("MISSING_EMBEDDED_HISTORY "+id);
                if(Files.exists(run.resolve("observations.json")))throw new IOException("DUPLICATE_OBSERVATIONS "+id);
            }
            var candidate=saved.has("fixtureId")?saved.get("fixtureId"):saved.get("candidateId");
            if (!Objects.equals(candidate,report.get("candidateId")))
                throw new IOException("BUNDLE_RUN_MISMATCH "+id+" candidateId");
            for (var entry:Map.of("candidate.rsbp",BLUEPRINT,"profile.json",PROFILE).entrySet())
                if (!Files.exists(run.resolve(entry.getKey())) && Files.isRegularFile(root.resolve(entry.getValue())))
                    Files.copy(root.resolve(entry.getValue()),run.resolve(entry.getKey()));
        }
        var missing = new JsonArray();
        var deps = lock.getAsJsonObject("packages");
        var missingSources = new JsonArray();
        if (report.has("sourceFiles")) for (var name:report.getAsJsonArray("sourceFiles")) {
            var source=root.resolve(name.getAsString()).normalize();
            if (!source.startsWith(root) || !Files.isRegularFile(source)) missingSources.add(name);
        }
        for (var entry : deps.entrySet()) {
            JsonObject dep = entry.getValue().getAsJsonObject();
            Path dir = root.resolve(".rsl/packages").resolve(dep.get("source").getAsString())
                    .resolve(dep.get("id").getAsString()).resolve(dep.get("version").getAsString()).normalize();
            if (!dir.startsWith(root.resolve(".rsl/packages")) || !Files.isRegularFile(dir.resolve("rsl.toml"))) {
                missing.add(entry.getKey());
                continue;
            }
            int prior = missingSources.size();
            if (dep.has("sourceFiles")) {
                for (var name : dep.getAsJsonArray("sourceFiles")) {
                    Path source = dir.resolve(name.getAsString()).normalize();
                    if (!source.startsWith(dir) || !Files.isRegularFile(source))
                        missingSources.add(Project.relative(root,dir) + "/" + name.getAsString());
                }
            } else if (Project.localSources(dir).keySet().stream().noneMatch(f -> !f.startsWith("tests/"))) {
                missingSources.add(Project.relative(root,dir) + "/src/");
            }
            if (missingSources.size() > prior) missing.add(entry.getKey());
        }
        report.add("missingDependencies", missing);
        report.add("missingDependencySources",missingSources);
        var missingFiles = new JsonArray();
        JsonObject blueprint = null, scenario = null;
        for (String field : List.of("blueprint","spec","profile")) {
            Path file = root.resolve(report.get(field).getAsString()).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) missingFiles.add(field);
            else if (field.equals("blueprint")) blueprint = BlueprintIO.read(file).metadata();
            else if (field.equals("spec")) scenario = Json.read(file);
        }
        report.add("missingFiles", missingFiles);
        var missingAttachments=new JsonArray();
        if (report.has("included")) for (var name:report.getAsJsonArray("included")) {
            var file=root.resolve(name.getAsString()).normalize();
            if (!file.startsWith(root.resolve("out/runs")) || !Files.isRegularFile(file)) missingAttachments.add(name);
        }
        report.add("missingAttachments",missingAttachments);
        revisionReport(report,lock,blueprint,scenario);
        if (original!=null && Semantics.supported(pinned) && !original.equals(pinned))
            throw new IOException("SEMANTIC_REVISION bundle.json 与 rsl.lock 不一致");
        boolean modern=Semantics.isV3(pinned) || Semantics.isV3(original) ||
                report.has("revisionConflict") && report.getAsJsonObject("revisionConflict").asMap().values()
                        .stream().anyMatch(value -> Semantics.isV3(value.getAsString()));
        if (modern && (original==null || report.has("revisionConflict") || report.has("lockConflict")))
            throw new IOException("SEMANTIC_REVISION 导入包的清单、锁、候选或冻结验收不一致");
        return report;
    }

    private static void checkRevision(JsonObject data,String pinned,String subject) throws IOException {
        String actual=Semantics.revision(data);
        if (Semantics.supported(pinned) && (actual!=null || Semantics.isV3(pinned)) && !pinned.equals(actual))
            throw new IOException("SEMANTIC_REVISION "+subject+" 使用 "+actual+"，工程锁为 "+pinned);
    }

    private static void revisionReport(JsonObject report, JsonObject lock, JsonObject blueprint, JsonObject spec) throws IOException {
        var revisions = new LinkedHashMap<String,String>();
        var missing = new ArrayList<String>();
        var fields = new LinkedHashMap<String,JsonObject>();
        fields.put("rsl.lock",lock);
        fields.put("blueprint.metadata",blueprint);
        var plans=spec==null?List.<JsonObject>of():members(spec);
        if (plans.isEmpty()) fields.put("spec.dependencies",null);
        if (spec!=null && spec.has("members") && (spec.has("semanticRevision") || Semantics.isV3(Semantics.revision(lock))))
            fields.put("acceptance",spec);
        for (int i=0;i<plans.size();i++)
            fields.put(plans.size()==1?"spec.dependencies":"members["+i+"].dependencies",
                    plans.get(i).getAsJsonObject("dependencies"));
        fields.forEach((key, data) -> {
            String value = Semantics.revision(data);
            if (value == null || value.isBlank())
                missing.add(key + ".semanticRevision");
            else revisions.put(key,value);
        });
        var conflicts = new ArrayList<String>();
        if (blueprint != null && blueprint.has("lock") && !lock.equals(blueprint.get("lock")))
            conflicts.add("blueprint.metadata.lock");
        for (var entry:fields.entrySet()) {
            if (!entry.getKey().endsWith(".dependencies")) continue;
            var scenario=entry.getValue();
            if (scenario==null || !scenario.has("dependencies")) continue;
            JsonElement stored = scenario.get("dependencies");
            if (stored.isJsonPrimitive() && !stored.getAsString().isBlank()) stored = JsonParser.parseString(stored.getAsString());
            if (stored.isJsonObject() && !lock.equals(stored)) conflicts.add(entry.getKey()+".dependencies");
        }
        report.remove("lockConflict");
        if (!conflicts.isEmpty()) report.add("lockConflict",Json.GSON.toJsonTree(conflicts));
        report.remove("semanticRevision");
        report.remove("revisionConflict");
        report.add("missingRevisions",Json.GSON.toJsonTree(missing));
        var distinct = new HashSet<>(revisions.values());
        if (distinct.size() > 1) report.add("revisionConflict",Json.GSON.toJsonTree(revisions));
        else if (missing.isEmpty()) report.addProperty("semanticRevision",distinct.iterator().next());
        report.addProperty("currentSemantics",missing.isEmpty() && conflicts.isEmpty() && distinct.size()==1
                && Semantics.supported(distinct.iterator().next()));
    }
}
