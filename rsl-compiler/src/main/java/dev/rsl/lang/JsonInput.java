package dev.rsl.lang;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.rsl.core.Aggregates;
import dev.rsl.core.Json;
import dev.rsl.core.Numbers;
import dev.rsl.core.Pos;
import dev.rsl.core.TypeText;
import dev.rsl.lang.Ast.Decl;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** External parameters retain their JSON shape until a declaration supplies the target type. */
public record JsonInput(JsonElement value) {
    private static final Pattern DURATION=Pattern.compile("(-?[0-9]+(?:[.][0-9]+)?)(gt|rt|s|min|h)");

    public JsonInput {
        if (value==null || value.isJsonNull()) throw new IllegalArgumentException("参数缺值");
    }

    /** Null tells the caller to keep the compiler's provenance for a physical definition or instance. */
    public static JsonElement freeze(Object value) {
        if (value instanceof JsonInput input) return input.value.deepCopy();
        if (value instanceof Eval.Struct record) {
            var fields=new JsonObject();
            for (var entry:record.fields().entrySet()) {
                JsonElement v=freeze(entry.getValue());
                if (v==null) return null;
                fields.add(entry.getKey(),v);
            }
            return Json.obj("type",record.type(),"fields",fields);
        }
        if (value instanceof Eval.Choice choice) return Json.obj("type",choice.type(),"name",choice.name());
        if (value instanceof Values.Variant variant) {
            var items=freezeItems(variant.items());
            return items==null ? null : Json.obj("tag",variant.tag(),"items",items);
        }
        if (value instanceof Aggregates.RangeValue) return Aggregates.encode(value);
        if (value instanceof Map<?,?> map) {
            Aggregates.requireOrdered(map);
            var entries=new JsonArray();
            for (var entry:map.entrySet()) {
                var pair=freezeItems(List.of(entry.getKey(),entry.getValue()));
                if (pair==null) return null;
                entries.add(pair);
            }
            return Json.obj("type","Map","entries",entries);
        }
        if (value instanceof Set<?> || value instanceof List<?>) {
            Aggregates.requireOrdered(value);
            var items=freezeItems((Iterable<?>)value);
            if (items==null) return null;
            if (value instanceof Set<?>) return Json.obj("type","Set","items",items);
            if (value instanceof Aggregates.Typed t && TypeText.base(t.type()).equals("Tuple"))
                return Json.obj("type","Tuple","items",items);
            return items;
        }
        if (value instanceof Pos || value instanceof Eval.Vec || value instanceof Eval.Point)
            return Json.GSON.toJsonTree(value);
        if (value instanceof String || value instanceof Boolean || value instanceof Numbers.CharValue ||
                Numbers.typeOf(value)!=null) return Numbers.encode(value);
        return null;
    }

    private static JsonArray freezeItems(Iterable<?> items) {
        var array=new JsonArray();
        for (Object item:items) {
            JsonElement v=freeze(item);
            if (v==null) return null;
            array.add(v);
        }
        return array;
    }

    /** Only explicit external shapes participate in ordinary direct-position inference. */
    String shape() {
        if (value.isJsonPrimitive()) return Eval.typeOf(scalar(value,"String"));
        if (value.isJsonArray()) return Eval.typeOf(children(value));
        var obj=object(value);
        if (!obj.has("type") || !obj.get("type").isJsonPrimitive()) return "?";
        String tag=string(obj.get("type"));
        if (tag.startsWith("$") && (obj.has("fields") || obj.has("name"))) return tag;
        return switch (tag) {
            case "Map" -> Eval.typeOf(map("Map<?,?>"));
            case "Tuple" -> Eval.typeOf(ValueShapes.tuple(items("Tuple")));
            case "Set" -> "Set<"+ValueShapes.elements(items("Set"))+">";
            case "Range" -> string(obj.get("rangeType"));
            default -> obj.has("value") ? Eval.typeOf(scalar(value,tag)) : "?";
        };
    }

    Object materialize(Eval eval, String type, Decl declaration) {
        try {
            if (declaration!=null) {
                if (declaration.kind().equals("record")) return record(eval,type,declaration);
                if (declaration.kind().equals("enum")) return choice(type,declaration);
            }
            return switch (TypeText.base(type)) {
                case "Array","List","Tuple" -> items(TypeText.base(type));
                case "Set" -> new LinkedHashSet<>(items("Set"));
                case "Map" -> map(type);
                case "Result","Optional" -> {
                    var obj=object(value);
                    var tag=string(obj.get("tag"));
                    yield new Values.Variant(tag,children(obj.get("items")));
                }
                case "Pos","Size","Vec","Point" -> coordinates();
                case "Range" -> {
                    if (!(Aggregates.decode(value) instanceof Aggregates.Progression p))
                        throw new IllegalArgumentException("范围需要起点、终点和步长");
                    yield new Eval.Range(p);
                }
                default -> scalar(value,type);
            };
        } catch (ClassCastException | IllegalStateException | NumberFormatException ex) {
            throw new IllegalArgumentException("参数格式与 "+type+" 不符",ex);
        }
    }

    private Object record(Eval eval,String type,Decl decl) {
        var fields=object(value);
        if (fields.has("fields") && fields.has("type") && fields.get("type").isJsonPrimitive() &&
                (fields.get("type").getAsString().startsWith("$") ||
                 decl.params().stream().noneMatch(p -> p.name().equals("fields")))) {
            if (!type.equals(string(fields.get("type"))) || fields.size()!=2)
                throw new IllegalArgumentException("记录类型不符，期望 "+type);
            fields=object(fields.get("fields"));
        }
        var args=new LinkedHashMap<String,Object>();
        for (var entry:fields.entrySet()) args.put(entry.getKey(),new JsonInput(entry.getValue()));
        return eval.inputRecord(decl,type,args);
    }

    private Object choice(String type,Decl decl) {
        String name;
        if (value.isJsonPrimitive()) name=string(value);
        else {
            var obj=object(value);
            if (!type.equals(string(obj.get("type"))) || obj.size()!=2)
                throw new IllegalArgumentException("枚举类型不符，期望 "+type);
            name=string(obj.get("name"));
        }
        if (decl.params().stream().noneMatch(p -> p.name().equals(name)))
            throw new IllegalArgumentException("未知枚举值 "+decl.name()+"."+name);
        return new Eval.Choice(type,name);
    }

    private List<Object> coordinates() {
        var coords=new ArrayList<Object>();
        if (value.isJsonArray()) {
            for (var v:value.getAsJsonArray()) coords.add(scalar(v,"Int"));
        } else {
            var obj=object(value);
            if (obj.size()!=3) throw new IllegalArgumentException("坐标需要 x、y、z");
            for (String key:List.of("x","y","z")) coords.add(scalar(obj.get(key),"Int"));
        }
        return coords;
    }

    private List<Object> items(String kind) {
        if (value.isJsonArray()) return children(value);
        var obj=object(value);
        if (!kind.equals(string(obj.get("type")))) throw new IllegalArgumentException("集合类型不符，期望 "+kind);
        return children(obj.get("items"));
    }

    private Map<Object,Object> map(String type) {
        var out=new LinkedHashMap<Object,Object>();
        String keyType=TypeText.base(TypeText.args(type).getFirst());
        if (value.isJsonObject()) {
            var obj=value.getAsJsonObject();
            if (!(obj.has("entries") && new JsonPrimitive("Map").equals(obj.get("type")))) {
                for (var entry:obj.entrySet()) {
                    String k=entry.getKey();
                    JsonPrimitive key;
                    if (keyType.matches("U?Int(8|16|32|64)?|BigInt")) key=new JsonPrimitive(new BigInteger(k));
                    else if (keyType.equals("Bool") && Set.of("true","false").contains(k))
                        key=new JsonPrimitive(Boolean.parseBoolean(k));
                    else key=new JsonPrimitive(k);
                    insert(out,key,entry.getValue());
                }
                return out;
            }
        }
        JsonElement entries=value.isJsonArray() ? value : object(value).get("entries");
        for (var item:array(entries)) {
            var pair=array(item);
            if (pair.size()!=2) throw new IllegalArgumentException("映射项需要键和值");
            insert(out,pair.get(0),pair.get(1));
        }
        return out;
    }

    private static void insert(Map<Object,Object> out,JsonElement key,JsonElement value) {
        if (out.putIfAbsent(new JsonInput(key),new JsonInput(value))!=null)
            throw new IllegalArgumentException("映射键重复 "+key);
    }

    private static List<Object> children(JsonElement items) {
        var result=new ArrayList<>();
        for (var x:array(items)) result.add(new JsonInput(x));
        return result;
    }
    private static JsonArray array(JsonElement value) {
        if (value==null || !value.isJsonArray()) throw new IllegalArgumentException("需要 JSON 数组");
        return value.getAsJsonArray();
    }
    private static JsonObject object(JsonElement value) {
        if (value==null || !value.isJsonObject()) throw new IllegalArgumentException("需要 JSON 对象");
        return value.getAsJsonObject();
    }
    private static String string(JsonElement value) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("需要字符串");
        return value.getAsString();
    }
    private static Object scalar(JsonElement json,String type) {
        if (json==null || json.isJsonNull()) throw new IllegalArgumentException("参数缺值");
        if (json.isJsonObject()) {
            var obj=json.getAsJsonObject();
            String name=string(obj.get("type"));
            if (!obj.has("value") || !obj.get("value").isJsonPrimitive() ||
                    (name.matches("Duration|WallDuration|Length|Angle|Frequency|ItemCount|Quantity<.*>") &&
                    (!obj.has("denominator") || !obj.get("denominator").isJsonPrimitive())))
                throw new IllegalArgumentException("数值缺失 "+name);
            return Numbers.decode(obj);
        }
        if (!json.isJsonPrimitive()) throw new IllegalArgumentException("需要 "+type+" 标量");
        var v=json.getAsJsonPrimitive();
        if (v.isBoolean()) return v.getAsBoolean();
        String text=v.getAsString();
        if (v.isNumber()) return text.matches("-?[0-9]+") ? new Numbers.IntLiteral(v.getAsBigInteger()) : v.getAsBigDecimal();
        if (type.equals("Char") && text.codePointCount(0,text.length())==1)
            return new Numbers.CharValue(text.codePointAt(0));
        if (type.equals("Duration")) {
            var m=DURATION.matcher(text);
            if (m.matches()) return Numbers.duration(m.group(1),m.group(2));
        }
        return text;
    }
}
