package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.TrialArchive;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import static dev.rsl.core.Json.obj;

/** Run a local, exported engine on Unix without PowerShell or a network connection. */
public final class NativeEngine {
    private final Path home, input, runs, engine;
    private final String id;
    private final String javaCommand=Path.of(System.getProperty("java.home"),"bin","java").toString();
    private final JsonObject files;
    private final String server, mods, libraries;
    private List<String> files(String category) throws IOException {
        var paths=new ArrayList<String>();
        for (var entry:files.getAsJsonArray(category)) {
            var data=entry.getAsJsonObject();
            Path archive=engine.resolve(data.get("file").getAsString());
            if (!Files.isRegularFile(archive) || Files.size(archive)!=data.get("bytes").getAsLong())
                throw new IOException("Missing or incompatible engine dependency: "+archive);
            paths.add(archive.toString());
        }
        return paths;
    }
    private NativeEngine(String[] args) throws IOException {
        home=Path.of(args[0]).toAbsolutePath();
        runs=Path.of(args[1]).toAbsolutePath();
        input=Path.of(args[2]).toAbsolutePath();
        id=args[3];
        String location=System.getenv("RSL_ENGINE_HOME");
        if (location==null || location.isBlank()) throw new IOException("Set RSL_ENGINE_HOME to the exported engine directory.");
        engine=Path.of(location).toAbsolutePath();
        files=Json.read(home.resolve("scripts/engine/engine-26.4.1.json"));
        var installed=Json.read(engine.resolve("engine.json"));
        for (String key:List.of("minecraft","mainClass"))
            if (!files.get(key).equals(installed.get(key))) throw new IOException("Engine mismatch: "+key);
        var cp=new ArrayList<String>();
        for (String category:List.of("loader","server","fabricLibraries","gameLibraries")) cp.addAll(files(category));
        server=files("server").getFirst();
        libraries=String.join(File.pathSeparator,cp);
        var modsList=new ArrayList<String>();
        try(var jars=Files.newDirectoryStream(home.resolve("mods"),"*.jar")) {
            for (var file:jars) try(var zip=new ZipFile(file.toFile())) {
                var info=zip.getEntry("fabric.mod.json");
                if (info==null) continue;
                try(var in=new InputStreamReader(zip.getInputStream(info),java.nio.charset.StandardCharsets.UTF_8)) {
                    if ("rsl_probe".equals(JsonParser.parseReader(in).getAsJsonObject().get("id").getAsString()))
                        modsList.add(file.toString());
                }
            }
        }
        if (modsList.size()!=1) throw new IOException("Expected one rsl_probe mod in "+home.resolve("mods"));
        modsList.addAll(files("mods"));
        String extra=System.getenv("RSL_ENGINE_MODS");
        if (extra!=null && !extra.isBlank()) {
            for (String path:extra.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (path.isBlank()) continue;
                var jar=Path.of(path);
                if (!jar.isAbsolute() || !Files.isRegularFile(jar)) throw new IOException("Missing local Fabric mod: "+path);
                modsList.add(jar.toString());
            }
        }
        mods=String.join(File.pathSeparator,modsList);
    }
    public static void main(String[] args) throws Exception {
        new NativeEngine(args).execute();
    }
    private void execute() throws Exception {
        var scenario=Json.read(input.resolve("scenario.json"));
        JsonObject world=scenario.has("conditions")?scenario.getAsJsonObject("conditions").getAsJsonObject("world"):null;
        boolean prepare=world!=null && (world.has("overlays") ||
                world.has("kind") && Set.of("copy","backup","seed").contains(world.get("kind").getAsString()));
        int count=scenario.getAsJsonArray("trials").size();
        if (count<2) { run(runs,-1,prepare);return; }
        Path root=runs.resolve(id);
        var receipts=new ArrayList<String>();
        receipts.add(root.toString());
        var tests=new StringBuilder("<testsuite>\n");
        var usage=new JsonArray();
        long advanced=0;
        for(int i=0;i<count;i++) {
            var dest=root.resolve("trials/"+i);
            var child=dest.resolve(id);
            try { run(dest,i,prepare); }
            finally {
                for(var name:List.of("native-started.json","profile-check.json","active-profile.json","world.json","site.json"))
                    if(Files.exists(child.resolve(name)) && !Files.exists(root.resolve(name))) Files.copy(child.resolve(name),root.resolve(name));
                if (Files.isRegularFile(child.resolve("tick-usage.json"))) {
                    var bill=Json.read(child.resolve("tick-usage.json"));
                    advanced=Math.addExact(advanced,bill.get("advancedGt").getAsLong());
                    usage.addAll(bill.getAsJsonArray("tickUsage"));
                    Json.write(root.resolve("tick-usage.json"),obj("advancedGt",advanced,"maxGt",bill.get("maxGt"),"tickUsage",usage));
                }
            }
            receipts.add(child.toString());
            tests.append(Files.readString(child.resolve("gametest.xml")).replaceFirst("^\\s*<\\?xml.*?\\?>","")).append('\n');
        }
        Files.writeString(root.resolve("gametest.xml"),tests.append("</testsuite>\n"));
        TrialArchive.main(receipts.toArray(String[]::new));
    }
    private void run(Path target,int index,boolean world) throws Exception {
        Path out=Files.createDirectories(target.resolve(id));
        if (Files.exists(out.resolve("execution.json"))) throw new FileAlreadyExistsException(out.toString());
        var cwd=Files.createTempDirectory(Files.createDirectories(target.resolve(".engine")),"process-");
        var tmp=Files.createDirectories(cwd.resolve("tmp"));
        Files.writeString(cwd.resolve("server.properties"),"server-ip=127.0.0.1\nserver-port=0\nlevel-name=world\n");
        var args=new ArrayList<>(List.of(javaCommand,"-Dfile.encoding=UTF-8","-Djava.io.tmpdir="+tmp));
        if (world) {
            var prepare=new ArrayList<>(args);
            prepare.addAll(List.of("-cp",home.resolve("tools/lib").toString()+File.separator+"*","dev.rsl.history.WorldCopy",
                    input.resolve("scenario.json").toString(),cwd.resolve("world").toString(),out.resolve("world.json").toString()));
            if(new ProcessBuilder(prepare).directory(cwd.toFile()).inheritIO().start().waitFor()!=0)
                throw new IOException("Cannot prepare world in "+cwd);
            args.add("-Drsl.world="+out.resolve("world.json"));
        }
        args.addAll(List.of("-Xmx2500m","-Drsl.mode=execute","-Drsl.runId="+id,"-Drsl.input="+input,"-Drsl.root="+target,
                "-Drsl.rounds=3","-Drsl.window=600","-Dfabric.defaultModDistributionNamespace=official",
                "-Dfabric.defaultMixinRemapType=static","-Dfabric.gameJarPath="+server,"-Dfabric.addMods="+mods,
                "-Dfabric-api.gametest","-Dfabric-api.gametest.report-file="+out.resolve("gametest.xml"),
                "-cp",libraries,files.get("mainClass").getAsString(),"nogui"));
        var start=new ProcessBuilder(args).directory(cwd.toFile()).inheritIO();
        if(index<0) start.environment().remove("RSL_TRIAL_INDEX");
        else start.environment().put("RSL_TRIAL_INDEX",String.valueOf(index));
        if (start.start().waitFor()!=0 || Files.notExists(out.resolve("execution.json")) || Files.notExists(out.resolve("gametest.xml")))
            throw new IOException("Native server failed in "+cwd);
    }
}
