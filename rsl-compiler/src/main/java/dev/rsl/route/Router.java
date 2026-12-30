package dev.rsl.route;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import static dev.rsl.route.Circuit.*;

/** Weighted 3-D A* on dust steps and two-cell, horizontal repeater templates. */
final class Router {
    /** External placement state for one branch of a shared tree. Directions describe signal travel. */
    record Channel(java.util.function.Predicate<Pos> open, java.util.function.ToIntFunction<Pos> congestion,
                   java.util.function.ToLongFunction<Pos> guidance,
                   Dir launch, Dir approach, int startPower, int minimumPower, boolean threshold,
                   java.util.function.Consumer<Pos> clipped) {}
    private final Channel channel;
    private final Job job;
    private final Box box;
    private final Budget budget;
    private final int[] cells;
    private final Pos[] sink;
    private final Map<Integer, Trace> connected = new LinkedHashMap<>();
    private final Set<Integer> conflicts = new HashSet<>();
    private final BitSet congestion = new BitSet();
    private final Set<Pos> interference;

    Router(Job job, Budget budget, Set<Pos> interference) {
        this(job, budget, interference, null);
    }

    private Router(Job job, Budget budget, Set<Pos> interference, Channel channel) {
        this.job = job;
        this.box = job.box();
        this.budget = budget;
        this.channel = channel;
        this.cells = channel == null ? new int[box.cells()] : null;
        this.sink = new Pos[job.nets().size() + 1];
        this.interference = interference;
        job.stone().forEach(p -> cells[box.index(p)] = -1);
        job.sweep().forEach(p -> cells[box.index(p)] = -1);
    }

    static Trace branch(Net net, Box bounds, Budget budget, Channel channel) {
        Router router = new Router(new Job("branch", bounds, List.of(net), Set.of(), Set.of()), budget, Set.of(), channel);
        router.sink[1] = net.sinks().getFirst();
        Trace trace = router.search(1, true);
        if (trace != null) return trace;
        budget.spend(WorkBudget.Kind.WIDEN,"widen " + net.id());
        budget.fallbacks++;
        return router.search(1, false);
    }

    Result solve() { return solve(List.of()); }

    /** Previously routed, unaffected nets are frozen during a local repair. */
    Result solve(List<Trace> frozen) {
        try {
            List<Integer> order = new ArrayList<>();
            for (int id = 1; id < sink.length; id++) {
                Net n = net(id);
                if (n.earliestGt() > n.latestGt() || n.sinks().stream().allMatch(p -> n.lowerGt(p) > n.latestGt())) {
                    return end(Outcome.NO_SOLUTION, n.id() + " delay window " + n.earliestGt() + ".." + n.latestGt()
                            + "gt conflicts with minimum " + n.sinks().stream().mapToInt(n::lowerGt).min().orElseThrow() + "gt");
                }
                for (Pos p : n.fixedDust()) {
                    budget.spend("lock " + n.id());
                    if (!free(p, id)) return end(Outcome.NO_SOLUTION, n.id() + " fixed dust conflict at " + p);
                    cells[box.index(p)] = id;
                }
                order.add(id);
            }
            for (Trace trace : frozen) {
                int id = job.nets().indexOf(trace.net()) + 1;
                sink[id] = trace.sink();
                commit(id, trace);
                order.remove(Integer.valueOf(id));
            }
            order.sort(Comparator.comparingInt(id -> net(id).sinks().size()));
            for (int id : order) {
                if (!place(id, null)) return end(Outcome.SEARCH_STALLED, "no remaining sink for " + net(id).id());
            }
            order.sort(Comparator.comparingInt(id -> net(id).latestGt() - net(id).lowerGt(sink[id])));
            for (int id : order) {
                Trace result = route(id);
                if (result != null) {
                    commit(id, result);
                    continue;
                }
                // A blocked entrance can hide other conflicts farther down the same channel.
                markChannel(id);
                List<Integer> displaced = new ArrayList<>();
                for (int other : order) {
                    if (conflicts.contains(other) && connected.containsKey(other)) displaced.add(other);
                }
                for (int other : displaced) release(other);
                if (!displaced.isEmpty()) {
                    result = route(id);
                    if (result != null) commit(id, result);
                }
                if (result == null) return end(Outcome.SEARCH_STALLED, "no route for " + net(id).id());
                for (int other : displaced) {
                    Trace restored = route(other);
                    if (restored == null) return end(Outcome.SEARCH_STALLED, "cannot restore " + net(other).id());
                    commit(other, restored);
                }
            }
            return end(Outcome.STATIC_OK, "routed");
        } catch (Exhausted e) {
            return end(Outcome.BUDGET_EXHAUSTED, e.getMessage());
        }
    }

    private Result end(Outcome outcome, String detail) {
        return new Result(outcome, detail, List.copyOf(connected.values()), budget);
    }

    private Net net(int id) { return job.nets().get(id - 1); }

    private void markChannel(int id) {
        Pos from = net(id).input(), to = sink[id];
        if (from.x() != to.x() && from.z() != to.z()) return;
        int dx = Integer.signum(to.x() - from.x()), dz = Integer.signum(to.z() - from.z());
        String action = "scan " + net(id).id();
        for (int n = 1; n < from.horizontal(to); n++) {
            budget.spend(WorkBudget.Kind.BACKTRACK,action);
            Pos p = new Pos(from.x() + dx * n, from.y(), from.z() + dz * n);
            for (int y = Math.max(1, p.y() - 2); y <= Math.min(box.yMax() - 1, p.y() + 2); y++) {
                int owner = cells[box.index(p) + (y - p.y()) * box.plane()];
                if (owner > 0 && owner != id) conflicts.add(owner);
            }
        }
    }

    private boolean place(int id, Pos skip) {
        Net n = net(id);
        List<Pos> options = new ArrayList<>(n.sinks());
        options.sort(Comparator.comparingInt(n.input()::horizontal));
        boolean eligible = skip == null;
        for (Pos p : options) {
            if (!eligible) {
                if (p.equals(skip)) eligible = true;
                continue;
            }
            budget.spend("place " + n.id());
            budget.placements++;
            if (n.lowerGt(p) > n.latestGt() || !free(p, id)) continue;
            if (skip != null) cells[box.index(skip)] = 0;
            sink[id] = p;
            cells[box.index(p)] = id;
            return true;
        }
        return false;
    }

    private void commit(int id, Trace trace) {
        connected.put(id, trace);
        for (Block block : trace.components()) cells[box.index(block.pos())] = id;
    }

    private void release(int id) {
        budget.spend(WorkBudget.Kind.RIPUP,"rip up " + net(id).id());
        budget.ripups++;
        for (Block b : connected.remove(id).components()) {
            if (b.fixed() || b.pos().equals(sink[id])) continue;
            int key = box.index(b.pos());
            cells[key] = 0;
            congestion.set(key);
        }
    }

    // A signal owns support and headroom. At a crossing, signal levels must differ by at least 3.
    private boolean free(Pos p, int id) {
        if (!box.contains(p) || p.y() < 1 || p.y() == box.yMax()) {
            if (channel!=null) channel.clipped().accept(p);
            return false;
        }
        if (channel != null) return channel.open().test(p);
        int center = box.index(p), plane = box.plane();
        for (int dy = -2; dy <= 2; dy++) {
            int i = center + dy * plane;
            if (i < 0 || i >= cells.length) continue;
            int other = cells[i];
            if (other < 0 && Math.abs(dy) <= 1) return false;
            if (other > 0 && other != id) {
                conflicts.add(other);
                return false;
            }
        }
        for (Dir d : DIRECTIONS) {
            int x = p.x() + d.dx, z = p.z() + d.dz;
            if (x < 0 || z < 0 || x > box.xMax() || z > box.zMax()) continue;
            int adjacent = center + d.dx + d.dz * box.stride();
            for (int dy = -1; dy <= 1; dy++) {
                int other = cells[adjacent + dy * plane];
                if (other > 0 && other != id) {
                    conflicts.add(other);
                    return false;
                }
            }
        }
        for (Pos source : interference) {
            if (p.horizontal(source) <= 1 && Math.abs(p.y() - source.y()) <= 1) return false;
        }
        return true;
    }

    private Trace route(int id) {
        conflicts.clear();
        do {
            Trace trace = search(id, true);
            if (trace != null) return trace;
            budget.spend(WorkBudget.Kind.WIDEN,"widen " + net(id).id());
            budget.fallbacks++;
            trace = search(id, false);
            if (trace != null) return trace;
        } while (place(id, sink[id]));
        return null;
    }

    private static final class Node {
        final Node parent;
        final Pos p;
        final Dir dir;
        final int power, rt, delay, cost, serial;
        final long score;
        final int minX, maxX, minZ, maxZ;

        Node(Channel channel, Node parent, Pos p, Dir dir, int power, int rt, int delay, int cost, Pos goal, int serial) {
            this.parent = parent;
            this.p = p;
            this.dir = dir;
            this.power = power;
            this.rt = rt;
            this.delay = delay;
            this.cost = cost;
            this.serial = serial;
            minX = parent == null ? p.x() : Math.min(parent.minX, p.x());
            maxX = parent == null ? p.x() : Math.max(parent.maxX, p.x());
            minZ = parent == null ? p.z() : Math.min(parent.minZ, p.z());
            maxZ = parent == null ? p.z() : Math.max(parent.maxZ, p.z());
            int distance = p.horizontal(goal);
            long hint=channel==null || channel.guidance()==null ? 0 : channel.guidance().applyAsLong(p);
            score = hint + cost + 110L * distance + 4L * Math.abs(p.y() - goal.y()) + 40L * restorers(distance, power);
        }

        // The parent is the sole intentional contact. Skip older prefixes outside the contact box.
        boolean touchesTrail(Pos next) {
            for (Node q = parent; q != null; q = q.parent) {
                if (next.x() < q.minX - 1 || next.x() > q.maxX + 1
                        || next.z() < q.minZ - 1 || next.z() > q.maxZ + 1) return false;
                int h = next.horizontal(q.p);
                if (h == 0 || h == 1 && Math.abs(next.y() - q.p.y()) <= 1) return true;
            }
            return false;
        }

        // Contact and self-intersection depend on the occupied prefix, independent of repeater settings.
        boolean sameTrail(Node other) {
            Node a=this,b=other;
            while(a!=b) {
                if(a==null || b==null || !a.p.equals(b.p))return false;
                a=a.parent;
                b=b.parent;
            }
            return true;
        }

        Trace trace(Net net) {
            List<Block> blocks = new ArrayList<>();
            for (Node q = this; q != null; q = q.parent) {
                boolean fixed = net.fixedDust().contains(q.p);
                if (q.delay == 0) blocks.add(Block.dust(q.p, net.id(), fixed));
                else blocks.add(new Block(q.p, Kind.repeater, q.dir.opposite(), q.delay, net.id(), false));
            }
            Collections.reverse(blocks);
            return new Trace(net, p, List.copyOf(blocks));
        }
    }

    private record State(Pos pos, Dir dir, int power, int rt, int lastSlope, Dir prevDir, int prevDelay) {
        State(Node n) {
            this(n.p, n.dir, n.power, n.rt, n.parent == null ? 0 : n.p.y() - n.parent.p.y(),
                    n.parent == null ? null : n.parent.dir, n.parent == null ? 0 : n.parent.delay);
        }
    }

    private static final int[] LEVELS = {0, 1, -1};

    // A sealed entrance must be returned to the rip-up/placement stage before exploring
    // alternate histories. This is a permissive reachability check, ignoring self-contact.
    private boolean corridor(int id) {
        Pos start=net(id).fixedDust().getLast(),goal=sink[id];
        var seen=new HashSet<Pos>();
        var queue=new ArrayDeque<Pos>();
        queue.add(goal);
        seen.add(goal);
        String action="check corridor " + net(id).id();
        while(!queue.isEmpty()) {
            budget.spend(WorkBudget.Kind.EXPANSION,action);
            budget.expansions++;
            Pos p=queue.removeFirst();
            for(Dir d:DIRECTIONS)for(int dy:LEVELS) {
                if(channel!=null && p.equals(goal) && (d.opposite()!=channel.approach() || dy!=0))continue;
                Pos next=p.step(d,dy);
                if(next.equals(start))return true;
                if(seen.add(next) && free(next,id))queue.addLast(next);
            }
        }
        return false;
    }

    private Trace search(int id,boolean narrow) {
        return search(id,narrow,false);
    }

    private Trace search(int id, boolean narrow,boolean histories) {
        Net net = net(id);
        budget.spend("route " + net.id());
        budget.attempts++;
        Pos goal = sink[id];
        int serial = 0, direct = net.input().horizontal(goal);
        int minimum = channel == null ? 1 : channel.minimumPower();
        Node start = null;
        for (Pos p : net.fixedDust()) {
            Dir dir = null;
            if (start != null) {
                for (Dir d : DIRECTIONS) if (start.p.step(d, 0).equals(p)) dir = d;
            }
            int power = start == null ? (channel == null ? 15 : channel.startPower()) : start.power - 1;
            start = new Node(channel, start, p, dir, power, 0, 0, 0, goal, serial++);
        }
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingLong((Node n) -> n.score)
                .thenComparingInt(n -> n.serial));
        Map<State,Node> visited=new HashMap<>();
        Map<State,List<Node>> paths=histories?new HashMap<>():null;
        boolean differentTrail=false;
        open.add(start);
        String action = "expand " + net.id();
        while (!open.isEmpty()) {
            budget.spend(WorkBudget.Kind.EXPANSION,action);
            budget.expansions++;
            Node here = open.remove();
            State key = new State(here);
            if(histories) {
                var alternatives=paths.computeIfAbsent(key,unused->new ArrayList<>());
                boolean covered=false;
                for(var old:alternatives)if(old.cost<=here.cost && here.sameTrail(old)) {
                    covered=true;
                    break;
                }
                if(covered)continue;
                alternatives.add(here);
            } else {
                var previous=visited.get(key);
                if(previous!=null) {
                    if(!narrow && !differentTrail)differentTrail=!here.sameTrail(previous);
                    if(previous.cost<=here.cost)continue;
                }
                visited.put(key,here);
            }
            if (here.p.equals(goal)) {
                if (channel != null && (here.power < channel.minimumPower() || here.dir != channel.approach()
                        || here.parent == null || here.p.y() != here.parent.p.y())) continue;
                if (2 * here.rt >= net.earliestGt() && 2 * here.rt <= net.latestGt()) return here.trace(net);
                continue;
            }
            for (Dir d : DIRECTIONS) {
                if (here.dir != null && d == here.dir.opposite()) continue;
                boolean launch = channel != null && here.parent == null && channel.launch() != null;
                if (launch && d != channel.launch()) continue;
                int bend = here.dir == null || d == here.dir ? 0 : 8;
                Pos flat = here.p.step(d, 0);
                if (narrow && flat.horizontal(goal) + flat.horizontal(net.input()) > direct + 2) continue;
                boolean convert=launch && channel.threshold();
                if (here.power > 1 && !convert) {
                    for (int dy : LEVELS) {
                        if (launch && dy != 0) continue;
                        Pos p = dy == 0 ? flat : here.p.step(d, dy);
                        if (narrow && channel == null && p.y() > 4 || here.touchesTrail(p) || !free(p, id)) continue;
                        int need = restorers(p.horizontal(goal), here.power - minimum);
                        if (2 * (here.rt + need) > net.latestGt()) continue;
                        int cost = here.cost + 100 + bend + 4 * Math.abs(dy) + penalty(p);
                        open.add(new Node(channel, here, p, d, here.power - 1, here.rt, 0, cost, goal, serial++));
                    }
                }
                boolean canWait=channel==null || (here.rt*2>=net.earliestGt()
                        && here.power-here.p.horizontal(goal)>=minimum);
                if (here.rt * 2 >= net.latestGt() || narrow && here.power > 4 && !convert && canWait || flat.equals(goal)
                        || here.touchesTrail(flat) || !free(flat, id)) continue;
                Pos after = flat.step(d, 0);
                if (!free(after, id)) continue;
                int need = restorers(after.horizontal(goal), 16-minimum);
                int maxDelay = Math.min(4, Math.min(net.pulseGt() / 2, net.latestGt() / 2 - here.rt - need));
                if(convert)maxDelay=Math.min(1,maxDelay);
                for (int delay = 1; delay <= maxDelay; delay++) {
                    int cost = here.cost + 200 + 40 + bend + 12 * (here.power - 1) + penalty(flat) + penalty(after);
                    Node repeater = new Node(channel, here, flat, d, 15, here.rt + delay, delay, cost, goal, serial++);
                    if (repeater.touchesTrail(after)) continue;
                    open.add(new Node(channel, repeater, after, d, 15, here.rt + delay, 0, cost, goal, serial++));
                }
            }
        }
        // The faster state projection is only an ordering heuristic. If distinct prefixes
        // collided, reopen the whole reachable corridor with the history-sensitive key.
        if(differentTrail && corridor(id)) {
            budget.spend(WorkBudget.Kind.BACKTRACK,"reopen path histories " + net.id());
            budget.fallbacks++;
            return search(id,false,true);
        }
        return null;
    }

    private int penalty(Pos p) {
        if (channel != null) return channel.congestion().applyAsInt(p);
        return congestion.get(box.index(p)) ? 2 : 0;
    }
}
