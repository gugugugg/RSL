package dev.rsl.project;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.Semantics;
import dev.rsl.lang.Lexer;
import dev.rsl.lang.Parser;
import dev.rsl.lang.SyntaxError;
import dev.rsl.project.Manifest.Dependency;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;

/** A read-only view of one project and its exact local dependency graph. */
public final class Project {
    record Package(Dependency dep, String source, Path directory, Manifest manifest, Map<String,String> files) {
        String prefix() { return ".rsl/packages/" + source + "/" + dep.id() + "/" + dep.version(); }
        void forEachSource(BiConsumer<String,String> consumer) {
            files.forEach((path,text) -> {
                if (!path.startsWith("tests/")) consumer.accept(prefix() + "/" + path,text);
            });
        }
    }
    private final Path root, library;
    final Manifest manifest;
    final Map<String,Package> packages = new TreeMap<>();
    private final Map<String,String> routes = new TreeMap<>();
    private final Map<String,String> coordinates = new HashMap<>();
    private final JsonObject graph = new JsonObject();
    private final JsonObject before, pins;
    private final String lock, originalLock, semanticRevision;
    private final boolean updating, legacy;
    private final List<String> warnings = new ArrayList<>();

    public static Project open(Path input) throws IOException { return new Project(input, false); }
    public Path root() { return root; }
    public String name() { return manifest.get("project.name", root.getFileName().toString()); }
    public String entry() { return manifest.get("project.entry", ""); }
    /** A frozen acceptance can use its bundled definitions even after workspace dependencies move. */
    public static Path profileAt(Path root) throws IOException {
        return root.resolve(new Manifest(root).get("target.profile","profiles/lab-fabric.json")).normalize();
    }
    public Path profilePath() { return root.resolve(manifest.get("target.profile","profiles/lab-fabric.json")).normalize(); }
    public String lock() { return lock; }
    public String originalLock() { return originalLock; }
    public List<String> lockWarnings() { return List.copyOf(warnings); }
    public Path libraryPath() { return library; }
    public String minecraft() { return manifest.get("target.minecraft", "26.4.1"); }
    public String loader() { return manifest.get("target.loader", "fabric"); }
    public String language() { return manifest.get("project.language", Semantics.FAMILY); }
    public String semanticRevision() { return semanticRevision; }
    public Semantics.Scope scope() { return Semantics.use(semanticRevision); }

    /** A frozen selection can outlive its package sources. Read just the request's revision here. */
    public static String revisionAt(Path input) throws IOException {
        Path root = find(input,"rsl.toml");
        if (root == null) return Semantics.V2;
        var manifest = new Manifest(root);
        return select(root,manifest,false,null).revision();
    }
    public String writePolicy() { return manifest.get("project.writePolicy",manifest.get("project.policy","strict")); }
    public Set<String> editableParameters() {
        return editable("parameters");
    }
    public Set<String> editableNetworks() {
        return editable("networks");
    }
    public Set<String> editableImplementations() {
        return editable("implementations");
    }
    private Set<String> editable(String key) {
        var names=new TreeSet<String>();
        for(String value:manifest.get("edit."+key,"").split(","))if(!value.isBlank())names.add(value.strip());
        return Collections.unmodifiableSet(names);
    }

    private static Path find(Path input, String relative) {
        for (Path p = input.toAbsolutePath().normalize(); p != null; p = p.getParent())
            if (Files.exists(p.resolve(relative))) return p;
        return null;
    }

    private static Path libraryAt(Path root) {
        String location = System.getProperty("rsl.library", System.getenv("RSL_LIBRARY"));
        if (location != null && !location.isBlank()) return Path.of(location).toAbsolutePath().normalize();
        Path local = find(root,"library/official");
        if (local == null) local = find(Path.of(""),"library/official");
        return (local == null ? root : local).resolve("library");
    }

    private record Selection(String text,JsonObject lock,String revision,boolean legacy) {}

    private static Selection select(Path root,Manifest manifest,boolean updating,String requested) throws IOException {
        String declared = manifest.get("project.semanticRevision",null);
        String selected = requested == null ? declared : requested;
        if (selected != null && !Semantics.supported(selected))
            throw new IOException("SEMANTIC_REVISION 不支持 "+selected+"，请在 [project] 使用完整的 "+Semantics.V2+"、"+Semantics.V3+" 或 "+Semantics.V4);
        Path file = root.resolve("rsl.lock");
        boolean locked = Files.isRegularFile(file);
        if (!locked && !updating && Semantics.isV3(selected))
            throw new IOException("MISSING_LOCK "+selected+" 要求格式 2 的 "+file+"，请先用 lock_preview 核对，再用 lock_update 创建匹配锁");
        if (!locked && !updating && !manifest.dependencies.isEmpty()) {
            var first = manifest.dependencies.values().iterator().next();
            throw new IOException("MISSING_LOCK 缺少 " + file + "，" + manifest.location(first) + " 声明了 "
                    + first.coordinate() + "，请先预览 lock_preview，再用 lock_update 写入依赖锁");
        }
        if (!locked) return new Selection("",new JsonObject(),Objects.requireNonNullElse(selected,Semantics.V2),false);
        String text = Files.readString(file);
        try {
            var before = JsonParser.parseString(text).getAsJsonObject();
            if (!before.has("packages") || !before.get("packages").isJsonObject() ||
                    !before.has("format") || !before.get("format").isJsonPrimitive())
                throw new IllegalArgumentException("缺少 format 或 packages");
            boolean legacy = new JsonPrimitive(1).equals(before.get("format"));
            if (!legacy && !new JsonPrimitive(2).equals(before.get("format")))
                throw new IllegalArgumentException("不支持锁格式 " + before.get("format"));
            if (before.has("semanticRevision") && (!before.get("semanticRevision").isJsonPrimitive()
                    || !before.getAsJsonPrimitive("semanticRevision").isString()))
                throw new IllegalArgumentException("semanticRevision 应为完整修订名");
            String pinned = Semantics.revision(before);
            if (selected == null && Semantics.isV3(pinned))
                throw new IOException("SEMANTIC_REVISION 请在 rsl.toml 的 [project] 补明 semanticRevision = \""+pinned+"\"，再核对 "+file);
            if (selected == null) selected = Objects.requireNonNullElse(pinned,Semantics.V2);
            if (!Semantics.supported(selected)) throw new IOException("SEMANTIC_REVISION "+file+" 的 semanticRevision 不受支持："+selected);
            if (!updating && (legacy && Semantics.isV3(selected) ||
                    !selected.equals(pinned) && !(legacy && pinned == null)))
                throw new IOException("SEMANTIC_REVISION "+file+" 的 semanticRevision 为 "+pinned+"，工程要求 "+selected+
                        (Semantics.isV3(selected)?" 和格式 2":"")+"，请用 lock_preview 查看后显式更新");
            return new Selection(text,before,selected,legacy);
        } catch (JsonParseException | IllegalStateException | IllegalArgumentException | ClassCastException e) {
            throw new IOException("INVALID_LOCK " + file + "：" + e.getMessage(), e);
        }
    }

    private Project(Path input, boolean updating) throws IOException { this(input,updating,null); }

    private Project(Path input, boolean updating,String requested) throws IOException {
        this.updating = updating;
        root = find(input, "rsl.toml");
        if (root == null) throw new IOException("未在当前目录或上级目录找到 rsl.toml：" + input);
        library = libraryAt(root);
        manifest = new Manifest(root);
        if (!Semantics.FAMILY.equals(language()))
            throw new IOException(root.resolve("rsl.toml") + " 不支持语言 " + language() + "，当前为 " + Semantics.FAMILY);
        Path file = root.resolve("rsl.lock");
        var selection = select(root,manifest,updating,requested);
        originalLock = selection.text();
        before = selection.lock();
        semanticRevision = selection.revision();
        legacy = selection.legacy();
        boolean locked = !originalLock.isEmpty();
        pins = locked ? before.getAsJsonObject("packages") : new JsonObject();
        if (legacy && !before.has("semanticRevision"))
            warnings.add("旧 rsl.lock 缺少 semanticRevision，本次按已锁依赖和 "
                    + semanticRevision + " 重新编译，无法确认旧语义复测");
        try {
            for (Dependency dep : manifest.dependencies.values()) resolve(dep,null,manifest,name(),new LinkedHashSet<>(),null);
        } catch (JsonParseException | IllegalStateException | IllegalArgumentException | ClassCastException e) {
            throw new IOException("INVALID_LOCK " + file + "：" + e.getMessage(), e);
        }
        JsonObject resolved = Json.obj("format",2,"language",language(),"semanticRevision",semanticRevision,
                "minecraft",minecraft(),"loader",loader(),"roots",manifest.roots(null),"packages",graph);
        manifest.addConnectors(resolved,manifest.get("project.version","0.1.0"));
        if (locked && !updating) verifyLock(file,legacy ? legacyView() : resolved);
        lock = Json.PRETTY.toJson(resolved) + "\n";
    }

    /** A v1 lock did not record root maps, loader per package, source inventories or exact semantics. */
    private JsonObject legacyPin(String key, Package pkg) {
        var pin = graph.getAsJsonObject(key).deepCopy();
        pin.remove("roots");
        pin.remove("loader");
        pin.remove("sourceFiles");
        pin.add("requires",Json.GSON.toJsonTree(pkg.manifest().dependencies.values().stream()
                .map(Dependency::key).toList()));
        return pin;
    }

    private JsonObject legacyView() throws IOException {
        var old = new JsonObject();
        for (var entry : packages.entrySet()) {
            var pkg = entry.getValue();
            var pin = legacyPin(entry.getKey(),pkg);
            String oldKey = pkg.dep().key();
            if (old.has(oldKey) && !old.get(oldKey).equals(pin))
                throw new IOException("rsl.lock 旧依赖根无法唯一还原：" + oldKey + "，请先预览更新");
            old.add(oldKey,pin);
        }
        JsonObject result = Json.obj("format",1,"language",language(),"minecraft",minecraft(),"loader",loader(),"packages",old);
        if (before.has("semanticRevision")) result.addProperty("semanticRevision",semanticRevision);
        return result;
    }

    private void verifyLock(Path file, JsonObject expected) throws IOException {
        if (before.equals(expected)) return;
        var wanted = expected.getAsJsonObject("packages");
        var keys = new TreeSet<>(pins.keySet());
        keys.addAll(wanted.keySet());
        for (String key : keys) {
            if (Objects.equals(pins.get(key),wanted.get(key))) continue;
            String route = routes.getOrDefault(key,key);
            if (!wanted.has(key)) throw new IOException(file + " 有未声明的锁项 " + key + "，请预览依赖更新");
            if (!pins.has(key)) throw new IOException(file + " 缺少锁项 " + route);
            var pin = pins.getAsJsonObject(key);
            for (var field : wanted.getAsJsonObject(key).entrySet()) {
                if (!Objects.equals(pin.get(field.getKey()),field.getValue()))
                    throw new IOException(file + " 的 " + route + " 锁定字段 " + field.getKey() + " 已变化："
                            + pin.get(field.getKey()) + " -> " + field.getValue() + "，请预览依赖更新");
            }
            throw new IOException(file + " 锁项不匹配：" + route);
        }
        for (var field : expected.entrySet()) {
            if (!Objects.equals(before.get(field.getKey()),field.getValue()))
                throw new IOException(file + " 工程字段 " + field.getKey() + " 已变化：" + before.get(field.getKey())
                        + " -> " + field.getValue() + "，请预览依赖更新");
        }
        throw new IOException(file + " 含有无法识别的锁定字段，请预览依赖更新");
    }

    private void resolve(Dependency dep, Dependency parent, Manifest owner, String path, Set<String> active,
                         Path closure) throws IOException {
        String key = dep.keyIn(parent), via = path + " -> " + dep.coordinate();
        String location = owner.location(dep);
        if (!active.add(dep.coordinate())) throw new IOException(location + " 循环依赖：" + via);
        Package prior = packages.get(key);
        if (prior != null) {
            if (!prior.dep().version().equals(dep.version()) ||
                    (!dep.source().isEmpty() && !dep.source().equals(prior.source())))
                throw new IOException(location + " 依赖冲突：" + routes.get(key) + " 和 " + via + "，请显式区分包根");
        }
        String source = dep.source(), pinKey = legacy ? dep.key() : key;
        if (pins.has(pinKey)) {
            var pin = pins.getAsJsonObject(pinKey);
            for (String field : List.of("id","source","version"))
                if (!pin.has(field) || !pin.get(field).isJsonPrimitive() || !pin.getAsJsonPrimitive(field).isString())
                    throw new IOException("rsl.lock 缺少有效字段 " + pinKey + "." + field + "，路径 " + via);
            boolean same = pin.get("id").getAsString().equals(dep.id()) && pin.get("version").getAsString().equals(dep.version());
            if (!updating && !same)
                throw new IOException("Locked " + pinKey + "@" + pin.get("version").getAsString()
                        + " 与 " + location + " 的依赖路径 " + via + " 不符，请先预览依赖更新");
            if (same && source.isEmpty()) source = pin.get("source").getAsString();
            if (!updating && !source.equals(pin.get("source").getAsString()))
                throw new IOException(location + " 的依赖路径 " + via + " 与 rsl.lock 来源不符：" + source);
        } else if (!updating) throw new IOException(location + " 的依赖路径 " + via + " 缺少 rsl.lock 锁项 " + pinKey);

        var locations = new LinkedHashMap<String,Path>();
        locations.put("project", root.resolve("lib"));
        locations.put("official", library.resolve("official"));
        locations.put("personal", library.resolve("personal"));
        Path selected = null;
        String selectedSource = "";
        for (var origin : locations.entrySet()) {
            String category = origin.getKey();
            if (!source.isEmpty() && !source.equals(category)) continue;
            String suffix = dep.id() + "/" + dep.version();
            Path vendored = (closure==null?root:closure).resolve(".rsl/packages").resolve(category).resolve(suffix);
            Path possible = closure!=null || Files.isDirectory(vendored) ? vendored : origin.getValue().resolve(suffix);
            if (closure!=null && source.isEmpty() && !Files.isDirectory(vendored)) continue;
            if (possible.equals(vendored) && !Files.isRegularFile(vendored.resolve("rsl.toml")))
                throw new IOException("离线依赖不完整：" + via + "，缺少 " + vendored.resolve("rsl.toml"));
            if (!Files.isRegularFile(possible.resolve("rsl.toml"))) continue;
            if (selected != null) throw new IOException(location + " 依赖来源不唯一：" + via + "，" + selectedSource + " 和 " + category);
            selected = possible;
            selectedSource = category;
        }
        if (selected == null) throw new IOException(location + " 缺少本地依赖 " + via + "，来源 " + (source.isEmpty() ? "未指定" : source));
        String existing = coordinates.putIfAbsent(dep.coordinate(),key);
        if (existing != null && !packages.get(existing).source().equals(selectedSource))
            throw new IOException(location + " 同一版本来源冲突：" + routes.get(existing) + " 和 " + via);

        Manifest m = new Manifest(selected);
        if (!dep.id().equals(m.get("package.name","")) || !dep.version().equals(m.get("package.version","")))
            throw new IOException("包标识或版本不符：" + via + "，" + selected.resolve("rsl.toml"));
        String lang = m.get("package.language",language()), game = m.get("target.minecraft",minecraft());
        String loader = m.get("target.loader",loader());
        if (!language().equals(lang) || !minecraft().equals(game) || !loader().equals(loader))
            throw new IOException("目标不兼容：" + via + "，" + selected.resolve("rsl.toml")
                    + " 声明 language=" + lang + ", minecraft=" + game + ", loader=" + loader
                    + "，工程要求 " + language() + ", " + minecraft() + ", " + loader());
        var files = localSources(selected);
        var inventory = files.keySet().stream().filter(f -> !f.startsWith("tests/")).toList();
        if (inventory.isEmpty()) throw new IOException("缺少依赖源码：" + via + "，" + selected);
        if (existing!=null) {
            var first=packages.get(existing);
            if (!first.directory().equals(selected) && (!first.files().equals(files)
                    || !first.manifest().dependencies.equals(m.dependencies)
                    || !first.manifest().connectors.equals(m.connectors)))
                throw new IOException("PACKAGE_CONTENT_CONFLICT 同名同版内容不同："+routes.get(existing)+" 和 "+via);
        }
        if (prior!=null) {
            active.remove(dep.coordinate());
            return;
        }
        packages.put(key,new Package(dep,selectedSource,selected,m,files));
        routes.put(key,via);
        var requires = m.dependencies.values().stream().map(d -> d.keyIn(dep)).toList();
        graph.add(key, Json.obj("id",dep.id(),"version",dep.version(),"source",selectedSource,
                "language",lang,"minecraft",game,"loader",loader,"requires",requires,"roots",m.roots(dep),
                "sourceFiles",inventory));
        m.addConnectors(graph.getAsJsonObject(key),dep.version());
        if (Files.isRegularFile(selected.resolve("promotion.json")) && !m.dependencies.isEmpty()
                && !Files.isRegularFile(selected.resolve(".rsl/closure.json")))
            throw new IOException("MISSING_PROMOTED_CLOSURE "+via+" "+selected.resolve(".rsl/closure.json"));
        Path bundled=Files.isRegularFile(selected.resolve(".rsl/closure.json"))?selected:closure;
        for (Dependency child : m.dependencies.values()) resolve(child,dep,m,via,active,bundled);
        active.remove(dep.coordinate());
    }

    /** Include both the previous and proposed reverse edges, including removed dependencies. */
    public static JsonObject previewUpdate(Path input) throws IOException {
        return previewUpdate(input,null);
    }

    public static JsonObject previewUpdate(Path input,String requested) throws IOException {
        Project next = new Project(input,true,requested);
        var old = next.pins;
        var removed = new TreeSet<>(old.keySet());
        var changed = new TreeSet<String>();
        for (var entry : next.packages.entrySet()) {
            String key = entry.getKey();
            // Two nested aliases can split an old shared lock item during an explicit upgrade.
            String oldKey = next.legacy ? entry.getValue().dep().key() : key;
            var proposed = next.legacy ? next.legacyPin(key,entry.getValue()) : next.graph.get(key);
            removed.remove(oldKey);
            if (!Objects.equals(old.get(oldKey),proposed)) changed.add(key);
        }
        changed.addAll(removed);
        var impacted = new TreeSet<>(changed);
        boolean added;
        do {
            added = false;
            for (var graph : List.of(old,next.graph)) for (var entry : graph.entrySet()) {
                var requires = entry.getValue().getAsJsonObject().getAsJsonArray("requires");
                if (requires == null) continue;
                for (var child : requires) {
                    if (impacted.contains(child.getAsString())) added |= impacted.add(entry.getKey());
                }
            }
        } while (added);
        var after=JsonParser.parseString(next.lock).getAsJsonObject();
        var result=Json.obj("before",next.before,"after",after,"changed",changed,
                "affectedPackages",impacted,"routes",next.routes,"entry",next.entry(),"warnings",next.lockWarnings());
        String previous=Semantics.revision(next.before);
        String declared=next.manifest.get("project.semanticRevision",null);
        if (previous == null && next.before.isEmpty() && next.manifest.dependencies.isEmpty()
                && (declared == null || Semantics.V2.equals(declared)))
            previous=Semantics.V2;
        result.addProperty("previousSemanticRevision",previous);
        result.addProperty("declaredSemanticRevision",declared);
        result.addProperty("semanticRevision",next.semanticRevision);
        result.addProperty("revisionChanged",!next.semanticRevision.equals(previous));
        result.addProperty("requiresManifestUpdate",!next.semanticRevision.equals(Objects.requireNonNullElse(declared,Semantics.V2)));
        if (Semantics.isV3(next.semanticRevision)) {
            var names=new JsonArray();
            var unchecked=new JsonArray();
            var builtins=Semantics.isV4(next.semanticRevision)?Set.of("portOffset","readWord"):Set.of("portOffset");
            for (var file:next.revisionSources(localSources(next.root)).entrySet()) {
                if (builtins.stream().noneMatch(file.getValue()::contains)) continue;
                try {
                    var program=Parser.parse(file.getKey(),file.getValue());
                    for (var declaration:program.declarations()) if (builtins.contains(declaration.name()))
                        names.add(Json.obj("name",declaration.name(),"module",program.module(),"kind",declaration.kind(),
                                "source",declaration.span(),"resolution","USER_DECLARATION"));
                } catch (SyntaxError error) {
                    unchecked.add(Json.obj("code",error.code(),"source",error.span(),"message",error.getMessage()));
                }
            }
            result.add("nameConflicts",names);
            result.add("uncheckedDeclarations",unchecked);
        }
        if (!Objects.equals(next.before.get("connectors"),after.get("connectors"))) {
            var prior=next.before.has("connectors")?next.before.getAsJsonObject("connectors"):new JsonObject();
            var current=after.has("connectors")?after.getAsJsonObject("connectors"):new JsonObject();
            var names=new TreeSet<>(prior.keySet());
            names.addAll(current.keySet());
            names.removeIf(k->Objects.equals(prior.get(k),current.get(k)));
            result.add("changedConnectors",Json.GSON.toJsonTree(names));
        }
        return result;
    }

    public static Project updateLock(Path input) throws IOException {
        return updateLock(input,null);
    }

    public static Project updateLock(Path input,String requested) throws IOException {
        Project next = new Project(input,true);
        if (requested != null && !next.semanticRevision.equals(requested))
            throw new IOException("SEMANTIC_REVISION 请先修改 rsl.toml 的 [project] semanticRevision，或指定 out 生成迁移副本");
        Path file = next.root.resolve("rsl.lock");
        Path temp = Files.createTempFile(next.root,".rsl-lock-",".tmp");
        try {
            Files.writeString(temp,next.lock);
            Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        return open(next.root);
    }

    /** Copy only the selected sources and locked dependency closure. Runtime authority stays local. */
    public static Project migrate(Path input,String requested,Path destination) throws IOException {
        Project next=new Project(input,true,requested);
        Path out=destination.toAbsolutePath().normalize();
        if (Files.exists(out)) try (var contents=Files.list(out)) {
            if (contents.findAny().isPresent()) throw new IOException("迁移需要新的工程目录 "+out);
        }
        var sources=localSources(next.root);
        var target=next.profilePath();
        if (!Files.isRegularFile(target)) throw new IOException("MISSING_TARGET_PROFILE "+target);
        Files.createDirectories(out);
        Files.writeString(out.resolve("rsl.toml"),ProjectArchive.migrationManifest(next.manifest,
                next.entry(),next.semanticRevision),StandardOpenOption.CREATE_NEW);
        Files.writeString(out.resolve("rsl.lock"),next.lock,StandardOpenOption.CREATE_NEW);
        Files.copy(target,Files.createDirectories(out.resolve("profiles")).resolve("lab-fabric.json"));
        copySources(out,sources);
        var copied=new HashSet<String>();
        for (var pkg:next.packages.values()) if (copied.add(pkg.prefix())) {
            var dir=Files.createDirectories(out.resolve(pkg.prefix()));
            Files.writeString(dir.resolve("rsl.toml"),ProjectArchive.portableManifest(pkg.manifest(),"package",null),
                    StandardOpenOption.CREATE_NEW);
            copySources(dir,pkg.files());
            if (Files.isRegularFile(pkg.directory().resolve("cards.json")))
                Files.copy(pkg.directory().resolve("cards.json"),dir.resolve("cards.json"));
        }
        for (String file:List.of("group.json","placement.json"))
            if (Files.isRegularFile(next.root.resolve(file),LinkOption.NOFOLLOW_LINKS))
                Files.copy(next.root.resolve(file),out.resolve(file));
        return open(out);
    }

    private static void copySources(Path root,Map<String,String> files) throws IOException {
        for (var entry:files.entrySet()) {
            Path dest=root.resolve(entry.getKey());
            Files.createDirectories(dest.getParent());
            Files.writeString(dest,entry.getValue(),StandardOpenOption.CREATE_NEW);
        }
    }

    static String relative(Path base, Path file) { return base.relativize(file).toString().replace('\\','/'); }

    static Map<String,String> localSources(Path directory) throws IOException {
        var result = new TreeMap<String,String>();
        for (String folder : List.of("src", "tests", "lib")) {
            Path start = directory.resolve(folder);
            if (!Files.isDirectory(start)) continue;
            try (var paths = Files.walk(start)) {
                for (Path file : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        .filter(p -> p.toString().endsWith(".rsl")).toList()) {
                    boolean nestedPackage = false;
                    for (Path p = file.getParent(); !p.equals(directory); p = p.getParent())
                        if (Files.exists(p.resolve("rsl.toml"))) { nestedPackage = true; break; }
                    if (!nestedPackage) result.put(relative(directory, file), Files.readString(file));
                }
            }
        }
        return result;
    }

    /** A project revision describes the same locked files regardless of the entry selected for this build. */
    public Map<String,String> revisionSources(Map<String,String> sources) {
        var all = new TreeMap<String,String>();
        for (var key : coordinates.values()) packages.get(key).forEachSource(all::put);
        all.putAll(sources);
        return Collections.unmodifiableMap(all);
    }

    public Map<String,String> sources() throws IOException { return sources(new String[0]); }

    private static void includeEntry(Queue<String> pending,String entry) {
        if (entry == null) return;
        int dot = entry.lastIndexOf('.');
        if (dot > 0) pending.add(entry.substring(0,dot));
    }

    /** Load the modules needed by explicit entry or test names without importing them into any file. */
    public Map<String,String> sources(String... selectedEntries) throws IOException {
        var files = localSources(root);
        var std = new TreeMap<String,Map<String,String>>();
        for (var key : coordinates.values()) {
            var pkg = packages.get(key);
            if (pkg.dep().id().equals("rsl/std"))
                pkg.forEachSource((path,text) -> std.computeIfAbsent(header(path,text).getFirst(),
                        k -> new TreeMap<>()).put(path,text));
            else pkg.forEachSource(files::put);
        }
        if (!std.isEmpty()) {
            var pending = new ArrayDeque<String>();
            var stdRoots = new HashSet<String>();
            for (var pkg : packages.values()) if (pkg.dep().id().equals("rsl/std")) stdRoots.add(pkg.dep().root());
            pending.add("std.prelude");
            includeEntry(pending,entry());
            for (String selected : selectedEntries) includeEntry(pending,selected);
            for (var file : files.entrySet()) {
                var paths = header(file.getKey(),file.getValue());
                pending.addAll(paths.subList(1,paths.size()));
            }
            while (!pending.isEmpty()) {
                String path = pending.remove();
                int dot = path.indexOf('.');
                if (dot > 0 && !path.startsWith("std.") && stdRoots.contains(path.substring(0,dot)))
                    path = path.substring(dot + 1);
                var module = std.remove(path);
                if (module == null) continue;
                files.putAll(module);
                for (var file : module.entrySet()) pending.addAll(header(file.getKey(),file.getValue()));
            }
        }
        return Collections.unmodifiableMap(files);
    }

    /** Only module and import paths are needed to select the standard library's transitive sources. */
    private static List<String> header(String file, String source) {
        var tokens = new ArrayList<Lexer.Token>();
        boolean start=true;
        for(var token:Lexer.tokens(file,source)) {
            switch(token.kind()) {
                case SPACE, COMMENT -> { continue; }
                case NEWLINE -> { start=true; continue; }
            }
            if(start && !token.text().equals(tokens.isEmpty()?"module":"import"))break;
            tokens.add(token);
            start=false;
        }
        var names = new ArrayList<String>();
        int i = 0;
        while (i + 1 < tokens.size() && tokens.get(i).text().equals(names.isEmpty() ? "module" : "import")) {
            StringBuilder path = new StringBuilder(tokens.get(++i).text());
            i++;
            while (i + 1 < tokens.size() && tokens.get(i).text().equals(".")) {
                path.append('.').append(tokens.get(i+1).text());
                i += 2;
            }
            names.add(path.toString());
            if (i < tokens.size() && tokens.get(i).text().equals("as")) i += 2;
        }
        if (names.isEmpty()) names.add("");
        return names;
    }
}
