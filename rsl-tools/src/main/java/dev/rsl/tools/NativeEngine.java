package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import dev.rsl.history.WorldCopy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Only immutable launch inputs are reused. Each dispatch has a fresh JVM, working directory and world. */
public final class NativeEngine {
    private final Path home;
    private final String javaCommand=Path.of(System.getProperty("java.home"),"bin",
            File.separatorChar=='\\'?"java.exe":"java").toString();
    private final String server, mods, libraries, mainClass;
    private final Map<Path,Stamp> dependencies=new LinkedHashMap<>();

    private record Stamp(Object key,long size,FileTime modified) {
        static Stamp of(Path file) throws IOException {
            var attrs=Files.readAttributes(file,BasicFileAttributes.class);
            return new Stamp(attrs.fileKey(),attrs.size(),attrs.lastModifiedTime());
        }
    }
    private Path dependency(Path file) throws IOException {
        dependencies.put(file,Stamp.of(file));
        return file;
    }
    boolean current() throws IOException {
        for (var file:dependencies.entrySet())
            if (!file.getValue().equals(Stamp.of(file.getKey()))) return false;
        return true;
    }
    private List<String> files(Path engine,JsonObject catalog,String category) throws IOException {
        var paths=new ArrayList<String>();
        for (var entry:catalog.getAsJsonArray(category)) {
            var data=entry.getAsJsonObject();
            Path archive=engine.resolve(data.get("file").getAsString());
            if (!Files.isRegularFile(archive) || Files.size(archive)!=data.get("bytes").getAsLong())
                throw new IOException("Missing or incompatible engine dependency: "+archive);
            paths.add(dependency(archive).toString());
        }
        return paths;
    }
    NativeEngine(Path release) throws IOException,InterruptedException {
        home=release.toAbsolutePath();
        dependency(Path.of(javaCommand));
        dependency(home.resolve("mods"));
        String location=System.getenv("RSL_ENGINE_HOME");
        if (location==null || location.isBlank()) {
            // The Gradle cache has its own discovery rules. Resolve once using the release's resolver.
            if (File.separatorChar=='/') throw new IOException("Set RSL_ENGINE_HOME to the exported engine directory.");
            Path script=dependency(home.resolve("scripts/Prepare-Engine.ps1"));
            var resolver=new ProcessBuilder("pwsh","-NoProfile","-File",script.toString(),"-JavaHome",
                    System.getProperty("java.home"),"-AsJson").redirectErrorStream(true).start();
            String json;
            try (var in=resolver.getInputStream()) { json=new String(in.readAllBytes(),StandardCharsets.UTF_8); }
            if (resolver.waitFor()!=0) throw new IOException("ENGINE_NOT_STARTED "+json);
            var settings=JsonParser.parseString(json).getAsJsonObject();
            mainClass=settings.get("MainClass").getAsString();
            server=settings.get("Server").getAsString();
            libraries=settings.get("Classpath").getAsString();
            for (var file:libraries.split(File.pathSeparator)) dependency(Path.of(file));
            var modsList=new ArrayList<String>();
            for (var file:settings.getAsJsonArray("Mods")) modsList.add(dependency(Path.of(file.getAsString())).toString());
            mods=String.join(File.pathSeparator,modsList);
            return;
        }
        Path engine=Path.of(location).toAbsolutePath();
        if (File.separatorChar=='\\' && engine.toString().startsWith("\\\\")) throw new IOException("请使用本机目录 "+engine);
        var catalog=Json.read(dependency(home.resolve("scripts/engine/engine-26.4.1.json")));
        var installed=Json.read(dependency(engine.resolve("engine.json")));
        for (String key:List.of("minecraft","mainClass"))
            if (!catalog.get(key).equals(installed.get(key))) throw new IOException("Engine mismatch: "+key);
        mainClass=catalog.get("mainClass").getAsString();
        var cp=new ArrayList<String>();
        for (String category:List.of("loader","server","fabricLibraries","gameLibraries"))
            cp.addAll(files(engine,catalog,category));
        server=engine.resolve(catalog.getAsJsonArray("server").get(0).getAsJsonObject().get("file").getAsString()).toString();
        libraries=String.join(File.pathSeparator,cp);
        var modsList=new ArrayList<String>();
        try(var jars=Files.newDirectoryStream(home.resolve("mods"),"*.jar")) {
            for (var file:jars) try(var zip=new ZipFile(dependency(file).toFile())) {
                var info=zip.getEntry("fabric.mod.json");
                if (info==null) continue;
                try(var in=new InputStreamReader(zip.getInputStream(info),StandardCharsets.UTF_8)) {
                    if ("rsl_probe".equals(JsonParser.parseReader(in).getAsJsonObject().get("id").getAsString()))
                        modsList.add(file.toString());
                }
            }
        }
        if (modsList.size()!=1) throw new IOException("Expected one rsl_probe mod in "+home.resolve("mods"));
        modsList.addAll(files(engine,catalog,"mods"));
        String extra=System.getenv("RSL_ENGINE_MODS");
        if (extra!=null && !extra.isBlank()) {
            for (String path:extra.split(File.pathSeparator)) {
                if (path.isBlank()) continue;
                var jar=Path.of(path);
                if (!jar.isAbsolute() || !Files.isRegularFile(jar)) throw new IOException("Missing local Fabric mod: "+path);
                modsList.add(dependency(jar).toString());
            }
        }
        mods=String.join(File.pathSeparator,modsList);
    }

    // Leave the VM policy to callers who supply their own Java options.
    static boolean tier1() {
        String option=System.getenv("RSL_ENGINE_TIER1");
        if (File.separatorChar=='/') return "1".equals(option);
        if ("0".equals(option)) return false;
        String vm=System.getProperty("java.vm.name");
        return (vm.contains("OpenJDK") || vm.contains("HotSpot")) &&
                System.getenv("JAVA_TOOL_OPTIONS")==null && System.getenv("JDK_JAVA_OPTIONS")==null &&
                System.getenv("_JAVA_OPTIONS")==null;
    }

    ProcessBuilder command(Path target,Path input,String id,Scenario spec) throws IOException {
        Path out=Files.createDirectories(target.resolve(id));
        if (Files.exists(out.resolve("execution.json"))) throw new FileAlreadyExistsException(out.toString());
        var cwd=Files.createTempDirectory(Files.createDirectories(target.resolve(".engine")),"process-");
        var tmp=Files.createDirectories(cwd.resolve("tmp"));
        Files.writeString(cwd.resolve("server.properties"),"server-ip=127.0.0.1\nserver-port=0\nlevel-name=world\n");
        var args=new ArrayList<>(List.of(javaCommand,"-Dfile.encoding=UTF-8","-Djava.io.tmpdir="+tmp));
        var world=spec.conditions().getAsJsonObject("world");
        if (world!=null && (world.has("overlays") || world.has("kind") &&
                Set.of("copy","backup","seed").contains(world.get("kind").getAsString()))) {
            Json.write(out.resolve("world.json"),WorldCopy.prepare(input.resolve("scenario.json"),cwd.resolve("world"),spec));
            args.add("-Drsl.world="+out.resolve("world.json"));
        }
        if (File.separatorChar=='\\') args.add("-XX:ActiveProcessorCount=6");
        if (tier1()) {
            args.add("-XX:TieredStopAtLevel=1");
            if (File.separatorChar=='\\') args.addAll(List.of("-XX:+UseParallelGC",
                    "-XX:CompileThresholdScaling=0.16","-XX:CICompilerCount=3"));
        }
        args.addAll(List.of("-Xmx2500m","-Drsl.mode=execute","-Drsl.runId="+id,"-Drsl.input="+input,"-Drsl.root="+target,
                "-Drsl.rounds=3","-Drsl.window=600","-Dfabric.defaultModDistributionNamespace=official",
                "-Dfabric.defaultMixinRemapType=static","-Dfabric.gameJarPath="+server,"-Dfabric.addMods="+mods,
                "-Dfabric-api.gametest","-Dfabric-api.gametest.report-file="+out.resolve("gametest.xml"),
                "-cp",libraries,mainClass,"nogui"));
        return new ProcessBuilder(args).directory(cwd.toFile());
    }

    /** Legacy standalone Unix entry point, for prepared inputs outside the job manager. */
    public static void main(String[] args) throws Exception {
        TrialRunner.standalone(Path.of(args[0]),Path.of(args[1]),Path.of(args[2]),args[3]);
    }
}
