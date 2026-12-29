import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;

import java.nio.file.Path;
import java.util.*;

/** Compare real Bank artifacts. Only the in-memory catalog and selected experiment inputs vary. */
public class ScopedUses {
    private final Blueprint bank;
    private final Scenario plan;
    private final TargetProfile original;
    private final JsonObject catalog;
    private final JsonObject reports = new JsonObject();

    private ScopedUses(Path work) throws Exception {
        var sdk = work.resolve("sdk");
        bank = BlueprintIO.read(sdk.resolve("candidate.rsbp"));
        plan = Json.read(sdk.resolve("scenario.json"), Scenario.class);
        plan.requireCompatible(bank);
        original = TargetProfile.read(sdk.resolve("profile.json"));
        catalog = Json.read(sdk.resolve("profile.json")).getAsJsonObject("catalog");
    }

    private void check(String name, TargetProfile changed, Scenario scenario, int unused, String... expected) {
        var result = ProfileComparison.compare(original, changed, bank, scenario);
        var conflicts = new TreeSet<String>();
        for (var diff : result.getAsJsonArray("usedChanges")) {
            var change = diff.getAsJsonObject();
            if (!change.has("firstUse")) throw new AssertionError(name + " lacks firstUse");
            conflicts.add(change.get("kind").getAsString() + " " + change.get("id").getAsString());
        }
        String status = expected.length == 0 ? "COMPATIBLE" : "RECOMPILE_REQUIRED";
        if (!conflicts.equals(Set.of(expected)) || !result.get("status").getAsString().equals(status)
                || result.getAsJsonArray("unusedChanges").size() != unused)
            throw new AssertionError(name + " " + result);
        reports.add(name, result);
        System.out.println(name + " " + status + " " + conflicts + " unused=" + unused);
    }

    private Scenario withPlayer(JsonObject player) {
        var copy = Json.GSON.toJsonTree(plan).getAsJsonObject();
        copy.getAsJsonObject("conditions").add("player.Flint", player);
        return Json.GSON.fromJson(copy, Scenario.class);
    }

    private static void remove(JsonArray values, String id) {
        if (!values.remove(new JsonPrimitive(id))) throw new AssertionError(id);
    }

    private void verify(Path work, Path evidence) throws Exception {
        check("same", original, plan, 0);
        for (String kind : List.of("stone", "oak_log"))
            check(kind + "-tag", TargetProfile.read(work.resolve(kind + "_tag.json")), plan, 1);
        var variants = work.resolve("variants");
        check("used", TargetProfile.read(variants.resolve("used.json")), plan, 0, "block minecraft:repeater");
        check("unused", TargetProfile.read(variants.resolve("unused.json")), plan, 1);
        check("both", TargetProfile.read(variants.resolve("both.json")), plan, 1, "block minecraft:repeater");

        // Three entries can share a name while belonging to different registries.
        var altered = catalog.deepCopy();
        var stone = altered.getAsJsonObject("items").getAsJsonObject("minecraft:stone");
        stone.addProperty("maxStackSize", 32);
        stone.getAsJsonObject("components").addProperty("minecraft:max_stack_size", 32);
        var tags = altered.getAsJsonObject("tags");
        remove(tags.getAsJsonObject("minecraft:block").getAsJsonArray("minecraft:mineable/pickaxe"), "minecraft:stone");
        tags.getAsJsonObject("minecraft:item").add("minecraft:mineable/pickaxe", Json.GSON.toJsonTree(List.of("minecraft:stone")));
        remove(altered.getAsJsonObject("registries").getAsJsonArray("minecraft:block_sound_set"), "minecraft:stone");
        var mixed = TargetProfile.write(work.resolve("mixed.json"), Json.GSON.fromJson(altered, TargetProfile.Catalog.class));
        check("bank-only", mixed, plan, 4);
        var flint = Json.read(evidence.resolve("05/world/inputs/conflict/scenario.json"))
                .getAsJsonObject("conditions").getAsJsonObject("player.Flint");
        check("stone-in-inventory", mixed, withPlayer(flint), 3, "item minecraft:stone");
        var pickaxe = Json.obj("slot", 4, "count", 1, "id", "minecraft:iron_pickaxe");
        flint.getAsJsonArray("inventory").add(pickaxe);
        check("pickaxe-in-inventory", mixed, withPlayer(flint), 2,
                "item minecraft:stone", "tag minecraft:block minecraft:mineable/pickaxe");
        pickaxe.add("components", Json.obj("minecraft:tool", Json.obj("rules", List.of())));
        check("tool-overridden", mixed, withPlayer(flint), 3, "item minecraft:stone");

        var removed = catalog.deepCopy();
        var registries = removed.getAsJsonObject("registries");
        for (String reg : List.of("minecraft:block", "minecraft:item", "minecraft:block_sound_set"))
            remove(registries.getAsJsonArray(reg), "minecraft:stone");
        remove(registries.getAsJsonArray("minecraft:entity_type"), "minecraft:slime");
        var rows = TargetProfile.write(work.resolve("rows.json"), Json.GSON.fromJson(removed, TargetProfile.Catalog.class));
        check("registry-block", rows, plan, 3, "registry minecraft:block minecraft:stone");
        check("registry-block-item", rows, withPlayer(flint), 2,
                "registry minecraft:block minecraft:stone", "registry minecraft:item minecraft:stone");
        var entity = Json.read(evidence.resolve("05/testbenches/Entity/scenario.json"))
                .getAsJsonArray("trials").get(0).getAsJsonObject().getAsJsonArray("actions");
        var withEntity = Json.GSON.toJsonTree(plan).getAsJsonObject();
        withEntity.getAsJsonArray("trials").get(0).getAsJsonObject().getAsJsonArray("actions").addAll(entity);
        check("registry-entity", rows, Json.GSON.fromJson(withEntity, Scenario.class), 2,
                "registry minecraft:block minecraft:stone", "registry minecraft:entity_type minecraft:slime");
        Json.write(work.resolve("results.json"), reports);
    }

    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        new ScopedUses(work).verify(work, Path.of(args[1]));
    }
}
