package dev.rsl.build;

import com.google.gson.JsonObject;
import dev.rsl.profile.TargetProfile;

import java.util.*;
import java.util.function.Predicate;

/** The same stock balance is consumed across all parts, temporary work and initial loading. */
public final class Materials {
    public record Item(String id, JsonObject components) {
        public Item {
            if (components != null && components.isEmpty()) components = null;
        }
    }
    public record Line(String part, BuildPlan.Kind use, String id, JsonObject components) {
        public Line(String part, BuildPlan.Kind use,String id) { this(part,use,id,null); }
    }
    public record Quantity(Line line, int needed, int inStock, int shortage) {}
    public record Recipe(int yield, Map<String,Integer> ingredients) {}
    public record Batch(String item, int needed, int usedSpare, int batches, int perBatch, int produced,
                        Map<String,Integer> ingredients, Map<String,Integer> returns) {}
    public record Raw(Map<String,Integer> required, Map<String,Integer> spare, Map<String,Integer> returns,
                      List<Batch> batches) {}
    private final Map<Line,Integer> demand = new LinkedHashMap<>();

    public void require(BuildPlan.Step step, int count) {
        if (count <= 0) return;
        if (step.kind()==BuildPlan.Kind.ENTITY && "minecraft:item".equals(step.block())
                && step.data().has("nbt") && step.data().getAsJsonObject("nbt").has("Item")) {
            var dropped=step.data().getAsJsonObject("nbt").getAsJsonObject("Item");
            var item=new Item(dropped.get("id").getAsString(),dropped.getAsJsonObject("components"));
            demand.merge(new Line(step.part(),step.kind(),item.id(),item.components()),
                    dropped.has("count")?dropped.get("count").getAsInt():1,Math::addExact);
            return;
        }
        var components = step.kind() == BuildPlan.Kind.SLOT ? step.data().getAsJsonObject("components") : null;
        if (components!=null && components.isEmpty()) components=null;
        var line = new Line(step.part(), step.kind(), step.item() == null ? step.block() : step.item(),components);
        demand.merge(line, count, Math::addExact);
        if (step.kind()==BuildPlan.Kind.ENTITY && step.data().has("inventory")) {
            for (var entry:step.data().getAsJsonArray("inventory")) {
                var row=entry.getAsJsonObject();
                var stack=new Item(row.get("id").getAsString(),row.getAsJsonObject("components"));
                demand.merge(new Line(step.part(),BuildPlan.Kind.SLOT,stack.id(),stack.components()),
                        row.get("count").getAsInt(),Math::addExact);
            }
        }
    }

    public List<Quantity> allocate(Map<String,Integer> available) {
        var stock = new HashMap<Item,Integer>();
        available.forEach((id,n) -> stock.put(new Item(id,null),n));
        return allocate(stock,Map.of(),p -> false);
    }

    public List<Quantity> allocate(Map<Item,Integer> available, Map<Item,Integer> shared, Predicate<String> canWithdraw) {
        var balance = new HashMap<>(available);
        var supply = new HashMap<>(shared);
        var lines = new ArrayList<Quantity>();
        demand.forEach((key, n) -> {
            var item = new Item(key.id,key.components);
            int covered = Math.min(n, balance.getOrDefault(item, 0));
            balance.merge(item, -covered, Integer::sum);
            if (canWithdraw.test(key.part)) {
                int take = Math.min(n-covered,supply.getOrDefault(item,0));
                supply.merge(item,-take,Integer::sum);
                covered += take;
            }
            lines.add(new Quantity(key, n, covered, n - covered));
        });
        return List.copyOf(lines);
    }

    public static Raw expand(List<Quantity> quantities, Map<String,Recipe> selected, TargetProfile profile) {
        var raw = new Raw(new TreeMap<>(), new TreeMap<>(), new TreeMap<>(),new ArrayList<>());
        for (var q : quantities) expand(q.line.id, q.shortage, selected, profile, new LinkedHashSet<>(), raw);
        raw.spare.values().removeIf(n -> n == 0);
        return raw;
    }

    private static void expand(String id, int count, Map<String,Recipe> selected, TargetProfile profile,
                               Set<String> path, Raw result) {
        if (count == 0) return;
        if (!path.add(id)) throw new IllegalArgumentException("Recipe cycle " + path + " -> " + id);
        var recipe = selected.get(id);
        if (recipe == null) result.required.merge(id, count, Math::addExact);
        else {
            if (recipe.yield <= 0 || recipe.ingredients.isEmpty()) throw new IllegalArgumentException("Invalid recipe " + id);
            int left = result.spare.getOrDefault(id, 0);
            int batches = Math.ceilDiv(Math.max(0, count - left), recipe.yield);
            int produced = Math.multiplyExact(batches, recipe.yield);
            result.spare.put(id, Math.addExact(left, produced) - count);
            var ingredients = new TreeMap<String,Integer>();
            var returns = new TreeMap<String,Integer>();
            recipe.ingredients.forEach((ingredient, units) -> {
                if (units <= 0) throw new IllegalArgumentException("Invalid quantity " + ingredient);
                int n = Math.multiplyExact(units, batches);
                ingredients.put(ingredient,n);
                var info = profile.itemInfo(ingredient);
                if (n > 0 && info.remainder() != null) {
                    int returned=Math.multiplyExact(n, info.remainderCount());
                    result.returns.merge(info.remainder(),returned,Math::addExact);
                    returns.merge(info.remainder(),returned,Math::addExact);
                }
                expand(ingredient, n, selected, profile, path, result);
            });
            result.batches.add(new Batch(id,count,Math.min(left,count),batches,recipe.yield,produced,ingredients,returns));
        }
        path.remove(id);
    }
}
