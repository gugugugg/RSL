package dev.rsl.route;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** A bounded placement problem with directed, point-to-point Boolean nets. */
final class Circuit {
    enum Dir {
        EAST(1, 0), SOUTH(0, 1), WEST(-1, 0), NORTH(0, -1);
        final int dx, dz;
        Dir(int dx, int dz) { this.dx = dx; this.dz = dz; }
        Dir opposite() { return DIRECTIONS[(ordinal() + 2) % 4]; }
    }

    static final Dir[] DIRECTIONS = Dir.values();

    record Pos(int x, int y, int z) {
        Pos step(Dir d, int dy) { return new Pos(x + d.dx, y + dy, z + d.dz); }
        Pos below() { return new Pos(x, y - 1, z); }
        Pos above() { return new Pos(x, y + 1, z); }
        int horizontal(Pos p) { return Math.abs(x - p.x) + Math.abs(z - p.z); }
        String tsv() { return x + "\t" + y + "\t" + z; }
    }

    enum Kind { stone, redstone_wire, repeater }

    /** For repeaters only, facing is Minecraft's FACING property, pointing to the input. */
    record Block(Pos pos, Kind kind, Dir facing, int delay, String net, boolean fixed) {
        static Block stone(Pos p, String net, boolean fixed) {
            return new Block(p, Kind.stone, null, 0, net, fixed);
        }
        static Block dust(Pos p, String net, boolean fixed) {
            return new Block(p, Kind.redstone_wire, null, 0, net, fixed);
        }
    }

    record Box(int xMax, int yMax, int zMax) {
        boolean contains(Pos p) {
            return p.x >= 0 && p.x <= xMax && p.y >= 0 && p.y <= yMax && p.z >= 0 && p.z <= zMax;
        }
        int stride() { return xMax + 1; }
        int plane() { return stride() * (zMax + 1); }
        int cells() { return plane() * (yMax + 1); }
        int index(Pos p) { return p.y * plane() + p.z * stride() + p.x; }
    }

    record Net(String id, Pos drive, List<Pos> fixedDust, List<Pos> sinks,
               int earliestGt, int latestGt, int pulseGt) {
        Pos input() { return fixedDust.getFirst(); }
        int lowerGt(Pos sink) { return 2 * restorers(input().horizontal(sink), 15); }
    }

    /** At power s, at most s-1 further dust steps remain. A repeater plus 15 dust adds 16 steps. */
    static int restorers(int distance, int power) {
        return Math.max(0, Math.ceilDiv(distance - (power - 1), 16));
    }

    record Job(String name, Box box, List<Net> nets, Set<Pos> stone, Set<Pos> sweep) {
        List<Block> immutable() {
            List<Block> fixed = new ArrayList<>();
            for (Pos p : stone) fixed.add(Block.stone(p, "OBSTACLE", true));
            for (Net net : nets) {
                for (Pos p : net.fixedDust) {
                    fixed.add(Block.stone(p.below(), net.id, true));
                    fixed.add(Block.dust(p, net.id, true));
                }
            }
            return fixed;
        }
    }

    record Trace(Net net, Pos sink, List<Block> components) {
        /** Counterfactual check on this path, replacing one repeater with a dust cell. */
        String repeaterReason(int index,int incoming,int minimumPower) {
            int stop=index+1;
            while(stop<components.size() && components.get(stop).kind()==Kind.redstone_wire)stop++;
            int without=Math.max(0,incoming-(stop-index));
            int required=stop==components.size()?minimumPower:1;
            int bypass=delayGt()-2*components.get(index).delay();
            boolean restore=without<required,delay=bypass<net.earliestGt();
            String cause=restore && delay?"restore strength and satisfy arrival window":
                    restore?"restore strength":delay?"satisfy arrival window":"selected timed route";
            return cause+" (dust bypass power "+without+"/"+required+", arrival "+bypass+"gt, earliest "+net.earliestGt()+"gt)";
        }
        int delayGt() {
            int gt = 0;
            for (Block b : components) gt += 2 * b.delay;
            return gt;
        }
        void emit(List<Block> blocks) {
            for (Block b : components) {
                blocks.add(Block.stone(b.pos.below(), net.id, b.fixed));
                blocks.add(b);
            }
        }
    }

    enum Outcome { STATIC_OK, BUDGET_EXHAUSTED, SEARCH_STALLED, NO_SOLUTION }

    record Result(Outcome outcome, String detail, List<Trace> traces, Budget budget) {
        List<Block> materialize(Job job) {
            List<Block> blocks = new ArrayList<>();
            for (Pos p : job.stone) blocks.add(Block.stone(p, "OBSTACLE", true));
            for (Trace t : traces) t.emit(blocks);
            return blocks;
        }
    }

    static final class Exhausted extends RuntimeException {
        Exhausted(String reason) { super(reason); }
    }

    /** Work counts are shared by placement, all route attempts and feedback. */
    static final class Budget {
        final long limit;
        private final WorkBudget shared;
        long used, expansions, placements, attempts, ripups, fallbacks, sampledHeap;

        Budget(long limit, long spent) {
            this.limit = limit;
            this.used = spent;
            this.shared = null;
            sample();
        }
        Budget(WorkBudget shared) {
            this.shared = shared;
            this.limit = shared.limit();
            this.used = shared.used();
            sample();
        }
        void spend(String action) { spend(WorkBudget.Kind.PLACEMENT,action); }
        void spend(WorkBudget.Kind kind,String action) {
            if (shared != null) {
                shared.spend(kind, action);
                used = shared.used();
                return;
            }
            if (used >= limit) throw new Exhausted(action);
            used++;
            if ((used & 1023) == 0) sample();
        }
        void sample() {
            Runtime r = Runtime.getRuntime();
            sampledHeap = Math.max(sampledHeap, r.totalMemory() - r.freeMemory());
        }
    }
}
