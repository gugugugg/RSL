package dev.rsl.project;

import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** The RSL manifest uses TOML tables, strings and inline dependency records. */
final class Manifest {
    record Connector(String entry,String input,String output) {}
    private static final Pattern CONNECTOR=Pattern.compile("([^()\\s]+)\\s*\\(\\s*([^,()\\s]+)\\s*,\\s*([^,()\\s]+)\\s*\\)");
    final Map<String,Connector> connectors=new TreeMap<>();
    record Dependency(String id, String version, String source, String alias) {
        String key() { return alias.isEmpty() ? id : alias + ":" + id; }
        String root() { return alias.isEmpty() ? id.substring(id.indexOf('/') + 1) : alias; }
        String coordinate() { return id + "@" + version; }
        String keyIn(Dependency parent) {
            return parent == null || alias.isEmpty() ? key() : parent.coordinate() + ">" + key();
        }
    }
    private final Map<String,String> values = new TreeMap<>();
    final Map<String,Dependency> dependencies = new TreeMap<>();
    private final Map<Dependency,String> locations = new HashMap<>();
    final String text;
    private final Path file;

    Manifest(Path directory) throws IOException {
        file = directory.resolve("rsl.toml");
        text = Files.readString(file).replaceFirst("^\\uFEFF", "");
        var roots = new HashMap<String,Dependency>();
        String table = "";
        int number = 0;
        for (String line : text.lines().toList()) {
            number++;
            try {
                String s = split(line, '#').getFirst().trim();
                if (s.isEmpty()) continue;
                if (s.startsWith("[") && s.endsWith("]")) {
                    table = s.substring(1, s.length() - 1).trim();
                    continue;
                }
                var pair = split(s, '=');
                if (pair.size() != 2) throw new IllegalArgumentException("expected key = value");
                String key = atom(pair.getFirst()), v = pair.getLast().trim();
                if (table.equals("connectors")) {
                    if (connectors.putIfAbsent(key,connector(v))!=null)
                        throw new IllegalArgumentException("DUPLICATE_CONNECTOR "+key);
                    continue;
                }
                if (!table.equals("dependencies")) {
                    if (values.putIfAbsent(table + "." + key, atom(v)) != null)
                        throw new IllegalArgumentException("duplicate key " + key);
                    continue;
                }
                var fields = new HashMap<String,String>();
                if (v.startsWith("{") && v.endsWith("}")) {
                    for (String item : split(v.substring(1, v.length()-1), ',')) {
                        var field = split(item, '=');
                        if (field.size() != 2) throw new IllegalArgumentException("invalid dependency field " + item);
                        String name = atom(field.getFirst());
                        if (!Set.of("package","source","version","alias").contains(name))
                            throw new IllegalArgumentException("未知依赖字段 " + name);
                        if (fields.putIfAbsent(name,atom(field.getLast())) != null)
                            throw new IllegalArgumentException("重复依赖字段 " + name);
                    }
                } else fields.put("version", atom(v));
                String id = fields.getOrDefault("package", key);
                String version = fields.get("version");
                String alias = fields.getOrDefault("alias", key.equals(id) ? "" : key);
                checkId(id, version);
                var dep = new Dependency(id, version, fields.getOrDefault("source",""), alias);
                if (!dep.root().matches("[A-Za-z_][A-Za-z_0-9]*") || dep.root().equals("std") && !id.equals("rsl/std"))
                    throw new IllegalArgumentException("依赖根 " + dep.root() + " 无效或保留，请显式指定英文 alias");
                var conflict = roots.putIfAbsent(dep.root(),dep);
                if (conflict != null) throw new IllegalArgumentException("依赖根 " + dep.root() + " 重名，"
                        + conflict.coordinate() + " 在 " + location(conflict) + "，" + dep.coordinate() + " 需要不同 alias");
                locations.put(dep,file + ":" + number);
                if (dependencies.putIfAbsent(key, dep) != null) throw new IllegalArgumentException("duplicate dependency " + key);
            } catch (RuntimeException e) {
                throw new IOException(file + ":" + number + " " + e.getMessage(), e);
            }
        }
    }

    private static Connector connector(String text) {
        if (text.startsWith("{") && text.endsWith("}")) {
            var fields=new HashMap<String,String>();
            for (var item:split(text.substring(1,text.length()-1),',')) {
                var pair=split(item,'=');
                if (pair.size()!=2 || fields.putIfAbsent(atom(pair.getFirst()),atom(pair.getLast()))!=null)
                    throw new IllegalArgumentException("CONNECTOR_FIELD "+item);
            }
            if (fields.keySet().equals(Set.of("entry","input","output")) && fields.values().stream().noneMatch(String::isBlank))
                return new Connector(fields.get("entry"),fields.get("input"),fields.get("output"));
        } else {
            var match=CONNECTOR.matcher(atom(text).trim());
            if (match.matches()) return new Connector(match.group(1),match.group(2),match.group(3));
        }
        throw new IllegalArgumentException("CONNECTOR_FORMAT 需要 module.Component(input,output) 或 entry、input、output 表");
    }

    void addConnectors(JsonObject pin,String version) {
        if (connectors.isEmpty()) return;
        var registry=new JsonObject();
        connectors.forEach((name,c)->registry.add(name,Json.obj("entry",c.entry(),"input",c.input(),
                "output",c.output(),"version",version)));
        pin.add("connectors",registry);
    }

    void writeConnectors(StringBuilder text) {
        if (connectors.isEmpty()) return;
        text.append("\n[connectors]\n");
        connectors.forEach((name,c)->text.append(Json.GSON.toJson(name)).append(" = { entry = ")
                .append(Json.GSON.toJson(c.entry())).append(", input = ").append(Json.GSON.toJson(c.input()))
                .append(", output = ").append(Json.GSON.toJson(c.output())).append(" }\n"));
    }

    static void checkId(String id, String version) {
        if (id == null || !id.matches("[\\w-][\\w.-]*/[\\w-][\\w.-]*"))
            throw new IllegalArgumentException("expected publisher/package, got " + id);
        if (version == null || !version.matches("[\\w-][\\w.+-]*"))
            throw new IllegalArgumentException("expected exact package version, got " + version);
    }

    String get(String key, String fallback) { return values.getOrDefault(key, fallback); }
    String location(Dependency dep) { return locations.getOrDefault(dep,file.toString()); }
    Map<String,String> roots(Dependency owner) {
        var roots = new TreeMap<String,String>();
        for (var dep : dependencies.values()) roots.put(dep.root(),dep.keyIn(owner));
        return roots;
    }

    private static String atom(String text) {
        String s = text.trim();
        if (s.startsWith("\"") && s.endsWith("\"")) return JsonParser.parseString(s).getAsString();
        if (s.startsWith("'") && s.endsWith("'")) return s.substring(1, s.length()-1);
        if (s.isEmpty() || s.startsWith("\"") || s.startsWith("'")) throw new IllegalArgumentException("invalid value " + s);
        return s;
    }

    private static List<String> split(String line, char separator) {
        int start = 0, depth = 0;
        char quote = 0;
        var parts = new ArrayList<String>();
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (ch == '\\' && quote == '"') i++;
                else if (ch == quote) quote = 0;
            } else if (ch == '\'' || ch == '"') quote = ch;
            else if (ch == '{') depth++;
            else if (ch == '}') depth--;
            else if (ch == separator && depth == 0) {
                parts.add(line.substring(start, i));
                if (separator == '#') return parts;
                start = i+1;
            }
        }
        parts.add(line.substring(start));
        return parts;
    }
}
