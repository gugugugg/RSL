package dev.rsl.route;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.rsl.route.Circuit.*;

/** Faults here are physical edits to materialized traces, independent of A* search. */
final class RouteChecks {
    private final List<String> rows = new ArrayList<>();

    static void run(Path root) throws IOException {
        RouteChecks checks = new RouteChecks();
        checks.rows.add("case,nets,expected,observed,work_limit,used,routed,attempts,ripups,detail");
        checks.exercise();
        Files.write(root.resolve("checks.csv"), checks.rows);
    }

    private Result check(Job job, long limit, Outcome expected) {
        Result result = new Router(job, new Budget(limit, 0), Set.of()).solve();
        if (result.outcome() != expected) throw new IllegalStateException(job.name() + " " + result);
        if (expected == Outcome.STATIC_OK) PhysicalCheck.inspect(job, result.materialize(job));
        rows.add(job.name() + "," + job.nets().size() + "," + expected + "," + result.outcome() + "," + limit
                + "," + result.budget().used + "," + result.traces().size() + "," + result.budget().attempts
                + "," + result.budget().ripups + "," + result.detail().replace(',', ' '));
        return result;
    }

    private void reject(Job job, List<Block> blocks, String fault, String expected) {
        try {
            PhysicalCheck.inspect(job, blocks);
        } catch (IllegalArgumentException e) {
            String code = e.getMessage().split(" ")[0];
            if (!code.equals(expected)) throw e;
            rows.add(fault + "," + job.nets().size() + "," + expected + "," + code + ",,,,,," + e.getMessage().replace(',', ' '));
            return;
        }
        throw new IllegalStateException("invalid layout was accepted: " + fault);
    }

    private static List<Block> altered(List<Block> base, Pos old, Block replacement) {
        List<Block> blocks = new ArrayList<>(base);
        if (old != null) blocks.removeIf(b -> b.pos().equals(old));
        if (replacement != null) blocks.add(replacement);
        return blocks;
    }

    private void exercise() {
        Job crossing = Scenarios.weave(2);
        Result exhausted = check(crossing, 10, Outcome.BUDGET_EXHAUSTED);
        if (!exhausted.traces().isEmpty() || exhausted.budget().used != 10) throw new IllegalStateException("budget reset");
        check(Scenarios.cut(), 50_000, Outcome.SEARCH_STALLED);
        check(Scenarios.impossibleTiming(), 50_000, Outcome.NO_SOLUTION);
        Result pinch = check(Scenarios.pinch(), 50_000, Outcome.STATIC_OK);
        if (pinch.budget().ripups == 0 || pinch.budget().fallbacks == 0) throw new IllegalStateException("pinch avoided");
        Result moved = check(Scenarios.movable(), 50_000, Outcome.STATIC_OK);
        if (moved.budget().placements < 2 || moved.traces().getFirst().sink().z() != 6) {
            throw new IllegalStateException("placement fallback was not exercised");
        }

        List<Block> original = check(crossing, 50_000, Outcome.STATIC_OK).materialize(crossing);
        Block rep = original.stream().filter(b -> b.kind() == Kind.repeater).findFirst().orElseThrow();
        Pos pos = rep.pos();
        reject(crossing, altered(original, new Pos(0, 1, 10), null), "missing_fixed", "FIXED");
        reject(crossing, altered(original, new Pos(4, 0, 10), null), "missing_floor", "SUPPORT");
        reject(crossing, altered(original, null, Block.stone(new Pos(4, 2, 10), "wall", false)), "ceiling", "HEADROOM");
        reject(crossing, altered(original, new Pos(4, 1, 10), null), "break", "OPEN");
        List<Block> shorted = altered(original, null, Block.stone(new Pos(4, 0, 11), "other", false));
        shorted.add(Block.dust(new Pos(4, 1, 11), "other", false));
        reject(crossing, shorted, "neighbor", "SHORT");
        reject(crossing, altered(original, pos, Block.dust(pos, rep.net(), false)), "unpowered_tail", "POWER");
        reject(crossing, altered(original, pos, new Block(pos, rep.kind(), rep.facing().opposite(), 1, rep.net(), false)),
                "backwards", "FACING");
        reject(crossing, altered(original, pos, new Block(pos, rep.kind(), rep.facing(), 2, rep.net(), false)),
                "late", "LATENCY_4");
        List<Net> narrow = crossing.nets().stream().map(n -> new Net(n.id(), n.drive(), n.fixedDust(), n.sinks(),
                n.earliestGt(), n.latestGt(), 1)).toList();
        reject(new Job("pulse", crossing.box(), narrow, Set.of(), Set.of()), original, "short_pulse", "PULSE");
        Job array = Scenarios.weave(16);
        List<Block> complete = check(array, 50_000, Outcome.STATIC_OK).materialize(array);
        reject(array, altered(complete, null, Block.stone(new Pos(6, 0, 13), "wall", false)), "machine_sweep", "SWEEP");
    }
}
