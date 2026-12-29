package dev.rsl.route;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.rsl.route.Circuit.*;

/** Exchange format for the native server runner, separate from machine materials. */
final class RouteBundle {
    private static final Comparator<Pos> ORDER = Comparator.comparingInt(Pos::y)
            .thenComparingInt(Pos::x).thenComparingInt(Pos::z);

    static void writeFixtures(Path root, long limit) throws IOException {
        List<String> search = new ArrayList<>();
        search.add("fixture\tstatus\tworkLimit\tworkUsed\trouted\tcandidates\tdetail");
        for (int count : new int[]{2, 16, 64, 256}) {
            Job job = Scenarios.weave(count);
            Result result = new Router(job, new Budget(limit, 0), Set.of()).solve();
            Path dir = root.resolve(count == 2 ? "crossing" : "array" + count);
            boolean complete = result.outcome() == Outcome.STATIC_OK;
            String line = dir.getFileName() + "\t" + result.outcome() + "\t" + limit + "\t" + result.budget().used
                    + "\t" + result.traces().size() + "\t" + (complete ? 1 : 0) + "\t" + result.detail();
            search.add(line);
            if (!complete) {
                System.out.println(line);
                continue;
            }
            write(dir, job, result, "-", "-", "-");
            if (count == 16) {
                // Hold the physical candidate fixed. Only the environment changes.
                var alternate = Files.createDirectories(root.resolve("alternate16"));
                for (String file : List.of("blocks.tsv", "ports.tsv", "candidate.tsv", "sweep.tsv")) {
                    Files.copy(dir.resolve(file), alternate.resolve(file), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                Files.writeString(dir.resolve("interference.tsv"), "x\ty\tz\n5\t1\t9\n");
                Files.writeString(alternate.resolve("interference.tsv"), "x\ty\tz\n5\t1\t21\n");
            }
        }
        Files.write(root.resolve("fixtures.tsv"), search);
    }

    static void repair(Path root, String parentName, Path feedback, long simulationTicks) throws IOException {
        Path base = root.resolve(parentName);
        Job job = Scenarios.weave(16);
        List<Block> before = readBlocks(base);
        PhysicalCheck.Report parent = PhysicalCheck.inspect(job, before);
        if (!Files.readString(base.resolve("ports.tsv")).equals(ports(parent.traces()))) {
            throw new IllegalArgumentException("parent scenario differs from the installed fixture");
        }
        String[] info = Files.readAllLines(base.resolve("candidate.tsv")).get(1).split("\t");
        String[] row = Files.readAllLines(feedback).get(1).split("\t");
        String runId = row[0], netId = row[1];
        Pos observed = pos(row, 2);
        Pos source = pos(row, 5);
        if (!source.equals(pos(Files.readAllLines(base.resolve("interference.tsv")).get(1).split("\t"), 0))
                || !info[0].equals(row[8])) throw new IllegalArgumentException("feedback belongs to another trial");
        Block affected = index(before).get(observed);
        if (runId.isBlank() || affected == null || !affected.net().equals(netId)
                || affected.kind() != Kind.redstone_wire || observed.horizontal(source) != 1
                || observed.y() != source.y()) {
            throw new IllegalArgumentException("feedback does not identify an observed contact with the fixture");
        }
        List<Trace> frozen = parent.traces().stream().filter(t -> !t.net().id().equals(netId)).toList();
        Budget budget = new Budget(Long.parseLong(info[4]), Long.parseLong(info[5]) + simulationTicks);
        budget.spend("repair " + netId);
        budget.ripups++;
        Result result = new Router(job, budget, Set.of(source)).solve(frozen);
        requireComplete(result);
        List<Block> after = result.materialize(job);
        PhysicalCheck.Report check = PhysicalCheck.inspect(job, after);
        if (!ports(parent.traces()).equals(ports(check.traces()))) {
            throw new IllegalStateException("repair changed the accepted port specification");
        }
        Map<Pos, Block> oldBlocks = index(before), newBlocks = index(after);
        Set<Pos> union = new java.util.TreeSet<>(ORDER);
        union.addAll(oldBlocks.keySet());
        union.addAll(newBlocks.keySet());
        List<String> diff = new ArrayList<>();
        diff.add("x\ty\tz\tbefore\tafter\tnet");
        for (Pos p : union) {
            Block a = oldBlocks.get(p), b = newBlocks.get(p);
            if (java.util.Objects.equals(a, b)) continue;
            if (a != null && (a.fixed() || !a.net().equals(netId)) || b != null && !b.net().equals(netId)) {
                throw new IllegalStateException("repair escaped the failing net at " + p);
            }
            diff.add(p.tsv() + "\t" + state(a) + "\t" + state(b) + "\t" + netId);
        }
        if (diff.size() == 1 || newBlocks.containsKey(observed)) {
            throw new IllegalStateException("repair did not remove the observed contact");
        }
        Path dir = root.resolve(parentName + "-repaired");
        write(dir, job, result, info[0], runId, netId);
        Files.copy(base.resolve("interference.tsv"), dir.resolve("interference.tsv"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.write(dir.resolve("changes.tsv"), diff);
        Files.writeString(dir.resolve("feedback.tsv"), Files.readString(feedback));
    }

    /** Compare the local candidate against a fresh, unfrozen search with the same observed exclusion. */
    static void verifyRepair(Path root, Path out, long simulationTicks) throws IOException {
        Job job = Scenarios.weave(16);
        Path parent = root.resolve("array16"), child = root.resolve("array16-repaired");
        String[] first = Files.readAllLines(parent.resolve("candidate.tsv")).get(1).split("\t");
        String[] second = Files.readAllLines(child.resolve("candidate.tsv")).get(1).split("\t");
        String[] observed = Files.readAllLines(child.resolve("feedback.tsv")).get(1).split("\t");
        if (!first[0].equals(second[1]) || !second[2].equals(observed[0]) || !second[3].equals(observed[1])
                || !first[4].equals(second[4])) throw new IllegalArgumentException("inconsistent candidate ancestry");
        for (String file : List.of("ports.tsv", "sweep.tsv", "interference.tsv")) {
            if (Files.mismatch(parent.resolve(file), child.resolve(file)) != -1) {
                throw new IllegalArgumentException("changed fixture: " + file);
            }
        }
        List<Block> before = readBlocks(parent), repaired = readBlocks(child);
        PhysicalCheck.inspect(job, before);
        PhysicalCheck.Report local = PhysicalCheck.inspect(job, repaired);
        Map<Pos, Block> original = index(before), revised = index(repaired);
        Pos fault = pos(observed, 2);
        if (!original.get(fault).net().equals(observed[1]) || revised.containsKey(fault)) {
            throw new IllegalArgumentException("missing physical correction at " + fault);
        }
        long limit = Long.parseLong(first[4]), prior = Long.parseLong(second[5]);
        Budget total = new Budget(limit, prior + simulationTicks);
        Result full = new Router(job, total, Set.of(pos(observed, 5))).solve();
        requireComplete(full);
        List<Block> rebuilt = full.materialize(job);
        PhysicalCheck.Report all = PhysicalCheck.inspect(job, rebuilt);
        Map<Pos, Block> rebuiltMap = index(rebuilt);
        Set<Pos> positions = new java.util.HashSet<>(original.keySet());
        positions.addAll(revised.keySet());
        positions.addAll(rebuiltMap.keySet());
        int edits = 0, differences = 0;
        for (Pos p : positions) {
            Block a = original.get(p), b = revised.get(p);
            if (!java.util.Objects.equals(a, b)) {
                if (a != null && (a.fixed() || !a.net().equals(observed[1])) || b != null && !b.net().equals(observed[1])) {
                    throw new IllegalStateException("change outside failed net at " + p);
                }
                edits++;
            }
            if (!java.util.Objects.equals(b, rebuiltMap.get(p))) differences++;
        }
        boolean samePorts = ports(local.traces()).equals(ports(all.traces()));
        String header = "parentId\tcandidateId\ttriggerRunId\tnet\tedits\tfullDiffCells\tsamePorts\tpriorWork"
                + "\tsimulationTicks\tfullSearchWork\ttotalWork\tworkLimit";
        String row = first[0] + "\t" + second[0] + "\t" + observed[0] + "\t" + observed[1] + "\t" + edits + "\t"
                + differences + "\t" + samePorts + "\t" + prior + "\t" + simulationTicks + "\t"
                + (total.used - prior - simulationTicks) + "\t" + total.used + "\t" + limit;
        Files.write(out.resolve("repair-check.tsv"), List.of(header, row));
        System.out.println(row);
    }

    private static void requireComplete(Result result) {
        if (result.outcome() != Outcome.STATIC_OK) throw new IllegalStateException(result.outcome() + " " + result.detail());
    }

    static String state(Block b) {
        return b == null ? "air" : b.kind() == Kind.repeater ? "repeater/" + b.facing() + "/" + b.delay() : b.kind().name();
    }

    static Map<Pos, Block> index(List<Block> blocks) {
        Map<Pos, Block> map = new HashMap<>();
        for (Block b : blocks) map.put(b.pos(), b);
        return map;
    }

    static String ports(List<Trace> traces) {
        StringBuilder text = new StringBuilder("net\tdriveX\tdriveY\tdriveZ\tinX\tinY\tinZ\toutX\toutY\toutZ\texpectedGt\n");
        for (Trace t : traces) {
            Net n = t.net();
            text.append(n.id()).append('\t').append(n.drive().tsv()).append('\t').append(n.input().tsv())
                    .append('\t').append(t.sink().tsv()).append('\t').append(n.latestGt()).append('\n');
        }
        return text.toString();
    }

    private static void write(Path dir, Job job, Result result, String parent, String runId, String repaired) throws IOException {
        List<Block> blocks = result.materialize(job);
        export(dir, job, blocks, UUID.randomUUID().toString(), parent, runId, repaired, result.budget().limit, result.budget().used);
    }

    static void export(Path dir, Job job, List<Block> blocks, String candidate, String parent,
                       String runId, String repaired, long limit, long used) throws IOException {
        PhysicalCheck.Report report = PhysicalCheck.inspect(job, blocks);
        int width = job.nets().size() / 2;
        if (report.crossings() < width * width || report.stairs() == 0) throw new IllegalStateException("missing crossings");
        Files.createDirectories(dir);
        blocks.sort(Comparator.comparingInt((Block b) -> b.kind() == Kind.stone ? 0 : b.kind() == Kind.repeater ? 1 : 2)
                .thenComparing(Block::pos, ORDER));
        List<String> contents = new ArrayList<>();
        contents.add("x\ty\tz\tblock\tfacing\tdelay\tnet\tfixed");
        for (Block b : blocks) {
            String facing = b.facing() == null ? "-" : b.facing().name().toLowerCase(Locale.ROOT);
            contents.add(b.pos().tsv() + "\t" + b.kind() + "\t" + facing + "\t" + b.delay() + "\t" + b.net()
                    + "\t" + (b.fixed() ? 1 : 0));
        }
        Files.write(dir.resolve("blocks.tsv"), contents);
        Files.writeString(dir.resolve("ports.tsv"), ports(report.traces()));
        Files.writeString(dir.resolve("sweep.tsv"), "x\ty\tz\n" + String.join("", job.sweep().stream()
                .sorted(ORDER).map(p -> p.tsv() + "\n").toList()));
        String metadata = "candidateId\tparentId\trunId\trepairedNet\tworkLimit\tworkUsed\tcrossings\tstairs\tblocks\tstatus\n"
                + candidate + "\t" + parent + "\t" + runId + "\t" + repaired + "\t" + limit
                + "\t" + used + "\t" + report.crossings() + "\t" + report.stairs() + "\t"
                + blocks.size() + "\tSTATIC_OK\n";
        Files.writeString(dir.resolve("candidate.tsv"), metadata);
        if (!readBlocks(dir).equals(blocks)) throw new IllegalStateException("TSV round trip failed");
    }

    private static Pos pos(String[] fields, int offset) {
        return new Pos(Integer.parseInt(fields[offset]), Integer.parseInt(fields[offset + 1]), Integer.parseInt(fields[offset + 2]));
    }

    private static List<Block> readBlocks(Path dir) throws IOException {
        List<Block> blocks = new ArrayList<>();
        for (String line : Files.readAllLines(dir.resolve("blocks.tsv")).stream().skip(1).toList()) {
            String[] r = line.split("\t");
            blocks.add(new Block(pos(r, 0), Kind.valueOf(r[3]), r[4].equals("-") ? null : Dir.valueOf(r[4].toUpperCase(Locale.ROOT)),
                    Integer.parseInt(r[5]), r[6], r[7].equals("1")));
        }
        return blocks;
    }
}
