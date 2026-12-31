package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.project.Project;
import java.io.*;
import java.nio.file.*;
import java.util.*;

final class Arguments {
    private Arguments() {}
    static String str(JsonObject args,String key,String fallback) {
        return args.has(key)&&!args.get(key).isJsonNull()?args.get(key).getAsString():fallback;
    }
    static String require(JsonObject args,String key) {
        String s=str(args,key,null);
        if(s==null||s.isBlank())throw new IllegalArgumentException("缺少参数 "+key);
        return s;
    }
    static boolean yes(JsonObject args,String key,boolean fallback) {
        return args.has(key)?args.get(key).getAsBoolean():fallback;
    }
    static Path path(JsonObject args,String key) { return Path.of(require(args,key)).toAbsolutePath().normalize(); }
    static Path optional(JsonObject args,String key) { return args.has(key)?path(args,key):null; }
    static Path home() {
        return Path.of(System.getProperty("rsl.home",System.getenv().getOrDefault("RSL_HOME","."))).toAbsolutePath().normalize();
    }
    static Project project(JsonObject a) throws IOException {
        if(a.has("project"))return Project.open(path(a,"project"));
        Path src=a.has("source")?path(a,"source"):Path.of("");
        return Project.open(src);
    }
    static Path sidecars(Path bp) {
        Path adjacent=bp.resolveSibling(bp.getFileName()+".files");
        return Files.isDirectory(adjacent)?adjacent:bp.toAbsolutePath().getParent();
    }
    static Path runDir(JsonObject a) throws IOException {
        String ref=str(a,"report",str(a,"runId",""));
        if(ref.isEmpty())throw new IllegalArgumentException("请传入报告路径或运行号");
        Path actual=Path.of(ref).toAbsolutePath().normalize();
        if(!Files.exists(actual) && ref.matches("[a-zA-Z0-9_-]+")) {
            Path root=Acceptance.root(a,null);
            Path saved=Acceptance.lookup(root,"runs",ref);
            actual=saved!=null && Files.isDirectory(saved)?saved:root.resolve("out/runs").resolve(ref);
        }
        if (!Files.exists(actual)) throw new IOException("MISSING_RUN "+ref+" "+actual);
        if (Files.isRegularFile(actual) && actual.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".rsev")
                && !actual.getFileName().toString().equals(ObservationArchive.HISTORY))
            throw new IOException("DETACHED_HISTORY 独立历史仅供 history_show 回看，请指定运行目录或对应的 report.json");
        return ObservationArchive.resolveMember(Files.isDirectory(actual)?actual:actual.getParent());
    }
    static Pos pos(JsonElement v) {
        if(v.isJsonObject())return Json.GSON.fromJson(v,Pos.class);
        var coords=v.isJsonArray()?v.getAsJsonArray().asList().stream().mapToInt(JsonElement::getAsInt).toArray():
                Arrays.stream(v.getAsString().split(",")).map(String::trim).mapToInt(Integer::parseInt).toArray();
        if(coords.length!=3)throw new IllegalArgumentException("坐标需要 x,y,z");
        return new Pos(coords[0],coords[1],coords[2]);
    }
    static List<String> strings(JsonObject args,String name) {
        return args.has(name)?args.getAsJsonArray(name).asList().stream().map(JsonElement::getAsString).toList():List.of();
    }
    static Object value(JsonElement e) {
        if(e.isJsonNull())throw new IllegalArgumentException("参数缺值");
        if (!e.isJsonPrimitive()) return new dev.rsl.lang.JsonInput(e);
        var v=e.getAsJsonPrimitive();
        if(v.isBoolean())return v.getAsBoolean();
        if(v.isNumber()) {
            if(v.getAsString().matches("-?[0-9]+"))return new Numbers.IntLiteral(v.getAsBigInteger());
            return v.getAsBigDecimal();
        }
        return new dev.rsl.lang.JsonInput(e);
    }
    static Map<String,Object> parameters(JsonObject object) {
        var p=new LinkedHashMap<String,Object>();
        if(object!=null)object.entrySet().forEach(e->p.put(e.getKey(),value(e.getValue())));
        return p;
    }
    static JsonObject result(Compile.Product p) {
        var r=p.summary().deepCopy();
        r.addProperty("blueprint",p.path().toAbsolutePath().toString());
        if (p.scenario()!=null) {
            var dir=sidecars(p.path());
            r.addProperty("spec",dir.resolve(p.scenario().dependencies().has("memberSpecId")?"acceptance.json":"scenario.json").toString());
            r.addProperty("acceptance",dir.resolve("acceptance.json").toString());
        }
        return r;
    }
}
