package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Semantics;
import java.util.*;

/** Edges are owned by the importing package. The same root in another package can name a different lock item. */
final class PackageGraph {
    static final String LOCAL = "local";
    record Module(String owner, String path) {
        String identity(String name) { return "$" + owner + "$" + path + "." + name; }
    }

    private final Map<String,String> directories = new HashMap<>();
    private final Map<String,Map<String,String>> roots = new HashMap<>();
    private final Map<String,List<String>> publicRoots = new HashMap<>();
    private final boolean standalone;

    PackageGraph(String lock) {
        standalone = lock == null || lock.isBlank();
        if (standalone) return;
        try {
            var data = JsonParser.parseString(lock).getAsJsonObject();
            if (!new JsonPrimitive(Semantics.current()).equals(data.get("semanticRevision"))
                    || Semantics.isV3() && !new JsonPrimitive(2).equals(data.get("format")))
                throw new IllegalArgumentException("SEMANTIC_REVISION rsl.lock 缺少或不匹配 semanticRevision，请通过 Project.open 解析原依赖后重新编译");
            var packages = data.getAsJsonObject("packages");
            if (packages == null || !data.has("roots")) throw new IllegalArgumentException("rsl.lock 缺少 packages 或 roots");
            var items = new HashMap<String,String>();
            for (var e : packages.entrySet()) {
                var pin = e.getValue().getAsJsonObject();
                String id = pin.get("id").getAsString(), version = pin.get("version").getAsString();
                String directory = ".rsl/packages/" + pin.get("source").getAsString() + "/" + id + "/" + version;
                String owner = id + "@" + version;
                directories.put(directory,owner);
                items.put(e.getKey(),owner);
            }
            bind(LOCAL,data,items);
            for (var e : packages.entrySet()) bind(items.get(e.getKey()),e.getValue().getAsJsonObject(),items);
            roots.get(LOCAL).forEach((alias,owner) -> publicRoots.computeIfAbsent(owner,k -> new ArrayList<>()).add(alias));
        } catch (JsonParseException | ClassCastException | IllegalStateException | NullPointerException ex) {
            throw new IllegalArgumentException("rsl.lock 的依赖图格式错误：" + ex.getMessage(),ex);
        }
    }

    private void bind(String owner,JsonObject pin,Map<String,String> items) {
        var aliases = new TreeMap<String,String>();
        for (var edge : pin.getAsJsonObject("roots").entrySet()) {
            String key = edge.getValue().getAsString();
            String target = items.get(key);
            if (target == null) throw new IllegalArgumentException("rsl.lock 缺少锁项 " + owner + " -> " + key);
            aliases.put(edge.getKey(),target);
        }
        var other = roots.putIfAbsent(owner,aliases);
        if (other != null && !other.equals(aliases)) throw new IllegalArgumentException("rsl.lock 同版本的依赖根冲突：" + owner);
    }

    String owner(String file) {
        if (!file.startsWith(".rsl/packages/")) return LOCAL;
        String[] segments = file.split("/",7);
        if (segments.length == 7) {
            String packagePath = file.substring(0,file.length() - segments[6].length() - 1);
            String name = directories.get(packagePath);
            if (name != null) return name;
        }
        throw new IllegalArgumentException("MISSING_LOCK " + file + " 没有对应的 rsl.lock 锁项");
    }

    Module imported(String owner, String path) {
        int dot = path.indexOf('.');
        String first = dot < 0 ? path : path.substring(0,dot);
        if (first.equals("std")) {
            if (owner.startsWith("rsl/std@") || standalone) return new Module(owner,path);
            String std = roots.getOrDefault(owner,Map.of()).get("std");
            return std == null ? null : new Module(std,path);
        }
        String to = roots.getOrDefault(owner,Map.of()).get(first);
        if (to == null) return new Module(owner,path);
        return new Module(to,dot < 0 ? "" : path.substring(dot + 1));
    }

    List<String> entries(Module module, String name) {
        String path = module.path() + "." + name;
        if (module.owner().equals(LOCAL)) return List.of(path);
        return publicRoots.getOrDefault(module.owner(),List.of()).stream()
                .map(alias -> alias.equals("std") ? path : alias + "." + path).toList();
    }
}
