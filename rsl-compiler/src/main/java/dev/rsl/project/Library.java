package dev.rsl.project;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.lang.Parser;
import dev.rsl.profile.TargetProfile;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.function.ToDoubleBiFunction;

/** Catalog discovery is independent of dependency resolution and never executes a package. */
public final class Library {
    private final Project project;
    private final Path root;
    public Library(Project project) {
        this.project = project;
        root = project.libraryPath();
    }

    public JsonArray search(String query, JsonObject filters, boolean includeCandidates) throws IOException {
        return search(query, filters, includeCandidates, null);
    }

    /** An optional model supplies an additional relevance score after hard filters are applied. */
    public JsonArray search(String query, JsonObject filters, boolean includeCandidates,
                            ToDoubleBiFunction<String,JsonObject> semantic) throws IOException {
        var index = new LinkedHashMap<String,JsonObject>();
        for (String source : List.of("official","personal","project")) {
            readCards(project.root().resolve(".rsl/packages").resolve(source), source, index);
            readCards(source.equals("project") ? project.root().resolve("lib") : root.resolve(source), source, index);
        }
        if (includeCandidates) readCards(root.resolve("candidates"), "candidates", index);
        var scope=filters==null?new JsonObject():filters.deepCopy();
        if (!scope.has("profileId") && Files.isRegularFile(project.profilePath()))
            scope.addProperty("profileId",TargetProfile.read(project.profilePath()).id());
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT).strip();
        var hits = new ArrayList<JsonObject>();
        for (JsonObject card : index.values()) {
            if (filters != null && !matches(card, filters)) continue;
            coverage(card,scope);
            double score = relevance(q, card);
            if (semantic != null && !q.isEmpty()) score += semantic.applyAsDouble(q, card.deepCopy());
            if (score <= 0 && !q.isEmpty()) continue;
            card.addProperty("score", score);
            hits.add(card);
        }
        hits.sort(Comparator.comparingDouble((JsonObject c) -> c.get("score").getAsDouble()).reversed()
                .thenComparing(c -> c.get("id").getAsString()));
        var result = new JsonArray();
        hits.forEach(result::add);
        return result;
    }

    private static void readCards(Path folder, String tier, Map<String,JsonObject> out) throws IOException {
        if (!Files.isDirectory(folder)) return;
        try (var paths = Files.walk(folder,4)) {
            for (var file : paths.filter(p -> p.endsWith("cards.json") && Files.isRegularFile(p)).sorted().toList()) {
                var m = new Manifest(file.getParent());
                for (var node : Json.read(file, JsonArray.class)) {
                    JsonObject c = node.getAsJsonObject();
                    c.addProperty("tier", tier);
                    c.addProperty("package", m.get("package.name",""));
                    c.addProperty("version", m.get("package.version",""));
                    c.addProperty("minecraft", m.get("target.minecraft",""));
                    c.addProperty("loader", m.get("target.loader",c.has("loader")?c.get("loader").getAsString():""));
                    if (!c.has("coverage")) c.add("coverage", new JsonArray());
                    out.putIfAbsent(tier + "/" + c.get("package") + "/" + c.get("version") + "/" + c.get("id"), c);
                }
            }
        }
    }

    private static final List<String> SCOPE=List.of("profileId","orientation","parameters","environment","specId");
    private static boolean contains(JsonElement actual,JsonElement expected) {
        if (Objects.equals(actual,expected)) return true;
        if (actual==null) return false;
        if (actual.isJsonArray() && !expected.isJsonArray()) return actual.getAsJsonArray().asList().stream().anyMatch(a->contains(a,expected));
        if (actual.isJsonObject() && expected.isJsonObject())
            return expected.getAsJsonObject().entrySet().stream().allMatch(e->contains(actual.getAsJsonObject().get(e.getKey()),e.getValue()));
        if (actual.isJsonObject() && expected.isJsonPrimitive()) {
            var row=actual.getAsJsonObject();
            if (row.has("name") && expected.equals(row.get("name"))) return true;
            if (!row.has("type") || !row.has("value")) return false;
            String text=expected.getAsString(), type=row.get("type").getAsString();
            if (type.equals("Int") && text.matches("[+-]?[0-9]+"))
                return row.get("value").getAsBigInteger().equals(expected.getAsBigInteger());
            if (type.equals("Duration") && text.matches("[0-9]+(\\.[0-9]+)?(gt|rt)")) {
                var ticks=new BigDecimal(text.substring(0,text.length()-2))
                        .multiply(BigDecimal.valueOf(text.endsWith("rt")?2:1));
                if (row.has("denominator")) ticks=ticks.multiply(row.get("denominator").getAsBigDecimal());
                return ticks.compareTo(row.get("value").getAsBigDecimal())==0;
            }
        }
        return false;
    }

    /** Coverage is evaluated after hard filtering. A matching record is evidence for its stated scope only. */
    private static void coverage(JsonObject card,JsonObject filters) {
        var requested=new JsonObject();
        for (String key:SCOPE) if (filters.has(key)) requested.add(key,filters.get(key));
        var matches=new JsonArray();
        var other=new JsonArray();
        var statuses=new TreeSet<String>();
        for (var item:card.getAsJsonArray("coverage")) {
            var row=item.getAsJsonObject();
            var gaps=new ArrayList<String>();
            for (var request:requested.entrySet()) {
                String key=request.getKey();
                JsonElement actual=row.get(key);
                if (actual==null && key.equals("orientation")) actual=row.get("rotation");
                if (!contains(actual,request.getValue())) gaps.add(key);
            }
            if (gaps.isEmpty()) {
                matches.add(row);
                statuses.add(row.has("status")?row.get("status").getAsString():"UNVERIFIED");
            } else other.add(Json.obj("index",matches.size()+other.size(),"different",gaps));
        }
        if (statuses.contains("PASS") || statuses.contains("FAIL")) statuses.removeAll(Set.of("STATIC_OK","MATCH","UNVERIFIED"));
        String status=statuses.isEmpty()?"UNVERIFIED":statuses.size()==1?statuses.first():"MIXED";
        card.add("coverageReview",Json.obj("requested",requested,"status",status,"matching",matches,
                "other",other,"needsRetest",!status.equals("PASS")));
    }

    private static boolean matches(JsonObject card, JsonObject filters) {
        for (var e : filters.entrySet()) {
            String key = e.getKey();
            JsonElement expected = e.getValue();
            if (SCOPE.contains(key)) continue;
            if (key.equals("orientationSupported")) key="orientations";
            if (key.startsWith("max") && key.length() > 3) {
                String field = Character.toLowerCase(key.charAt(3)) + key.substring(4);
                if (!card.has(field) || card.get(field).getAsDouble() > expected.getAsDouble()) return false;
                continue;
            }
            if (!card.has(key)) return false;
            JsonElement actual = card.get(key);
            if (actual.isJsonArray()) {
                var items = actual.getAsJsonArray();
                if (expected.isJsonArray()) {
                    for (var value : expected.getAsJsonArray()) if (!items.contains(value)) return false;
                } else if (!items.contains(expected)) return false;
            } else if (!actual.equals(expected)) return false;
        }
        return true;
    }

    private static double relevance(String q, JsonObject card) {
        if (q.isEmpty()) return 0;
        double score = 0;
        for (String key : List.of("name","id","entry","interfaces","tags","aliases","description")) {
            if (!card.has(key)) continue;
            String value = card.get(key).toString().toLowerCase(Locale.ROOT);
            if (value.equals("\"" + q + "\"")) score += 20;
            if (value.contains(q)) score += 4;
            for (String term : q.split("[\\s,，/]+")) if (!term.isEmpty() && value.contains(term)) score += 1;
            // Explicit aliases are useful in natural-language queries even without a model.
            if (card.get(key).isJsonArray())
                for (var alias : card.getAsJsonArray(key))
                    if (alias.isJsonPrimitive() && q.contains(alias.getAsString().toLowerCase(Locale.ROOT))) score += 2;
        }
        return score;
    }

    public JsonObject compare(String query, JsonObject filters, boolean includeCandidates) throws IOException {
        var choices = search(query, filters, includeCandidates);
        return Json.obj("query",query,"choices",comparison(choices));
    }

    public JsonArray compare(List<String> names) throws IOException {
        var choices = new JsonArray();
        for (var card : search("",new JsonObject(),false)) {
            JsonObject c = card.getAsJsonObject();
            if (List.of("id","name","entry").stream().anyMatch(k -> c.has(k) && names.contains(c.get(k).getAsString())))
                choices.add(c);
        }
        return comparison(choices);
    }

    private static JsonArray comparison(JsonArray choices) {
        var result = new JsonArray();
        for (JsonElement node : choices) {
            JsonObject row = new JsonObject();
            for (String field : List.of("id","name","tier","package","version","entry","interfaces","materials","timing",
                    "parameters","ports","loader","minecraft","width","height","depth","volume","delayGt","conditions",
                    "coverage","coverageReview","score")) {
                if (node.getAsJsonObject().has(field)) row.add(field, node.getAsJsonObject().get(field));
            }
            result.add(row);
        }
        return result;
    }

    /** A candidate is kept in a separate catalog that Project.resolve never searches. */
    public Path saveCandidate(JsonObject card, Map<String,String> sources) throws IOException {
        String id = card.get("id").getAsString(), version = card.get("version").getAsString();
        Manifest.checkId(id, version);
        Path directory = root.resolve("candidates").resolve(id).resolve(version);
        if (Files.exists(directory)) throw new FileAlreadyExistsException(directory.toString());
        var selected = new TreeMap<String,String>();
        for (var source : sources.entrySet()) {
            String name = source.getKey().replace('\\','/');
            if (name.startsWith(".rsl/") || !name.endsWith(".rsl")) continue;
            if (!name.contains("/")) name = "src/" + name;
            Path file = directory.resolve(name).normalize();
            if (!file.startsWith(directory) || !(name.startsWith("src/") || name.startsWith("tests/") || name.startsWith("lib/")))
                throw new IOException("Expected relative package source path: " + name);
            selected.put(name, source.getValue());
        }
        if (selected.isEmpty()) throw new IOException("Candidate has no RSL sources");
        Files.createDirectories(directory);
        for (var s : selected.entrySet()) {
            Path path = directory.resolve(s.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, s.getValue());
        }
        String text = "[package]\nname = " + Json.GSON.toJson(id) + "\nversion = " + Json.GSON.toJson(version)
                + "\nlanguage = " + Json.GSON.toJson(project.language()) + "\n\n[target]\nminecraft = "
                + Json.GSON.toJson(project.minecraft()) + "\nloader = "+Json.GSON.toJson(project.loader())+"\n\n[dependencies]\n";
        var manifest = new StringBuilder(text);
        for (var dep : project.manifest.dependencies.values()) {
            if (dep.id().equals(id)) continue;
            String key = dep.alias().isEmpty() ? dep.id() : dep.alias();
            manifest.append(Json.GSON.toJson(key)).append(" = { package = ").append(Json.GSON.toJson(dep.id()))
                    .append(", version = ").append(Json.GSON.toJson(dep.version()))
                    .append(", source = ").append(Json.GSON.toJson(project.packages.get(dep.key()).source())).append(" }\n");
        }
        project.manifest.writeConnectors(manifest);
        Files.writeString(directory.resolve("rsl.toml"), manifest);
        var captured=new HashSet<String>();
        for (var dependency:project.packages.values()) if (captured.add(dependency.prefix())) {
            var dir=Files.createDirectories(directory.resolve(dependency.prefix()));
            Files.writeString(dir.resolve("rsl.toml"),ProjectArchive.portableManifest(dependency.manifest(),"package",null));
            for (var source:dependency.files().entrySet()) {
                var target=dir.resolve(source.getKey());
                Files.createDirectories(target.getParent());
                Files.writeString(target,source.getValue());
            }
        }
        Json.write(directory.resolve(".rsl/closure.json"),JsonParser.parseString(project.lock()));
        var copy = card.deepCopy();
        copy.addProperty("originProject", project.name());
        copy.add("dependencies", JsonParser.parseString(project.lock()));
        Json.write(directory.resolve("cards.json"), List.of(copy));
        return directory;
    }

    /** Explicit user action. The original candidate and its evidence remain unchanged. */
    public Path promote(String id, String version) throws IOException {
        Manifest.checkId(id, version);
        Path candidate = root.resolve("candidates").resolve(id).resolve(version);
        Path destination = root.resolve("personal").resolve(id).resolve(version);
        if (Files.exists(destination)) throw new FileAlreadyExistsException(destination.toString());
        var manifest = new Manifest(candidate);
        var cards = Json.read(candidate.resolve("cards.json"), JsonArray.class);
        var sources = Project.localSources(candidate);
        var closureFile=candidate.resolve(".rsl/closure.json");
        if (!manifest.dependencies.isEmpty() && !Files.isRegularFile(closureFile))
            throw new IOException("MISSING_CANDIDATE_DEPENDENCIES "+id+"@"+version);
        var personal=Files.createTempDirectory(root,".promote-");
        var dependencies=new TreeSet<String>();
        if (Files.isRegularFile(closureFile)) {
            var closure=Json.read(closureFile);
            for (var item:closure.getAsJsonObject("packages").entrySet()) {
                var pin=item.getValue().getAsJsonObject();
                String prefix=".rsl/packages/"+pin.get("source").getAsString()+"/"+pin.get("id").getAsString()+"/"+pin.get("version").getAsString();
                if (!dependencies.add(prefix)) continue;
                var original=candidate.resolve(prefix).normalize();
                if (!original.startsWith(candidate.resolve(".rsl/packages"))) throw new IOException("INVALID_PACKAGE_PATH "+prefix);
                var files=Project.localSources(original);
                if (pin.has("sourceFiles")) for (var name:pin.getAsJsonArray("sourceFiles"))
                    if (!files.containsKey(name.getAsString())) throw new IOException("MISSING_CANDIDATE_SOURCE "+prefix+"/"+name.getAsString());
                var copy=Files.createDirectories(personal.resolve(prefix));
                Files.copy(original.resolve("rsl.toml"),copy.resolve("rsl.toml"));
                for (var source:files.entrySet()) {
                    var file=copy.resolve(source.getKey());
                    Files.createDirectories(file.getParent());
                    Files.writeString(file,source.getValue());
                }
            }
            Json.write(personal.resolve(".rsl/closure.json"),closure);
        }
        var entries = new TreeSet<String>();
        for (var card : cards) {
            var entry = card.getAsJsonObject().get("entry");
            if (entry != null && entry.isJsonPrimitive()) entries.add(entry.getAsString());
        }
        // A project's own machine may be private. Expose only the selected entry in the reusable copy.
        var exported = new TreeSet<String>();
        for (var source : sources.entrySet()) {
            if (entries.isEmpty() || source.getKey().startsWith("tests/")) continue;
            var program = Parser.parse(source.getKey(),source.getValue());
            var content = new StringBuilder(source.getValue());
            for (var decl : program.declarations().reversed()) {
                if (decl.exported()) continue;
                String name = program.module().isEmpty() ? decl.name() : program.module() + "." + decl.name();
                if (entries.contains(name)) {
                    exported.add(name);
                    content.insert(decl.span().start(),"pub ");
                }
            }
            source.setValue(content.toString());
        }
        for (var s : sources.entrySet()) {
            Path path = personal.resolve(s.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path,s.getValue());
        }
        Files.writeString(personal.resolve("rsl.toml"), manifest.text);
        Json.write(personal.resolve("cards.json"), cards);
        var retained = new ArrayList<String>();
        for (String name : List.of("candidate.rsbp","profile.json","scenario.json","acceptance.json","patch.json",
                "repair.json","report.json","observations.json")) {
            var file = candidate.resolve(name);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(file,personal.resolve(name));
                retained.add(name);
            }
        }
        var runs=candidate.resolve("runs");
        if (Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) try (var history=Files.list(runs)) {
            for (var run:history.filter(p->Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                for (var name:List.of("candidate.rsbp","profile.json","scenario.json","acceptance.json","report.json","observations.json")) {
                    var file=run.resolve(name);
                    if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) continue;
                    var relative=candidate.relativize(file);
                    var dst=personal.resolve(relative);
                    Files.createDirectories(dst.getParent());
                    Files.copy(file,dst);
                    retained.add(relative.toString().replace('\\','/'));
                }
            }
        }
        Json.write(personal.resolve("promotion.json"),Json.obj("from","candidates","to","personal","id",id,
                "version",version,"project",project.name(),"time",java.time.Instant.now().toString(),
                "exportedEntries",exported,"evidence",retained,"dependencies",dependencies,
                "originProject",cards.get(0).getAsJsonObject().get("originProject"),
                "candidateId",cards.get(0).getAsJsonObject().get("candidateId")));
        Files.createDirectories(destination.getParent());
        return Files.move(personal,destination);
    }
}
