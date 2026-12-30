package dev.rsl.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.rsl.core.Scenario.Action;
import dev.rsl.core.Scenario.Check;
import dev.rsl.core.Scenario.Trial;

import java.util.*;

/** A frozen plan stores latest possible offsets. A run consumes only the part of each
 * state wait up to the first matching post sample, or its inclusive deadline. */
public final class InputPolicy {
    private InputPolicy() {}

    public static final int VERSION = 1;

    public static long maxTicks(Scenario scenario) {
        long total = 0;
        for (var trial : scenario.trials()) total = Math.addExact(total,maxTicks(scenario,trial));
        return total;
    }

    public static long maxTicks(Scenario scenario, Trial trial) {
        var teardown = scenario.conditions().getAsJsonObject("teardown");
        long ticks = (long) trial.warmup() + trial.duration();
        if (teardown != null && teardown.has(trial.id()))
            ticks += teardown.getAsJsonObject(trial.id()).get("duration").getAsInt();
        return ticks;
    }

    /** State predicates use the ordinary frozen expression evaluator with live ports
     * and captured values. Event, spatial and history queries have separate cursors. */
    public static boolean statePredicate(JsonElement element) {
        if (element.isJsonArray()) {
            for (var item : element.getAsJsonArray()) if (!statePredicate(item)) return false;
        } else if (element.isJsonObject()) {
            var node = element.getAsJsonObject();
            if (node.has("op") && node.get("op").isJsonPrimitive() && switch (node.get("op").getAsString()) {
                case "firstRise","firstFall","ordered","held","history","lastChange",
                     "blockAt","stateAt","quantity","entityCount" -> true;
                default -> false;
            }) return false;
            for (var field : node.entrySet()) if (!statePredicate(field.getValue())) return false;
        }
        return true;
    }

    public record Decision(int check, int fromGt, int deadlineGt, String phase, int gt,
                           String outcome, Map<String,Integer> reads) {}

    public static final class Clock extends ValueProgram {
        private final Trial plan;
        private final Blueprint bp;
        private final List<Integer> waits = new ArrayList<>();
        private final List<Decision> decisions = new ArrayList<>();
        private final Map<Integer,List<Action>> actions = new HashMap<>();
        private final List<Action> executed = new ArrayList<>();
        private final Map<String,Integer> reads = new LinkedHashMap<>();
        private Map<String,Integer> levels;
        private ActionValues captures;
        private int saved;

        public Clock(Blueprint bp, Scenario spec, Trial plan) {
            this.bp = bp;
            this.plan = plan;
            var policy = spec.dependencies().getAsJsonObject("inputPolicy");
            if (policy != null) {
                if (policy.get("version").getAsInt() != VERSION)
                    throw new IllegalArgumentException("INPUT_POLICY " + policy.get("version"));
                var trial = policy.getAsJsonObject("trials").getAsJsonObject(plan.id());
                for (var index : trial.getAsJsonArray("stateWaitChecks")) waits.add(index.getAsInt());
            }
            for (var action : plan.actions())
                actions.computeIfAbsent(action.gt(), ignored -> new ArrayList<>()).add(action);
        }

        public boolean hasWaits() { return !waits.isEmpty(); }
        public int duration() { return plan.duration() - saved; }
        public List<Decision> decisions() { return decisions; }

        public List<Action> actionsAt(int gt) {
            var group = actions.get(gt + saved);
            if (group == null) return List.of();
            if (saved != 0) group = group.stream().map(a ->
                    new Action(gt, a.kind(), a.port(), a.data(), a.source())).toList();
            if (hasWaits()) executed.addAll(group);
            return group;
        }

        @Override protected Object observation(JsonObject e, int gt, String phase) {
            if ("slot".equals(e.get("op").getAsString())) {
                int slot = e.get("slot").getAsInt();
                if (captures.gap(slot) != null) throw new ActionValues.Missing(captures.gap(slot));
                return captures.value(slot);
            }
            return Signals.read(bp, e, name -> {
                Integer level = levels.get(name);
                if (level == null || level < 0 || level > 15)
                    throw new ActionValues.Missing(name + " @ post(" + gt + ")");
                reads.put(name, level);
                return level;
            });
        }

        public void post(int gt, Map<String,Integer> sample, ActionValues values) {
            while (decisions.size() < waits.size()) {
                int index = waits.get(decisions.size());
                var check = plan.checks().get(index);
                int start = check.gt() - saved;
                if (gt < start) return;
                int end = start + check.window();
                levels = sample;
                captures = values;
                reads.clear();
                boolean hit = Numbers.bool(evaluate(check.expression(), gt, "post"));
                if (!hit && gt < end) return;
                decisions.add(new Decision(index, start, end, "post", gt,
                        hit ? "MATCH" : "TIMEOUT", new LinkedHashMap<>(reads)));
                saved += end - gt;
            }
        }

        public Trial resolved() {
            if (!hasWaits()) return plan;
            if (decisions.size() != waits.size() || executed.size() != plan.actions().size())
                throw new ActionValues.Missing("反馈执行轨迹不完整 " + plan.id());
            var checks = new ArrayList<Check>();
            int offset = 0, step = 0;
            for (var c : plan.checks()) {
                int index = checks.size();
                checks.add(new Check(c.gt() - offset, c.mode(), c.window(), c.expression(), c.source()));
                if (step < decisions.size() && decisions.get(step).check() == index) {
                    var d = decisions.get(step++);
                    offset += d.deadlineGt() - d.gt();
                }
            }
            return new Trial(plan.id(), plan.warmup(), duration(), List.copyOf(executed), List.copyOf(checks));
        }
    }
}
