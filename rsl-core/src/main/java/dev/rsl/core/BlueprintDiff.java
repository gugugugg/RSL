package dev.rsl.core;

import com.google.gson.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.BlueprintIO.SectionData;
import java.util.*;
import java.util.function.*;
import static dev.rsl.core.Json.obj;

/** Compare the expanded design, independently of archive layout and palette numbering. */
public final class BlueprintDiff {
    private final JsonArray delta = new JsonArray();
    private final boolean provenance;

    private BlueprintDiff(boolean provenance) { this.provenance = provenance; }

    /** Candidate IDs identify the operands. A fresh ID on its own is not a design change. */
    public static JsonArray changes(Blueprint before, Blueprint after) {
        return new BlueprintDiff(true).compare(before, after);
    }

    /** For patch scope and repair checks, ignore source re-spans and compiler bookkeeping. */
    public static JsonArray physicalChanges(Blueprint before, Blueprint after) {
        return new BlueprintDiff(false).compare(before, after);
    }

    /** Local comparisons exclude global metadata and part bounds, which may change outside this section. */
    public static JsonArray changes(SectionData before, SectionData after) {
        var diff = new BlueprintDiff(true);
        diff.contents(before, after);
        diff.traces(before.traceData(), after.traceData(), true);
        return diff.delta;
    }

    private JsonArray compare(Blueprint before, Blueprint after) {
        contents(data(before), data(after));
        pairs("parts", before.parts(), after.parts(), Part::id, (a, b) -> {
            if (!Objects.equals(a, b))
                delta.add(change("part", a, b, "part", a == null ? b.id() : a.id()));
        });
        if (provenance) {
            field("name", before.name(), after.name());
            field("designId", before.designId(), after.designId());
            field("profileId", before.profileId(), after.profileId());
            for (var key : keys(before.metadata().keySet(), after.metadata().keySet())) {
                var a = before.metadata().get(key);
                var b = after.metadata().get(key);
                if (key.equals("traceData") && a != null && a.isJsonObject() && b != null && b.isJsonObject())
                    traces(a.getAsJsonObject(), b.getAsJsonObject(), false);
                else metadata(key, "/metadata/" + token(key), a, b);
            }
        }
        return delta;
    }

    private void field(String key, String a, String b) {
        if (!Objects.equals(a, b)) delta.add(change("blueprint", a, b, "field", key));
    }

    private static String token(String key) { return key.replace("~", "~0").replace("/", "~1"); }

    /** Name the changed value by JSON Pointer rather than repeating a complete operation or dependency list. */
    private void metadata(String field, String pointer, JsonElement a, JsonElement b) {
        if (a == b) return;
        if (a != null && b != null && a.isJsonObject() && b.isJsonObject()) {
            var left = a.getAsJsonObject();
            var right = b.getAsJsonObject();
            for (var key : keys(left.keySet(), right.keySet()))
                metadata(field, pointer + "/" + token(key), left.get(key), right.get(key));
        } else if (a != null && b != null && a.isJsonArray() && b.isJsonArray()) {
            var left = a.getAsJsonArray();
            var right = b.getAsJsonArray();
            int n = left.size(), m = right.size();
            if (n != m) while (n > 0 && m > 0 && same(left.get(n - 1), right.get(m - 1))) {
                n--;
                m--;
            }
            for (int i = 0; i < Math.max(n, m); i++)
                metadata(field, pointer + "/" + i, i < n ? left.get(i) : null, i < m ? right.get(i) : null);
        } else if (!same(a, b)) {
            delta.add(change("metadata", a, b, "field", field, "pointer", pointer));
        }
    }

    private static SectionData data(Blueprint bp) {
        return new SectionData(null, null, bp.cells(), bp.ports(), bp.entities(), bp.blockEntities(), new JsonObject());
    }

    private void contents(SectionData before, SectionData after) {
        pairs("cells", before.cells(), after.cells(), c -> c.part() + "/" + c.pos().key(), this::cell);
        pairs("ports", before.ports(), after.ports(), p -> p.part() + "/" + p.name(), (a, b) -> {
            if (!Objects.equals(a, b)) {
                Port p = a == null ? b : a;
                delta.add(change("port", a, b, "part", p.part(), "pos", p.pos(), "name", p.name()));
            }
        });
        pairs("entities", before.entities(), after.entities(), e -> identity(e, true),
                (a, b) -> attachment("entity", a, b));
        pairs("blockEntities", before.blockEntities(), after.blockEntities(), e -> identity(e, false),
                (a, b) -> attachment("blockEntity", a, b));
    }

    private static String identity(JsonObject value, boolean entity) {
        var part = BlueprintIO.partOf(value);
        if (entity && value.has("name")) return part + "/name/" + value.get("name");
        var pos = value.get("pos");
        if (pos == null || !pos.isJsonObject()) return part + "/" + pos;
        var p = pos.getAsJsonObject();
        var key = new StringJoiner(",", part + "/", "");
        for (String axis : List.of("x", "y", "z")) key.add(p.get(axis).getAsBigDecimal().stripTrailingZeros().toString());
        return key.toString();
    }

    private void traces(JsonObject before, JsonObject after, boolean local) {
        for (String key : keys(before.keySet(), after.keySet())) {
            // An absent table in an older archive contributes no records to an empty section.
            var a = local && !before.has(key) ? new JsonArray() : before.get(key);
            var b = local && !after.has(key) ? new JsonArray() : after.get(key);
            if (same(a, b)) continue;
            var path = "traceData." + key;
            if (!BlueprintIO.SPATIAL_TRACES.contains(key) || a == null || !a.isJsonArray() || b == null || !b.isJsonArray()) {
                metadata(path, "/metadata/traceData/" + token(key), a, b);
                continue;
            }
            var left = a.getAsJsonArray().asList().stream().map(JsonElement::getAsJsonObject).toList();
            var right = b.getAsJsonArray().asList().stream().map(JsonElement::getAsJsonObject).toList();
            pairs(path, left, right, row -> identity(row, true) + "/" + row.get("slot"), (x, y) -> {
                if (same(x, y)) return;
                var r = x == null ? y : x;
                delta.add(change("source", x, y, "field", path, "part", BlueprintIO.partOf(r), "pos", r.get("pos"),
                        "slot", r.get("slot"), "name", r.get("name")));
            });
        }
    }

    // Repeated anonymous entities at one position are separate objects, not a last-writer map.
    private record Row(String key, int occurrence) {}
    private static <T> LinkedHashMap<Row,T> indexed(List<T> values, Function<T,String> key) {
        var occurrences = new HashMap<String,Integer>();
        var rows = new LinkedHashMap<Row,T>();
        for (var value : values) {
            var name = key.apply(value);
            rows.put(new Row(name, occurrences.merge(name, 1, Integer::sum)), value);
        }
        return rows;
    }

    private <T> void pairs(String field, List<T> before, List<T> after,
                           Function<T,String> key, BiConsumer<T,T> compare) {
        var a = indexed(before, key);
        var b = indexed(after, key);
        a.forEach((id, value) -> compare.accept(value, b.get(id)));
        b.forEach((id, value) -> { if (!a.containsKey(id)) compare.accept(null, value); });
        if (provenance && a.keySet().equals(b.keySet()) && !List.copyOf(a.keySet()).equals(List.copyOf(b.keySet())))
            delta.add(change("order", a.keySet(), b.keySet(), "field", field));
    }

    private static Set<String> keys(Set<String> a, Set<String> b) {
        var keys = new TreeSet<>(a);
        keys.addAll(b);
        return keys;
    }

    private static JsonObject change(String kind, Object before, Object after, Object... where) {
        var row = obj("kind", kind, "change", before == null ? "added" : after == null ? "removed" : "modified",
                "before", before, "after", after);
        obj(where).entrySet().forEach(e -> row.add(e.getKey(), e.getValue()));
        return row;
    }

    private static String intent(Cell cell) {
        if (cell == null) return "undefined";
        return switch (cell.block()) {
            case Blueprint.AIR -> "clear";
            case Blueprint.RESERVED -> "reserve";
            default -> "block";
        };
    }

    private void cell(Cell a, Cell b) {
        if (Objects.equals(a, b)) return;
        Cell c = a == null ? b : a;
        if (a == null || b == null || !a.block().equals(b.block())) {
            delta.add(change("cell", a, b, "cell", c.part() + "/" + c.pos().key(), "part", c.part(), "pos", c.pos(),
                    "beforeIntent", intent(a), "afterIntent", intent(b)));
            return;
        }
        if (!Objects.equals(a.owner(), b.owner()))
            delta.add(change("owner", a.owner(), b.owner(), "part", c.part(), "pos", c.pos()));
        for (String key : keys(a.state().keySet(), b.state().keySet())) {
            if (Objects.equals(a.state().get(key), b.state().get(key))) continue;
            var source = a.sources().get(key);
            delta.add(change("state", a.state().get(key), b.state().get(key), "part", c.part(), "pos", c.pos(),
                    "block", c.block(), "property", key, "sourcePath", source == null ? null : source.path()));
        }
        if (provenance) for (String key : keys(a.sources().keySet(), b.sources().keySet())) {
            var left = a.sources().get(key);
            var right = b.sources().get(key);
            if (!Objects.equals(left, right))
                delta.add(change("source", left, right, "part", c.part(), "pos", c.pos(), "property", key));
        }
    }

    // JSON numbers in opaque NBT and provenance may exceed a double's integer precision.
    private static boolean same(JsonElement a, JsonElement b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.isJsonObject() && b.isJsonObject()) {
            var left = a.getAsJsonObject();
            var right = b.getAsJsonObject();
            if (left.size() != right.size()) return false;
            for (var e : left.entrySet()) if (!same(e.getValue(), right.get(e.getKey()))) return false;
            return true;
        }
        if (a.isJsonArray() && b.isJsonArray()) {
            var left = a.getAsJsonArray();
            var right = b.getAsJsonArray();
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); i++) if (!same(left.get(i), right.get(i))) return false;
            return true;
        }
        if (a.isJsonPrimitive() && b.isJsonPrimitive() && a.getAsJsonPrimitive().isNumber()
                && b.getAsJsonPrimitive().isNumber()) return a.getAsBigDecimal().compareTo(b.getAsBigDecimal()) == 0;
        return a.equals(b);
    }

    private static JsonObject without(JsonObject value, String... fields) {
        var result = new JsonObject();
        value.entrySet().forEach(e -> result.add(e.getKey(), e.getValue()));
        for (var field : fields) result.remove(field);
        return result;
    }

    private void attachment(String kind, JsonObject a, JsonObject b) {
        if (same(a, b)) return;
        var holder = a == null ? b : a;
        Object[] where = {"part", BlueprintIO.partOf(holder), "pos", holder.get("pos"), "owner", holder.get("owner"),
                "name", holder.get("name"), "id", holder.get("id")};
        if (a == null || b == null) {
            delta.add(change(kind, a, b, where));
            return;
        }
        var left = without(a, "inventory");
        var right = without(b, "inventory");
        if (!provenance) {
            left = without(left, "source", "sources", "slotSources");
            right = without(right, "source", "sources", "slotSources");
        }
        if (!same(left, right)) delta.add(change(kind, left, right, where));
        var old = a.get("inventory");
        var next = b.get("inventory");
        if (same(old, next)) return;
        var from = stacks(old);
        var to = stacks(next);
        // Only infer a slot move within one persistent holder and an unambiguous slot table.
        if (from == null || to == null || !same(a.get("owner"), b.get("owner")) || !same(a.get("id"), b.get("id"))
                || (from.isEmpty() && to.isEmpty())) {
            delta.add(change("inventory", old, next, where));
            return;
        }
        if (provenance && from.keySet().equals(to.keySet()) && !List.copyOf(from.keySet()).equals(List.copyOf(to.keySet()))
                && from.entrySet().stream().allMatch(e -> same(e.getValue(), to.get(e.getKey()))))
            delta.add(change("order", from.keySet(), to.keySet(), "field", "inventory", "part", BlueprintIO.partOf(holder),
                    "pos", holder.get("pos"), "name", holder.get("name")));
        // Match untouched slots first so a second identical stack cannot steal their identity.
        for (int i : List.copyOf(from.keySet())) if (to.containsKey(i) && same(payload(from.get(i)), payload(to.get(i)))) {
            var prior = from.remove(i);
            var later = to.remove(i);
            if (provenance && !same(prior, later)) slot(prior, later, where);
        }
        for (int i : List.copyOf(from.keySet())) {
            var stack = payload(from.get(i));
            for (int j : List.copyOf(to.keySet())) if (same(stack, payload(to.get(j)))) {
                slot(from.remove(i), to.remove(j), where);
                break;
            }
        }
        from.forEach((i, stack) -> slot(stack, to.remove(i), where));
        to.values().forEach(stack -> slot(null, stack, where));
    }

    private static Map<Integer,JsonObject> stacks(JsonElement inventory) {
        var result = new LinkedHashMap<Integer,JsonObject>();
        if (inventory == null) return result;
        if (!inventory.isJsonArray()) return null;
        for (var e : inventory.getAsJsonArray()) {
            if (!e.isJsonObject() || !e.getAsJsonObject().has("slot")) return null;
            var stack = e.getAsJsonObject();
            if (result.put(stack.get("slot").getAsInt(), stack) != null) return null;
        }
        return result;
    }

    private static JsonObject payload(JsonObject stack) {
        return without(stack, "slot", "source", "sources");
    }

    private void slot(JsonObject a, JsonObject b, Object[] where) {
        var row = change("slot", a, b, where);
        if (a != null) row.add("fromSlot", a.get("slot"));
        if (b != null) row.add("toSlot", b.get("slot"));
        if (a != null && b != null && !same(a.get("slot"), b.get("slot"))) row.addProperty("change", "moved");
        delta.add(row);
    }
}
