package dev.rsl.exchange;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.exchange.Nbt.Compound;
import java.util.*;

/** Bridge the blueprint's entity records and both formats' local NBT payloads. */
final class ExchangeObjects {
    private ExchangeObjects() {}

    static void losses(Blueprint bp,StructureExchange.Report report,boolean lite) {
        for (boolean tile:List.of(false,true)) {
            var entries=tile?bp.blockEntities():bp.entities();
            for (int index=0;index<entries.size();index++) {
                var row=entries.get(index);
                String part=row.has("part")?row.get("part").getAsString():Blueprint.MAIN;
                for (String field:row.keySet()) {
                    if (Set.of("part","pos","id","inventory","nbt","nbtTypes").contains(field)) continue;
                    if (!tile && (field.equals("blockPos") && !lite || field.equals("velocity") || field.equals("rotation"))) continue;
                    var detail=Json.obj("index",index,"id",row.get("id"),"pos",row.get("pos"),"field",field);
                    if (field.equals("initialization")) {
                        var setup=row.getAsJsonObject("initialization");
                        for (String key:List.of("default","capacity","emptySlots","keepExisting"))
                            if (setup.has(key)) detail.add(key,setup.get(key));
                        report.loss("INVENTORY_INITIALIZATION",part,detail);
                        continue;
                    }
                    if (Set.of("width","height","size","name","owner","blockPos").contains(field))
                        detail.add("value",row.get(field));
                    report.loss(tile?"BLOCK_ENTITY_FIELD":"ENTITY_FIELD",part,detail);
                }
            }
        }
    }

    static boolean inPart(JsonObject o, String part) {
        return part.equals(o.has("part") ? o.get("part").getAsString() : "main");
    }

    static List<Double> relative(JsonObject object, Pos min) {
        JsonElement pos = object.get("pos");
        if (pos.isJsonArray()) {
            var a = pos.getAsJsonArray();
            return List.of(a.get(0).getAsDouble() - min.x(), a.get(1).getAsDouble() - min.y(),
                    a.get(2).getAsDouble() - min.z());
        }
        var p = pos.getAsJsonObject();
        return List.of(p.get("x").getAsDouble() - min.x(), p.get("y").getAsDouble() - min.y(),
                p.get("z").getAsDouble() - min.z());
    }

    static Pos floor(List<? extends Number> p) {
        return new Pos((int) Math.floor(p.get(0).doubleValue()), (int) Math.floor(p.get(1).doubleValue()),
                (int) Math.floor(p.get(2).doubleValue()));
    }

    static JsonObject unpack(String part, Pos min, List<?> local, Compound data, boolean block) {
        JsonObject pos = block ? Json.GSON.toJsonTree(min.add(StructureExchange.xyz(local))).getAsJsonObject()
                : Json.obj("x", ((Number)local.get(0)).doubleValue() + min.x(),
                           "y", ((Number)local.get(1)).doubleValue() + min.y(),
                           "z", ((Number)local.get(2)).doubleValue() + min.z());
        var fields = new Compound();
        fields.putAll(data);
        if (block) {
            fields.remove("x"); fields.remove("y"); fields.remove("z");
        } else {
            fields.remove("Pos");
            if (fields.get("Motion") instanceof List<?> velocity && velocity.size()==3) {
                fields.remove("Motion");
                fields.put("velocity",new Compound("x",velocity.get(0),"y",velocity.get(1),"z",velocity.get(2)));
            }
        }
        var result = Json.obj("part", part, "pos", pos, "id", fields.remove("id"));
        var types = new JsonObject();
        if (fields.get("Items") instanceof List<?>) {
            var inventory = new JsonArray();
            for (var item : fields.compounds("Items")) {
                var stack = new Compound();
                stack.putAll(item);
                if (stack.containsKey("Slot")) stack.put("slot", stack.remove("Slot"));
                if (stack.containsKey("Count")) stack.put("count", stack.remove("Count"));
                widths(stack, "/inventory/" + inventory.size(), types);
                inventory.add(Json.GSON.toJsonTree(stack));
            }
            result.add("inventory", inventory);
            fields.remove("Items");
        }
        widths(fields, "/nbt", types);
        result.add("nbt", Json.GSON.toJsonTree(fields));
        if (!types.isEmpty()) result.add("nbtTypes", types);
        return result;
    }

    private static List<Double> motion(Object value) {
        if (value instanceof Compound v) return List.of(((Number)v.get("x")).doubleValue(),
                ((Number)v.get("y")).doubleValue(),((Number)v.get("z")).doubleValue());
        return ((List<?>)value).stream().map(n->((Number)n).doubleValue()).toList();
    }

    static Compound packEntity(JsonObject object) {
        var fields=pack(object);
        var types = object.has("nbtTypes") ? object.getAsJsonObject("nbtTypes") : new JsonObject();
        if (object.has("velocity")) fields.put("velocity",decode(object.get("velocity"),"/velocity",types));
        if (fields.containsKey("velocity")) fields.put("Motion",motion(fields.remove("velocity")));
        if (object.has("rotation")) fields.put("Rotation",decode(object.get("rotation"),"/rotation",types));
        if (fields.get("Rotation") instanceof List<?> rotation)
            fields.put("Rotation",rotation.stream().map(n->((Number)n).floatValue()).toList());
        return fields;
    }
    static Compound pack(JsonObject object) {
        var types = object.has("nbtTypes") ? object.getAsJsonObject("nbtTypes") : new JsonObject();
        var fields = object.has("nbt") ? (Compound) decode(object.get("nbt"), "/nbt", types) : new Compound();
        if (object.has("id")) fields.put("id", object.get("id").getAsString());
        if (object.has("inventory")) {
            var stacks = new ArrayList<Compound>();
            for (var item : object.getAsJsonArray("inventory")) {
                var stack = (Compound) decode(item, "/inventory/" + stacks.size(), types);
                if (stack.containsKey("slot")) stack.put("Slot", ((Number) stack.remove("slot")).byteValue());
                if (stack.containsKey("count")) stack.put("count", stack.number("count"));
                stacks.add(stack);
            }
            fields.put("Items", stacks);
        }
        return fields;
    }

    private static String child(String path, String name) {
        return path + "/" + name.replace("~","~0").replace("/","~1");
    }

    // JSON does not distinguish byte, short, int, long, float, double or the primitive array tags.
    private static void widths(Object value, String path, JsonObject types) {
        if (value instanceof Compound c) c.forEach((k, v) -> widths(v, child(path, k), types));
        else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) widths(list.get(i), path + "/" + i, types);
        } else if (!(value instanceof String)) types.addProperty(path, Nbt.type(value));
    }

    private static Object decode(JsonElement value, String path, JsonObject types) {
        int kind = types.has(path) ? types.get(path).getAsInt() : 0;
        if (value.isJsonObject()) {
            Compound tag = new Compound();
            value.getAsJsonObject().entrySet().forEach(e -> {
                if (!e.getValue().isJsonNull()) tag.put(e.getKey(), decode(e.getValue(), child(path, e.getKey()), types));
            });
            return tag;
        }
        if (value.isJsonArray()) {
            if (kind == 7) return Json.GSON.fromJson(value, byte[].class);
            if (kind == 11) return Json.GSON.fromJson(value, int[].class);
            if (kind == 12) return Json.GSON.fromJson(value, long[].class);
            var list = new ArrayList<>();
            for (var child : value.getAsJsonArray()) list.add(decode(child, path + "/" + list.size(), types));
            return list;
        }
        var p = value.getAsJsonPrimitive();
        if (p.isString()) return p.getAsString();
        if (p.isBoolean()) return (byte) (p.getAsBoolean() ? 1 : 0);
        return switch (kind) {
            case 1 -> p.getAsByte();
            case 2 -> p.getAsShort();
            case 3 -> p.getAsInt();
            case 4 -> p.getAsLong();
            case 5 -> p.getAsFloat();
            case 6 -> p.getAsDouble();
            default -> {
                String text = p.getAsString();
                if (text.contains(".") || text.contains("e") || text.contains("E")) yield p.getAsDouble();
                long n = p.getAsLong();
                if (n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE) yield (int) n;
                yield n;
            }
        };
    }
}
