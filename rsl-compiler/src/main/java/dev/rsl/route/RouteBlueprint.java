package dev.rsl.route;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.core.Semantics;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.route.Circuit.*;

/** Standard-library Crossbar and the transport between stored physical candidates and the native runner. */
public final class RouteBlueprint {
    private RouteBlueprint() {}

    public static String source(int lanes, int pitch, int margin, int delayGt) {
        StringBuilder code = new StringBuilder("module examples.crossbar\n\nmachine Array" + lanes + " {\n"
                + "    place Crossbar(lanes = " + lanes + ", pitch = " + pitch + ", margin = " + margin
                + ", delay = " + delayGt + "gt) as bus at (0, 0, 0) fixed\n");
        for (String direction : List.of("X", "Z")) {
            for (int i = 0; i < lanes / 2; i++) {
                for (String suffix : List.of("in", "out")) {
                    String name = direction + i + suffix;
                    code.append("    expose bus.").append(name).append(" as ").append(name).append('\n');
                }
            }
        }
        return code.append("}\n").toString();
    }

    public static Blueprint array16(String profileId, WorkBudget budget) {
        String text = source(16, 3, 10, 4);
        int start = text.indexOf("place ");
        Source location = new Source("array16.rsl", 4, 5, start, text.indexOf('\n', start),
                "Array16.bus", "instantiate Crossbar", List.of("Array16", "bus"));
        return array(16, 3, 10, 4, id("design", text), profileId, location, budget);
    }

    public static Blueprint array(int lanes, int pitch, int margin, int delayGt, String designId,
                                  String profileId, Source origin, WorkBudget budget) {
        Job job = Scenarios.weave(lanes, pitch, margin, delayGt);
        Result result = new Router(job, new Budget(budget), Set.of()).solve();
        if (result.outcome() != Outcome.STATIC_OK) throw new IllegalArgumentException(result.outcome() + " " + result.detail());
        List<Block> blocks = result.materialize(job);
        PhysicalCheck.Report report = PhysicalCheck.inspect(job, blocks);
        List<Cell> cells = new ArrayList<>();
        var reasons=repeaterReasons(report.traces());
        for (Block b : blocks) cells.add(cell(b, origin, b.net(),reasons));
        for (Circuit.Pos p : ordered(job.sweep())) {
            Source s = origin(origin, "sweep", "mechanical travel");
            cells.add(new Cell(Blueprint.MAIN, pos(p), Blueprint.RESERVED, Map.of(), "sweep", Map.of("block", s)));
        }
        List<Port> ports = new ArrayList<>();
        for (Trace trace : report.traces()) {
            String n = trace.net().id();
            boolean x = n.startsWith("X");
            ports.add(new Port(n + "in", "input", "Signal<Bool>", Blueprint.MAIN, pos(trace.net().input()), x ? "-X" : "-Z", n));
            ports.add(new Port(n + "out", "output", "Signal<Bool>", Blueprint.MAIN, pos(trace.sink()), x ? "+X" : "+Z", n));
        }
        budget.spend(WorkBudget.Kind.CANDIDATE, "physical Crossbar");
        JsonObject meta = Json.obj("lanes", lanes, "pitch", pitch, "margin", margin, "delayGt", delayGt,
                "work", budget.progress(), "origin", origin, "crossings", report.crossings(), "stairs", report.stairs(),
                "fixed", job.immutable().stream().map(b -> pos(b.pos())).sorted().toList(),
                "driver", "minecraft:redstone_block", "idle", Blueprint.AIR, "probe", "minecraft:redstone_wire.power");
        var details=Json.obj("crossbar",meta);
        Semantics.stamp(details);
        return new Blueprint(Json.id("candidate"), designId, profileId, "Array" + lanes, List.of(bounds(cells)),
                cells, ports, List.of(), List.of(), details);
    }

    private static Source origin(Source parent, String net, String reason) {
        var chain = new ArrayList<>(parent.chain());
        chain.add("std.Crossbar");
        chain.add("connect " + net);
        return new Source(parent.file(), parent.line(), parent.column(), parent.start(), parent.end(),
                parent.path() + "." + net, reason, chain);
    }
    private static Map<Circuit.Pos,String> repeaterReasons(List<Trace> traces) {
        var reasons=new HashMap<Circuit.Pos,String>();
        for(var trace:traces) {
            int power=16;
            for(int i=0;i<trace.components().size();i++) {
                var b=trace.components().get(i);
                if(b.kind()==Kind.repeater) {
                    reasons.put(b.pos(),trace.repeaterReason(i,power,1));
                    power=16;
                } else power--;
            }
        }
        return reasons;
    }

    private static Cell cell(Block b, Source parent, String owner, Map<Circuit.Pos,String> reasons) {
        Map<String,String> state = switch (b.kind()) {
            case stone -> Map.of();
            case redstone_wire -> Map.of("power", "0", "north", "side", "south", "side", "west", "side", "east", "side");
            case repeater -> Map.of("facing", b.facing().name().toLowerCase(Locale.ROOT), "delay", "" + b.delay(),
                    "locked", "false", "powered", "false");
        };
        String reason = b.fixed() ? "fixed " + b.kind() : switch (b.kind()) {
            case stone -> "signal support";
            case redstone_wire -> "automatic dust path";
            case repeater -> reasons.get(b.pos());
        };
        Source src = origin(parent, b.net(), reason);
        var sources = new LinkedHashMap<String,Source>();
        sources.put("block", src);
        state.keySet().forEach(property -> sources.put(property, src));
        return new Cell(Blueprint.MAIN, pos(b.pos()), "minecraft:" + b.kind(), state, owner, sources);
    }
    private static Part bounds(List<Cell> cells) {
        int maxX = 0, maxY = 0, maxZ = 0, runY = 0;
        for (Cell c : cells) {
            maxX = Math.max(maxX, c.pos().x());
            maxZ = Math.max(maxZ, c.pos().z());
            if (c.material()) maxY = Math.max(maxY, c.pos().y());
            runY = Math.max(runY, c.pos().y() + (c.block().endsWith("wire") || c.block().endsWith("repeater") ? 1 : 0));
        }
        return new Part(Blueprint.MAIN, "minecraft:overworld", Pos.ZERO, Pos.ZERO, new Pos(maxX, maxY, maxZ),
                Pos.ZERO, new Pos(maxX, runY, maxZ));
    }
    private static Pos pos(Circuit.Pos p) { return new Pos(p.x(), p.y(), p.z()); }
    private static Circuit.Pos local(Pos p) { return new Circuit.Pos(p.x(), p.y(), p.z()); }
    private static List<Circuit.Pos> ordered(Set<Circuit.Pos> positions) {
        return positions.stream().sorted(Comparator.comparingInt(Circuit.Pos::y)
                .thenComparingInt(Circuit.Pos::x).thenComparingInt(Circuit.Pos::z)).toList();
    }
    private static String id(String prefix, String value) {
        return prefix + "-" + UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    static JsonObject metadata(Blueprint bp) {
        JsonObject info = bp.metadata().getAsJsonObject("crossbar");
        if (info == null) throw new IllegalArgumentException("Missing Crossbar layout provenance");
        return info;
    }
    private static int value(JsonObject info, String name) { return info.get(name).getAsInt(); }
    private static Job job(Blueprint bp) {
        JsonObject m = metadata(bp);
        return Scenarios.weave(value(m,"lanes"), value(m,"pitch"), value(m,"margin"), value(m,"delayGt"));
    }
    private static Circuit.Pos sourceFor(Blueprint bp, String scenario) {
        JsonObject m = metadata(bp);
        if (m.has("interference")) return local(Json.GSON.fromJson(m.get("interference"),Pos.class));
        // Accept the original named fixtures without requiring old blueprints to be rewritten.
        int margin = value(m,"margin");
        int lane = switch (scenario) {
            case "array16", "array16-repaired" -> 0;
            case "alternate16", "alternate16-repaired" -> 4;
            default -> -1;
        };
        if(lane<0 || lane>=value(m,"lanes")/2)return null;
        return new Circuit.Pos(margin / 2, 1, margin + value(m,"pitch") * lane - 1);
    }

    /** Bind the experiment once, before observing the first candidate. The child inherits this coordinate. */
    public static Pos bindInterference(Blueprint parent, String net, Pos requested) {
        var task=job(parent);
        var target=task.nets().stream().filter(n->n.id().equals(net)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("UNKNOWN_NETWORK "+net));
        var blocks=decode(parent,task);
        var grid=RouteBundle.index(blocks);
        var excluded=new HashSet<>(task.sweep());
        excluded.addAll(grid.keySet());
        for (var n:task.nets())excluded.add(n.drive());
        if (requested==null) {
            // Prefer an isolated contact near the lead. Obstacles, raised wires and both axes are handled
            // from decoded geometry, without choosing a lane by its ordinal or a scenario name.
            int lead=value(metadata(parent),"margin")/2;
            var candidates=blocks.stream().filter(b->net.equals(b.net()) && !b.fixed()
                    && b.kind()==Kind.redstone_wire && !target.sinks().contains(b.pos())).map(Block::pos)
                    .sorted(Comparator.comparingInt((Circuit.Pos p)->Math.abs(p.horizontal(target.input())-lead))
                            .thenComparingInt(Circuit.Pos::y).thenComparingInt(Circuit.Pos::x)
                            .thenComparingInt(Circuit.Pos::z)).toList();
            outer: for (var p:candidates)for (var d:List.of(Dir.NORTH,Dir.WEST,Dir.SOUTH,Dir.EAST)) {
                var q=p.step(d,0);
                if(excluded.contains(q))continue;
                boolean isolated=true;
                for (var adjacent:Dir.values()) {
                    var neighbor=grid.get(q.step(adjacent,0));
                    if(neighbor!=null && neighbor.kind()!=Kind.stone && (neighbor.fixed() || !net.equals(neighbor.net()))) {
                        isolated=false;
                        break;
                    }
                }
                if(isolated) {
                    requested=pos(q);
                    break outer;
                }
            }
        }
        if(requested==null)throw new IllegalArgumentException("NO_EXPOSED_CONTACT "+net);
        if(excluded.contains(local(requested)))throw new IllegalArgumentException("OCCUPIED_INTERFERENCE "+requested.key());
        metadata(parent).add("interference",Json.GSON.toJsonTree(requested));
        return requested;
    }

    /** Use the decoded cells and port positions. No re-routing is permitted during export. */
    private static List<Block> decode(Blueprint bp, Job job) {
        Set<Circuit.Pos> fixed = RouteBundle.index(job.immutable()).keySet();
        Set<Circuit.Pos> swept = new HashSet<>();
        List<Block> result = new ArrayList<>();
        Part part=bp.part(Blueprint.MAIN);
        Layout.Region initial=new Layout.Region(part.min(),part.max()), runtime=new Layout.Region(part.runMin(),part.runMax());
        for (Cell c : bp.cells()) {
            if (!runtime.contains(c.pos()) || c.material() && !initial.contains(c.pos())) {
                throw new IllegalArgumentException("Crossbar outside declared bounds at " + c.pos().key());
            }
            Circuit.Pos p = local(c.pos());
            if (Blueprint.RESERVED.equals(c.block())) { swept.add(p); continue; }
            if (!c.block().startsWith("minecraft:")) throw new IllegalArgumentException("Unexpected block " + c.block());
            String net = c.owner().substring(c.owner().lastIndexOf('.') + 1);
            Kind kind = Kind.valueOf(c.block().substring("minecraft:".length()));
            Dir facing = kind == Kind.repeater ? Dir.valueOf(c.state().get("facing").toUpperCase(Locale.ROOT)) : null;
            int delay = kind == Kind.repeater ? Integer.parseInt(c.state().get("delay")) : 0;
            result.add(new Block(p, kind, facing, delay, net, fixed.contains(p)));
        }
        if (!swept.equals(job.sweep())) throw new IllegalArgumentException("Mechanical travel changed");
        PhysicalCheck.Report check = PhysicalCheck.inspect(job, result);
        for (Trace t : check.traces()) {
            Port in = bp.port(t.net().id() + "in"), out = bp.port(t.net().id() + "out");
            if (!in.pos().equals(pos(t.net().input())) || !in.outside().equals(pos(t.net().drive()))
                    || !out.pos().equals(pos(t.sink())) || !"input".equals(in.direction()) || !"output".equals(out.direction())
                    || !in.type().equals(out.type()) || !Pos.dir(in.face()).equals(Pos.dir(out.face()).scale(-1))) {
                throw new IllegalArgumentException("Changed port binding " + t.net().id());
            }
        }
        return result;
    }

    static Layout.Review recheck(Blueprint bp) {
        Job task=job(bp);
        List<Block> blocks=decode(bp,task);
        PhysicalCheck.Report report=PhysicalCheck.inspect(task,blocks);
        return new Layout.Review(true,"Crossbar reconstructed from final cells",
                Json.obj("nets",report.traces().size(),"dust",report.dust(),"repeaters",report.repeaters(),
                        "stairs",report.stairs(),"crossings",report.crossings(),"minPower",report.minPower(),
                        "sweepCells",task.sweep().size(),"fixed",task.immutable().size()),List.of("runtime interference"));
    }

    public static Scenario specification(Blueprint bp, String scenario) {
        String name = metadata(bp).has("interference")?scenario:scenario.replaceFirst("-repaired$", "");
        Job job = job(bp);
        int deadline = value(metadata(bp), "delayGt"), window = deadline + 4;
        Circuit.Pos interference = sourceFor(bp, scenario);
        List<String> nets = job.nets().stream().map(Net::id).toList();
        Source source = Json.GSON.fromJson(metadata(bp).get("origin"), Source.class);
        List<Scenario.Trial> trials = new ArrayList<>();
        boolean binary=nets.size()>64;
        int vectors = binary ? 2 + 2*(Integer.SIZE-Integer.numberOfLeadingZeros(nets.size()-1)) : nets.size() + 2;
        for (int scene = 0; scene < (interference == null ? 1 : 2); scene++) {
            for (int i = 0; i < vectors; i++) {
                List<Scenario.Action> actions = new ArrayList<>();
                List<Scenario.Check> checks = new ArrayList<>();
                String title = switch (i) {
                    case 0 -> "all-low";
                    case 1 -> "all-high";
                    default -> binary ? "bit-" + (i-2)/2 + "-" + i%2 : "only-" + nets.get(i-2);
                };
                if (scene == 1) actions.add(new Scenario.Action(0, "disturb", null,
                        Json.obj("position",pos(interference),"block","minecraft:redstone_block","carry", i > 0), source));
                for (int n = 0; n < nets.size(); n++) {
                    boolean high = i == 1 || i >= 2 && (binary ? (n >> ((i-2)/2) & 1) == i%2 : n == i-2);
                    String net = nets.get(n);
                    actions.add(new Scenario.Action(0,"drive",net + "in",Json.obj("value",high),source));
                    checks.add(new Scenario.Check(window,"route",window,
                            Json.obj("input",net + "in","output",net + "out","inputStrength",high ? 15 : 0,
                                    "riseGt",high ? deadline : -1,"phase","pre","inactiveLow",!high), source));
                }
                trials.add(new Scenario.Trial((scene == 1 ? "interference/" : "clean/") + title, window, window, actions, checks));
            }
        }
        JsonObject conditions = Json.obj("profileId",bp.profileId(),"nets",nets,"deadlineGt",deadline,"resetGt",window,
                "seed",0,"dimension","minecraft:overworld","interference",interference == null ? null : pos(interference),
                "pattern",binary?"binary-complements":"one-hot","sourceStrength",15,
                "drivers",job.nets().stream().map(n->pos(n.drive())).toList(),
                "inputs",job.nets().stream().map(n->pos(n.input())).toList(),
                "probes",job.nets().stream().map(n->pos(n.sinks().getFirst())).toList());
        var dependencies=Json.obj("appliesTo","std.Crossbar","version",2);
        Semantics.stamp(dependencies);
        return new Scenario(null, name, bp.metadata().has("entry")?bp.metadata().get("entry").getAsString():bp.name(),
                "RouteLab", Map.of(Blueprint.MAIN,new Pos(0,128,0)), conditions, List.copyOf(trials), dependencies)
                .freezeGenerated(bp);
    }

    public static void exportFixture(Blueprint bp, String scenario, Path dir) throws IOException {
        JsonObject m = metadata(bp);
        Job job = job(bp);
        List<Block> blocks = decode(bp, job);
        Scenario spec = specification(bp, scenario);
        JsonObject feedback = m.getAsJsonObject("feedback");
        WorkBudget.Progress work = Json.GSON.fromJson(m.get("work"), WorkBudget.Progress.class);
        if (feedback != null && !spec.specId().equals(feedback.get("specId").getAsString())) {
            throw new IllegalArgumentException("Changed scene for repaired candidate");
        }
        RouteBundle.export(dir, job, blocks, bp.candidateId(), feedback == null ? "-" : feedback.get("parentId").getAsString(),
                feedback == null ? "-" : feedback.get("runId").getAsString(), feedback == null ? "-" : feedback.get("net").getAsString(),
                work.limits().work(), work.used());
        Circuit.Pos interference = sourceFor(bp, scenario);
        if (interference != null) Files.writeString(dir.resolve("interference.tsv"), "x\ty\tz\n" + interference.tsv() + "\n");
        Json.write(dir.resolve("spec.json"), spec);
        Json.write(dir.resolve("binding.json"), Json.obj("specId",spec.specId(),"designId",bp.designId(),
                "candidateId",bp.candidateId(),"profileId",bp.profileId(),"budget",work));
        exportSections(job,blocks,dir);
        if (feedback != null) {
            Files.writeString(dir.resolve("feedback.tsv"), feedback.get("raw").getAsString());
            Files.write(dir.resolve("changes.tsv"), Arrays.asList(Json.GSON.fromJson(feedback.get("changes"), String[].class)));
        }
    }

    /** Vertical cuts through the first crossing and the reserved travel column, including air. */
    private static void exportSections(Job job,List<Block> blocks,Path dir) throws IOException {
        Map<Circuit.Pos,Block> grid=RouteBundle.index(blocks);
        List<String> crossings=new ArrayList<>(List.of("x\tz\tlowerY\tlowerNet\tupperY\tupperNet\tgap"));
        Set<Integer> cuts=new TreeSet<>();
        for (Block b:blocks) {
            if (b.kind()==Kind.stone) continue;
            Circuit.Pos upper=b.pos();
            for (int y=upper.y()-3;y>=1;y--) {
                Block lower=grid.get(new Circuit.Pos(upper.x(),y,upper.z()));
                if (lower==null || lower.kind()==Kind.stone || lower.net().equals(b.net())) continue;
                if (crossings.size()==1) cuts.add(upper.x());
                crossings.add(upper.x()+"\t"+upper.z()+"\t"+y+"\t"+lower.net()+"\t"+upper.y()+"\t"+b.net()+"\t"+(upper.y()-y));
            }
        }
        for (Circuit.Pos p:job.sweep()) {
            if (grid.containsKey(p)) throw new IllegalStateException("Occupied mechanical path " + p);
            cuts.add(p.x());
        }
        Files.write(dir.resolve("crossings.tsv"),crossings);
        List<String> sections=new ArrayList<>(List.of("x\ty\tz\tstate\tnet\tfixed"));
        for (int x:cuts) {
            for (int y=0;y<=job.box().yMax();y++) {
                for (int z=0;z<=job.box().zMax();z++) {
                    Circuit.Pos p=new Circuit.Pos(x,y,z);
                    Block b=grid.get(p);
                    String state=job.sweep().contains(p) ? "reserve" : RouteBundle.state(b);
                    sections.add(p.tsv()+"\t"+state+"\t"+(b==null ? "-" : b.net())+"\t"+(b!=null&&b.fixed()?1:0));
                }
            }
        }
        Files.write(dir.resolve("sections.tsv"),sections);
    }

    public record Comparison(String parentId,String candidateId,String specId,String triggerRunId,String network,
                             int changedCells,int unchangedNets,int fullDiffCells,boolean samePorts,
                             long fullSearchWork,WorkBudget.Progress total) {}

    /** Re-solve from an empty board. Distinct static solutions never inherit the local candidate's run verdict. */
    public static Comparison compare(Blueprint parent,Blueprint child,String scene,WorkBudget work) {
        Job problem=job(parent);
        List<Block> before=decode(parent,problem), after=decode(child,problem);
        JsonObject info=metadata(child).getAsJsonObject("feedback");
        String specId=specification(parent,scene).specId();
        if (info==null || !parent.candidateId().equals(info.get("parentId").getAsString())
                || !parent.designId().equals(child.designId()) || !parent.profileId().equals(child.profileId())
                || !specId.equals(info.get("specId").getAsString()) || !specId.equals(specification(child,scene).specId())
                || !parent.ports().equals(child.ports())) throw new IllegalArgumentException("Candidate or acceptance contract changed");
        var old=RouteBundle.index(before);
        var local=RouteBundle.index(after);
        Set<Circuit.Pos> positions=new HashSet<>(old.keySet());
        positions.addAll(local.keySet());
        String affected=info.get("net").getAsString();
        int edits=0;
        for (Circuit.Pos p:positions) {
            Block a=old.get(p),b=local.get(p);
            if (Objects.equals(a,b)) continue;
            if (a!=null && (a.fixed() || !affected.equals(a.net())) || b!=null && !affected.equals(b.net())) {
                throw new IllegalArgumentException("Unexpected change at "+p);
            }
            edits++;
        }
        if (edits==0) throw new IllegalArgumentException("Same physical candidate");
        work.resume(Json.GSON.fromJson(metadata(child).get("work"),WorkBudget.Progress.class));
        long prior=work.used();
        Result result=new Router(problem,new Budget(work),Set.of(sourceFor(parent,scene))).solve();
        if (result.outcome()!=Outcome.STATIC_OK) throw new IllegalStateException(result.detail());
        List<Block> rebuilt=result.materialize(problem);
        var report=PhysicalCheck.inspect(problem,rebuilt);
        var full=RouteBundle.index(rebuilt);
        positions.addAll(full.keySet());
        int diff=(int)positions.stream().filter(p->!Objects.equals(local.get(p),full.get(p))).count();
        boolean same=RouteBundle.ports(report.traces()).equals(RouteBundle.ports(PhysicalCheck.inspect(problem,after).traces()));
        if (diff!=0) work.spend(WorkBudget.Kind.CANDIDATE,"independent physical alternative");
        return new Comparison(parent.candidateId(),child.candidateId(),specId,info.get("runId").getAsString(),
                affected,edits,problem.nets().size()-1,diff,same,work.used()-prior,work.progress());
    }

    public static Blueprint repair(Blueprint parent, String scenario, Path feedback, long ticks, WorkBudget budget) throws IOException {
        return CrossbarRepair.apply(parent, scenario, feedback, ticks, budget, false);
    }

    public static Blueprint repair(Blueprint parent, String scenario, Path feedback, WorkBudget.Reservation measurement,
                                   WorkBudget budget) throws IOException {
        return CrossbarRepair.apply(parent, scenario, feedback, measurement.settledTicks(budget), budget, true);
    }

    private static final class CrossbarRepair {
        static Blueprint apply(Blueprint parent, String scenario, Path feedback, long ticks, WorkBudget budget,
                               boolean settled) throws IOException {
            Job job = job(parent);
            List<Block> before = decode(parent, job);
            String raw = Files.readString(feedback);
            String[] row = raw.lines().skip(1).findFirst().orElseThrow(() -> new IllegalArgumentException("No fault")).split("\t");
            String runId = row[0], net = row[1];
            Circuit.Pos observed = xyz(row,2), source = xyz(row,5);
            Scenario spec = specification(parent, scenario);
            Map<Circuit.Pos,Block> old = RouteBundle.index(before);
            Block hit = old.get(observed);
            if (!row[8].equals(parent.candidateId()) || runId.isBlank() || !source.equals(sourceFor(parent,scenario))
                    || hit == null || !hit.net().equals(net) || hit.kind() != Kind.redstone_wire
                    || observed.horizontal(source) != 1 || observed.y() != source.y()) {
                throw new IllegalArgumentException("Feedback has no matching physical contact in " + parent.candidateId());
            }
            JsonObject trigger = verifyRun(feedback, parent, spec, runId, net, ticks);
            WorkBudget.Progress prior = Json.GSON.fromJson(metadata(parent).get("work"), WorkBudget.Progress.class);
            budget.resume(prior);
            if (!settled) budget.tick(ticks);
            budget.spend(WorkBudget.Kind.REPAIR, "repair " + net);
            List<Trace> frozen = PhysicalCheck.inspect(job,before).traces().stream().filter(t -> !t.net().id().equals(net)).toList();
            Result result = new Router(job, new Budget(budget), Set.of(source)).solve(frozen);
            if (result.outcome() != Outcome.STATIC_OK) throw new IllegalArgumentException(result.outcome() + " " + result.detail());
            List<Block> blocks = result.materialize(job);
            PhysicalCheck.Report report = PhysicalCheck.inspect(job,blocks);
            Map<Circuit.Pos,Block> now = RouteBundle.index(blocks);
            if (now.containsKey(observed)) throw new IllegalStateException("Failed contact retained");
            List<String> changes = new ArrayList<>(List.of("x\ty\tz\tbefore\tafter\tnet"));
            Set<Circuit.Pos> points = new HashSet<>(old.keySet());
            points.addAll(now.keySet());
            Set<Pos> sections = new TreeSet<>();
            for (Circuit.Pos p : ordered(points)) {
                Block a = old.get(p), b = now.get(p);
                if (Objects.equals(a,b)) continue;
                if (a != null && (a.fixed() || !net.equals(a.net())) || b != null && !net.equals(b.net())) {
                    throw new IllegalStateException("Unauthorized change " + p);
                }
                sections.add(new Pos(p.x() >> 4, p.y() >> 4, p.z() >> 4));
                changes.add(p.tsv() + "\t" + RouteBundle.state(a) + "\t" + RouteBundle.state(b) + "\t" + net);
            }
            Source parentSource = Json.GSON.fromJson(metadata(parent).get("origin"), Source.class);
            var reasons=repeaterReasons(report.traces());
            List<Cell> cells = new ArrayList<>(parent.cells());
            String owner = parent.cell(Blueprint.MAIN, pos(observed)).orElseThrow().owner();
            Deque<Integer> holes = new ArrayDeque<>();
            for (int i=0; i<cells.size(); i++) {
                Cell c = cells.get(i);
                if (!c.material()) continue;
                Circuit.Pos p = local(c.pos());
                Block replacement = now.remove(p);
                if (replacement == null) holes.add(i);
                else if (!replacement.equals(old.get(p))) cells.set(i, cell(replacement,parentSource,owner,reasons));
            }
            for (Circuit.Pos p : ordered(now.keySet())) {
                Cell next = cell(now.get(p),parentSource,owner,reasons);
                if (holes.isEmpty()) cells.add(next);
                else cells.set(holes.removeFirst(),next);
            }
            while (!holes.isEmpty()) cells.remove((int) holes.removeLast());
            budget.spend(WorkBudget.Kind.CANDIDATE, "repaired Crossbar");
            JsonObject meta = parent.metadata().deepCopy();
            JsonObject cb = meta.getAsJsonObject("crossbar");
            cb.add("work",Json.GSON.toJsonTree(budget.progress()));
            cb.addProperty("stairs",report.stairs());
            cb.addProperty("crossings",report.crossings());
            cb.add("feedback",Json.obj("parentId",parent.candidateId(),"runId",runId,"specId",spec.specId(),
                    "net",net,"trigger",trigger,"reason","isolate observed external power","observed",pos(observed),
                    "source",pos(source),"changes",changes,"changedSections",sections,"frozenNets",frozen.size(),"raw",raw));
            Blueprint child = new Blueprint(Json.id("candidate"),parent.designId(),parent.profileId(),parent.name(),
                    parent.parts(),cells,parent.ports(),parent.entities(),parent.blockEntities(),meta);
            decode(child, job);
            return child;
        }
        private static Circuit.Pos xyz(String[] row, int i) {
            return new Circuit.Pos(Integer.parseInt(row[i]), Integer.parseInt(row[i+1]), Integer.parseInt(row[i+2]));
        }
        private static JsonObject verifyRun(Path feedback, Blueprint parent, Scenario spec, String run, String net, long ticks) throws IOException {
            Path summary = feedback.resolveSibling("summary.json"), assertions = feedback.resolveSibling("assertions.tsv");
            JsonObject info = Json.read(summary);
            if (!info.has("specId") || !spec.specId().equals(info.get("specId").getAsString()))
                throw new IllegalArgumentException("CHANGED_SPEC "+run+" needs a measurement of "+spec.specId());
            if (!run.equals(info.get("runId").getAsString()) || !parent.candidateId().equals(info.get("candidateId").getAsString())
                    || !"FAIL".equals(info.get("result").getAsString()) || ticks != info.get("simulationTicks").getAsLong()) {
                throw new IllegalArgumentException("Trial, candidate or simulation budget mismatch");
            }
            JsonObject first = null;
            for (String line : Files.readAllLines(assertions).stream().skip(1).toList()) {
                String[] r = line.split("\t",-1);
                if (!run.equals(r[0]) || r[1].equals("clean") && !r[15].equals("PASS")) {
                    throw new IllegalArgumentException("Baseline failed before external interference");
                }
                if (first == null && r[15].equals("FAIL")) {
                    if (!r[3].equals(net) || !r[1].equals("interference") || !r[16].contains("crosstalk")) {
                        throw new IllegalArgumentException("First failure does not identify the reported crosstalk");
                    }
                    first = Json.obj("case",r[2],"net",net,"firstViolationGt",Integer.parseInt(r[13]),
                            "phase",r[14],"violations",r[16],"baseline","PASS");
                }
            }
            if (first == null) throw new IllegalArgumentException("No failed assertion");
            return first;
        }
    }
}
