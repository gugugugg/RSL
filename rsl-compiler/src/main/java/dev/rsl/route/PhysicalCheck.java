package dev.rsl.route;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.rsl.route.Circuit.*;

/** Rebuild the chain from the placed blocks. No route search nodes or predicted edges are used. */
final class PhysicalCheck {
    record Report(List<Trace> traces, int dust, int repeaters, int stairs, int crossings, int minPower) {}

    private final Box box;
    private final Block[] world;
    private final Budget budget;
    private int dust, repeaters, stairs, crossings;
    private int minPower = 15;

    private PhysicalCheck(Box box, Budget budget) {
        this.box = box;
        this.budget = budget;
        world = new Block[box.cells()];
    }

    static Report inspect(Job job, List<Block> blocks) {
        return inspect(job, blocks, null);
    }

    static Report inspect(Job job, List<Block> blocks, Budget budget) {
        return new PhysicalCheck(job.box(), budget).rebuild(job, blocks);
    }

    private Block at(Pos p) { return box.contains(p) ? world[box.index(p)] : null; }

    private Report rebuild(Job job, List<Block> blocks) {
        for (Block b : blocks) {
            Pos p = b.pos();
            if (!box.contains(p)) throw invalid("OUTSIDE", b);
            if (at(p) != null) throw invalid("DUPLICATE", b);
            if (job.sweep().contains(p)) throw invalid("SWEEP", b);
            world[box.index(p)] = b;
        }
        for (Block b : job.immutable()) {
            if (!b.equals(at(b.pos()))) throw invalid("FIXED", b);
        }
        for (Block b : blocks) {
            if (b.kind() == Kind.stone) continue;
            Pos p = b.pos();
            Block support = at(p.below());
            if (support == null || support.kind() != Kind.stone) throw invalid("SUPPORT", b);
            if (!box.contains(p.above()) || at(p.above()) != null || job.sweep().contains(p.above())) {
                throw invalid("HEADROOM", b);
            }
            if (b.kind() == Kind.redstone_wire) dust++;
            else repeaters++;
            for (int y = p.y() - 3; y >= 1; y--) {
                Block under = world[box.index(p) - (p.y() - y) * box.plane()];
                if (under != null && under.kind() != Kind.stone && !b.net().equals(under.net())) crossings++;
            }
        }
        int reached = 0;
        List<Trace> traces = new ArrayList<>();
        for (Net net : job.nets()) {
            Pos drive = net.drive();
            if (drive.horizontal(net.input()) != 1 || drive.y() != net.input().y() || at(drive) != null) {
                throw new IllegalArgumentException("DRIVE " + net.id());
            }
            for (Dir d : DIRECTIONS) {
                Block neighbor = at(drive.step(d, 0));
                if (neighbor != null && neighbor.kind() != Kind.stone && !neighbor.pos().equals(net.input())) {
                    throw invalid("DRIVE_CONTACT", neighbor);
                }
            }
            Trace rebuilt = walk(net);
            if (budget != null) budget.sample();
            traces.add(rebuilt);
            reached += rebuilt.components().size();
        }
        if (reached != dust + repeaters) throw new IllegalArgumentException("DISCONNECTED " + (dust + repeaters - reached));
        return new Report(List.copyOf(traces), dust, repeaters, stairs, crossings, minPower);
    }

    private Trace walk(Net net) {
        List<Block> chain = new ArrayList<>();
        Set<Pos> seen = new HashSet<>();
        Block prev = null;
        Block curr = at(net.input());
        int power = 15, elapsed = 0;
        while (curr != null) {
            Pos p = curr.pos();
            if (!seen.add(p)) throw invalid("CYCLE", curr);
            if (!curr.net().equals(net.id())) throw invalid("SHORT", curr);
            chain.add(curr);
            Block next = null;
            for (Dir d : DIRECTIONS) {
                for (int dy = -1; dy <= 1; dy++) {
                    Block neighbor = at(p.step(d, dy));
                    if (neighbor == null || neighbor == prev || neighbor.kind() == Kind.stone) continue;
                    if (!net.id().equals(neighbor.net())) throw invalid("SHORT", neighbor);
                    if (next != null) throw invalid("BRANCH", curr);
                    next = neighbor;
                }
            }
            if (curr.kind() == Kind.repeater) {
                if (prev == null || next == null || curr.facing() == null
                        || !prev.pos().equals(p.step(curr.facing(), 0))
                        || !next.pos().equals(p.step(curr.facing().opposite(), 0))) throw invalid("FACING", curr);
                if (curr.delay() < 1 || curr.delay() > 4 || 2 * curr.delay() > net.pulseGt()) {
                    throw invalid("PULSE", curr);
                }
                elapsed += 2 * curr.delay();
                power = 15;
            } else {
                if (prev != null && prev.kind() != Kind.repeater) power--;
                if (power < 1) throw invalid("POWER", curr);
                minPower = Math.min(minPower, power);
            }
            if (prev != null && p.y() != prev.pos().y()) stairs++;
            prev = curr;
            curr = next;
        }
        if (prev == null || !net.sinks().contains(prev.pos())) throw new IllegalArgumentException("OPEN " + net.id());
        if (elapsed < net.earliestGt() || elapsed > net.latestGt()) throw invalid("LATENCY_" + elapsed, prev);
        return new Trace(net, prev.pos(), List.copyOf(chain));
    }

    private static IllegalArgumentException invalid(String reason, Block b) {
        return new IllegalArgumentException(reason + " " + b.net() + " " + b.pos());
    }
}
