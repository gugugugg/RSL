package dev.rsl.history;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Prepare an unused LevelStorageSource directory before starting the server process. */
public final class WorldCopy {
    private WorldCopy() {}

    private record Region(Path source, String dimension, int x, int z) {
        Path folder() {
            String[] parts = dimension.split(":", 2);
            if (parts.length != 2 || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || dimension.contains(".."))
                throw new IllegalArgumentException("Invalid dimension " + dimension);
            return Path.of("dimensions", parts[0], parts[1]);
        }

        boolean owns(Path relative) {
            var base = folder();
            if (!relative.startsWith(base) || relative.getNameCount() != base.getNameCount() + 2
                    || !STORES.contains(relative.getParent().getFileName().toString())) return false;
            String file = relative.getFileName().toString();
            var m = EXTERNAL.matcher(file);
            return file.equals(fileName()) || (m.matches() && Math.floorDiv(Integer.parseInt(m.group(1)), 32) == x
                    && Math.floorDiv(Integer.parseInt(m.group(2)), 32) == z);
        }
        String fileName() { return "r." + x + "." + z + ".mca"; }
    }

    private static final List<String> STORES = List.of("region", "entities", "poi");
    private static final Pattern EXTERNAL = Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");

    private static Path resolve(Path plan, String name) throws IOException {
        var source = plan.toAbsolutePath().getParent().resolve(name).toRealPath();
        if (!Files.isDirectory(source)) throw new IOException("Expected world folder: " + source);
        return source;
    }

    private static void copy(Path from, Path to) throws IOException {
        if (Files.isSymbolicLink(from)) throw new IOException("Linked world entry: " + from);
        Files.createDirectories(to.getParent());
        Files.copy(from, to);
        if (!Files.isWritable(to)) to.toFile().setWritable(true);
    }

    /** Hold the world's own lock in read-only mode while copying an offline source. */
    private static void readWorld(Path root, Read action) throws IOException {
        var lockFile = root.resolve("session.lock");
        try (var channel = Files.isRegularFile(lockFile) ? FileChannel.open(lockFile, StandardOpenOption.READ) : null;
             var lock = channel == null ? null : channel.tryLock(0, Long.MAX_VALUE, true)) {
            if (channel != null && lock == null) throw new IOException("World is active: " + root);
            action.run();
        }
    }

    @FunctionalInterface
    private interface Read { void run() throws IOException; }

    /** The baseline covers exactly the files that will reach the isolated world, including overlays. */
    public static Scenario freeze(Scenario plan, Path project) throws IOException {
        var w=plan.conditions().getAsJsonObject("world");
        if (!external(w)) return plan;
        var conditions=plan.conditions().deepCopy();
        var copy=conditions.getAsJsonObject("world");
        var missing=new ArrayList<String>();
        if (isCopy(copy)) {
            String name=copy.has("source")?copy.get("source").getAsString():copy.getAsJsonArray("args").get(0).getAsString();
            copy.addProperty("source",project.resolve(name).toAbsolutePath().normalize().toString());
        }
        if (copy.has("overlays")) for (var e:copy.getAsJsonArray("overlays")) {
            var overlay=e.getAsJsonObject();
            overlay.addProperty("source",project.resolve(overlay.get("source").getAsString()).toAbsolutePath().normalize().toString());
        }
        var files=scan(copy,missing);
        var deps=plan.dependencies().deepCopy();
        deps.add("worldBaseline",Json.obj("revision",Scenario.identity("world",files),"locationFormat",1,"files",files,"missing",missing));
        return new Scenario(plan.specId(),plan.name(),plan.target(),plan.environment(),plan.mounts(),conditions,plan.trials(),deps)
                .withDependencies(deps);
    }

    private static boolean isCopy(JsonObject w) {
        return w!=null && Set.of("copy","backup").contains(w.get("kind").getAsString());
    }
    private static boolean external(JsonObject w) {
        return w!=null && (isCopy(w) || w.has("overlays") && !w.getAsJsonArray("overlays").isEmpty());
    }
    private static void fingerprint(Path root,Path file,JsonObject result) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Linked world entry: "+file);
        String name=root.relativize(file).toString().replace('\\','/');
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            try (var input=Files.newInputStream(file)) {
                var buf=new byte[65536];
                for (int n;(n=input.read(buf))!=-1;) digest.update(buf,0,n);
            }
            result.addProperty(name,HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void collect(Path root,List<Region> overlays,JsonObject files) throws IOException {
        readWorld(root,()->{
            try (var paths=Files.walk(root)) {
                for (var path:(Iterable<Path>)paths::iterator) {
                    var relative=root.relativize(path);
                    if (Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) || relative.toString().equals("session.lock")
                            || overlays.stream().anyMatch(r->r.owns(relative))) continue;
                    fingerprint(root,path,files);
                }
            }
        });
    }
    private static JsonObject scan(JsonObject world,List<String> missing) throws IOException {
        var result=new JsonObject();
        var regions=new ArrayList<Region>();
        if (world.has("overlays")) for (var e:world.getAsJsonArray("overlays")) {
            var o=e.getAsJsonObject();
            var r=new Region(Path.of(o.get("source").getAsString()),o.get("dimension").getAsString(),
                    o.get("x").getAsInt(),o.get("z").getAsInt());
            if (!Files.isRegularFile(r.source.resolve(r.folder()).resolve("region").resolve(r.fileName())))
                missing.add(r.source.resolve(r.folder()).resolve("region").resolve(r.fileName()).toString());
            regions.add(r);
        }
        if (isCopy(world)) {
            var base=Path.of(world.get("source").getAsString());
            if (!Files.isRegularFile(base.resolve("level.dat"))) missing.add(base.resolve("level.dat").toString());
            else collect(base,regions,result);
        }
        for (var r:regions) if (Files.isDirectory(r.source)) readWorld(r.source,()->{
            for (var store:STORES) {
                var directory=r.source.resolve(r.folder()).resolve(store);
                if (Files.isDirectory(directory)) try (var paths=Files.list(directory)) {
                    for (var path:(Iterable<Path>)paths::iterator)
                        if (r.owns(r.source.relativize(path))) fingerprint(r.source,path,result);
                }
            }
        });
        return result;
    }
    private static void compare(JsonObject baseline,JsonObject actual,List<String> issues) {
        var files=baseline.getAsJsonObject("files");
        var names=new TreeSet<>(files.keySet());
        names.addAll(actual.keySet());
        for (var name:names) if (!Objects.equals(files.get(name),actual.get(name)))
            issues.add((!actual.has(name)?"MISSING ":!files.has(name)?"EXTRA ":"CHANGED ")+name);
        if (!issues.isEmpty()) issues.add("REQUIRED "+baseline.get("revision").getAsString());
    }
    public static List<String> gaps(Scenario scenario) {
        var world=scenario.conditions().getAsJsonObject("world");
        if (!external(world)) return List.of();
        var baseline=scenario.dependencies().getAsJsonObject("worldBaseline");
        if (baseline==null) return List.of("MISSING worldBaseline");
        var issues=new ArrayList<String>();
        for (var item:baseline.getAsJsonArray("missing")) issues.add("UNRESOLVED "+item.getAsString());
        try {
            var actual=scan(world,issues);
            compare(baseline,actual,issues);
        } catch (IOException|RuntimeException failure) { issues.add("UNAVAILABLE "+failure.getMessage()); }
        return List.copyOf(issues);
    }

    public static JsonObject prepare(Path plan, Path to) throws IOException {
        var data = Json.read(plan);
        var w = data.has("conditions") ? data.getAsJsonObject("conditions").getAsJsonObject("world") : data;
        return prepare(plan,to,w,data.getAsJsonObject("dependencies"));
    }
    public static JsonObject prepare(Path plan, Path to, Scenario scenario) throws IOException {
        return prepare(plan,to,scenario.conditions().getAsJsonObject("world"),scenario.dependencies());
    }
    private static JsonObject prepare(Path plan,Path to,JsonObject w,JsonObject dependencies) throws IOException {
        String kind = w.get("kind").getAsString();
        var args = w.getAsJsonArray("args");
        var report = Json.obj("kind", kind, "plan", plan.toAbsolutePath().toString(), "directory", to.toAbsolutePath().toString());
        if (w.has("audit")) report.add("audit", w.get("audit").deepCopy());
        var missing = new ArrayList<String>();
        var regions = new ArrayList<Region>();
        var sources = new ArrayList<JsonObject>();
        if (w.has("overlays")) for (var entry : w.getAsJsonArray("overlays")) {
            var o = entry.getAsJsonObject();
            var r = new Region(resolve(plan, o.get("source").getAsString()), o.get("dimension").getAsString(),
                    o.get("x").getAsInt(), o.get("z").getAsInt());
            if (!Files.isRegularFile(r.source.resolve(r.folder()).resolve("region").resolve(r.fileName())))
                throw new IOException("Missing source region: " + r);
            if (regions.stream().anyMatch(t -> t.dimension.equals(r.dimension) && t.x == r.x && t.z == r.z))
                throw new IOException("Duplicate region: " + r);
            regions.add(r);
        }
        var source = (kind.equals("copy") || kind.equals("backup"))
                ? resolve(plan, w.has("source") ? w.get("source").getAsString() : args.get(0).getAsString()) : null;
        var destination = to.toFile().getCanonicalFile().toPath();
        if ((source != null && destination.startsWith(source)) || regions.stream().anyMatch(r -> destination.startsWith(r.source)))
            throw new IOException("Destination nested under world source: " + destination);
        Files.createDirectories(to.getParent());
        Files.createDirectory(to);
        switch (kind) {
            case "empty", "seed" -> report.addProperty("seed", w.has("seed") ? w.get("seed").getAsLong()
                    : kind.equals("seed") ? args.get(0).getAsLong() : 0L);
            case "copy", "backup" -> {
                var root = Objects.requireNonNull(source);
                if (!Files.isRegularFile(root.resolve("level.dat"))) throw new IOException("Missing level.dat in " + root);
                report.addProperty("source", root.toString());
                readWorld(root, () -> {
                    try (var stream = Files.walk(root)) {
                        for (var path : (Iterable<Path>)stream::iterator) {
                            var relative = root.relativize(path);
                            if (relative.toString().equals("session.lock") || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                                    || regions.stream().anyMatch(r -> r.owns(relative))) continue;
                            copy(path, to.resolve(relative));
                        }
                    }
                });
                for (String name : List.of("data/minecraft/game_rules.dat", "data/minecraft/world_gen_settings.dat",
                        "data/minecraft/scheduled_events.dat", "dimensions")) {
                    if (!Files.exists(to.resolve(name))) missing.add(name);
                }
            }
            default -> throw new IllegalArgumentException("Unknown world source " + kind);
        }
        for (var r : regions) {
            var copied = new ArrayList<String>();
            readWorld(r.source, () -> {
                for (var storage : STORES) {
                    var folder = r.source.resolve(r.folder()).resolve(storage);
                    if (!Files.isDirectory(folder)) continue;
                    try (var files = Files.list(folder)) {
                        for (var file : (Iterable<Path>)files::iterator) {
                            var relative = r.source.relativize(file);
                            if (!r.owns(relative)) continue;
                            copy(file, to.resolve(relative));
                            copied.add(relative.toString());
                        }
                    }
                }
            });
            sources.add(Json.obj("dimension", r.dimension, "x", r.x, "z", r.z, "source", r.source.toString(), "files", copied));
        }
        var dimensions = new TreeMap<String, Object>();
        if (Files.isDirectory(to.resolve("dimensions"))) {
            try (var paths = Files.walk(to.resolve("dimensions"))) {
                for (var path : paths.filter(p -> Files.isDirectory(p) && p.endsWith("region")).toList()) {
                    var counts = new TreeMap<String,Long>();
                    for (var name : STORES) {
                        var folder = path.resolveSibling(name);
                        long count = 0;
                        if (Files.isDirectory(folder)) try (var entries = Files.list(folder)) {
                            count = entries.filter(p -> p.toString().endsWith(".mca")).count();
                        }
                        counts.put(name, count);
                    }
                    dimensions.put(to.resolve("dimensions").relativize(path.getParent()).toString(), counts);
                }
            }
        }
        if (dependencies!=null && external(w)) {
            var baseline=dependencies.getAsJsonObject("worldBaseline");
            if (baseline==null) throw new IOException("WORLD_BASELINE_MISSING "+plan);
            var issues=new ArrayList<String>();
            var files=new JsonObject();
            collect(to,List.of(),files);
            compare(baseline,files,issues);
            if (!issues.isEmpty() || !baseline.getAsJsonArray("missing").isEmpty())
                throw new IOException("WORLD_BASELINE_CHANGED "+issues+" "+baseline.get("missing"));
            report.add("worldRevision",baseline.get("revision"));
        }
        report.add("dimensionRegions", Json.GSON.toJsonTree(dimensions));
        report.add("overlays", Json.GSON.toJsonTree(sources));
        report.add("missing", Json.GSON.toJsonTree(missing));
        return report;
    }

    public static void main(String[] args) throws IOException {
        Json.write(Path.of(args[2]), prepare(Path.of(args[0]), Path.of(args[1])));
    }
}
